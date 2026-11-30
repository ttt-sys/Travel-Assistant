package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.RuntimeModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Validator;

import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** 组织配置版本、任务准入与脱敏定位。准入和任务插入同事务，失败不会留下占位。 */
@Service
public class RuntimeGovernance {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;
    private final Validator validator;
    private final ReleaseService releases;
    private final TransactionTemplate transaction;

    public RuntimeGovernance(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            Validator validator,
            ReleaseService releases,
            TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.json = new JsonCodec(mapper);
        this.validator = validator;
        this.releases = releases;
        this.transaction = readCommitted(transaction);
    }

    /** 仅复制本模块事务模板；准入锁后的计数必须读取刚提交的任务，不使用旧RR快照。 */
    static TransactionTemplate readCommitted(TransactionTemplate original) {
        var result =
                new TransactionTemplate(Objects.requireNonNull(original.getTransactionManager()));
        result.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return result;
    }

    /** 调用方已鉴权；读活动版本与不可变配置通过单条JOIN保持一致。版本0也从迁移生成的不可变记录读取。 */
    public Revision current(Actor actor) {
        return jdbc.queryForObject(
                "SELECT h.revision,r.config_json,r.author_id,r.reason,r.created_at_ms FROM"
                        + " runtime_head h LEFT JOIN runtime_revision r ON"
                        + " r.organization_id=h.organization_id AND r.revision=h.revision WHERE"
                        + " h.organization_id=?",
                (rs, n) ->
                        new Revision(
                                rs.getInt(1),
                                json.read(rs.getString(2), Config.class),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getLong(5)),
                actor.organizationId());
    }

    /** 管理员以预期版本发布；写历史和移动指针同事务，旧版本不能覆盖新配置。 */
    public Revision update(Actor actor, Update input) {
        TripService.role(actor, Role.ADMIN);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "运行配置不合法");
        validateLimits(input.config());
        return transaction.execute(
                tx -> publish(actor, input.expectedRevision(), input.config(), input.reason()));
    }

    /** 回滚复制目标内容生成新版本，历史记录和已接收任务的版本引用均不改写。 */
    public Revision rollback(Actor actor, Rollback input) {
        TripService.role(actor, Role.ADMIN);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "回滚参数不合法");
        return transaction.execute(
                tx -> {
                    Config config;
                    {
                        var rows =
                                jdbc.query(
                                        "SELECT config_json FROM runtime_revision WHERE"
                                                + " organization_id=? AND revision=?",
                                        (rs, n) -> json.read(rs.getString(1), Config.class),
                                        actor.organizationId(),
                                        input.targetRevision());
                        require(!rows.isEmpty(), 404, "NOT_FOUND", "配置版本不存在");
                        config = rows.getFirst();
                    }
                    return publish(
                            actor,
                            input.expectedRevision(),
                            config,
                            "回滚至v" + input.targetRevision() + "：" + input.reason());
                });
    }

    private Revision publish(Actor actor, int expected, Config config, String reason) {
        int revision =
                jdbc.queryForObject(
                        "SELECT revision FROM runtime_head WHERE organization_id=? FOR UPDATE",
                        Integer.class,
                        actor.organizationId());
        require(revision == expected, 409, "STALE_VERSION", "运行配置已更新，请刷新后重试");
        long now = System.currentTimeMillis();
        // 回滚前缀也计入数据库字段上限。
        String description = reason.substring(0, Math.min(200, reason.length()));
        jdbc.update(
                "INSERT INTO runtime_revision VALUES(?,?,?,?,?,?)",
                actor.organizationId(),
                revision + 1,
                json.write(config),
                actor.id(),
                description,
                now);
        jdbc.update(
                "UPDATE runtime_head SET revision=? WHERE organization_id=?",
                revision + 1,
                actor.organizationId());
        return new Revision(revision + 1, config, actor.id(), description, now);
    }

    private void validateLimits(Config config) {
        require(
                config.analysis().perUser() <= 5 && config.remoteExpense().perUser() <= 3,
                400,
                "INVALID_INPUT",
                "分析报表每人最多5个，远程核对每人最多3个");
        for (var kind : List.of("PLANNING", "COORDINATION", "ANALYSIS", "REMOTE_EXPENSE")) {
            var limits = config.limits(kind);
            require(
                    limits.perUser() <= limits.perOrganization(),
                    400,
                    "INVALID_INPUT",
                    "每人任务上限不能超过组织上限");
        }
    }

    /** 先于任何任务/用户行锁获取。不同任务类型独立锁，父协作派生子任务不反向争抢父锁。 */
    void lock(Actor actor, String kind) {
        require(
                org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive(),
                500,
                "ADMISSION_TRANSACTION",
                "任务准入必须在事务内执行");
        jdbc.queryForObject(
                "SELECT kind FROM runtime_gate WHERE organization_id=? AND kind=? FOR UPDATE",
                String.class,
                actor.organizationId(),
                kind);
    }

    /** 幂等重放应在调用前返回。excludeId只用于恢复原任务，不把原任务重复计入容量。 */
    void admit(Actor actor, String kind, String runId, String resourceId, String excludeId) {
        String table =
                switch (kind) {
                    case "PLANNING" -> "agent_run";
                    case "COORDINATION" -> "coordination_run";
                    case "ANALYSIS" -> "analysis_task";
                    case "REMOTE_EXPENSE" -> "remote_expense_run";
                    default -> throw new IllegalArgumentException("Unknown task kind");
                };
        Revision revision = current(actor);
        Limits limits = revision.config().limits(kind);
        String source =
                " FROM "
                        + table
                        + " WHERE organization_id=? AND status NOT IN"
                        + " ('SUCCEEDED','FAILED','CANCELLED','EXPIRED') AND id<>?";
        String excluded = excludeId == null ? "" : excludeId;
        long organizationCount =
                jdbc.queryForObject(
                        "SELECT COUNT(*)" + source, Long.class, actor.organizationId(), excluded);
        long ownerCount =
                jdbc.queryForObject(
                        "SELECT COUNT(*)" + source + " AND owner_id=?",
                        Long.class,
                        actor.organizationId(),
                        excluded,
                        actor.id());
        require(
                organizationCount < limits.perOrganization() && ownerCount < limits.perUser(),
                429,
                "TASK_CAPACITY",
                "未结束任务已达到运行配置上限，请完成或取消已有任务后重试");
        jdbc.update(
                "INSERT INTO runtime_admission VALUES(?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                actor.organizationId(),
                actor.id(),
                kind,
                runId,
                resourceId,
                traceId(),
                revision.revision(),
                System.currentTimeMillis());
        bind(actor, kind, runId, resourceId, revision.config());
    }

    /** 业务事务内冻结本次执行实际配置；返回的提示词交给模型适配器，不读取之后的新版本。 */
    ReleaseModels.Assets bind(
            Actor actor,
            String kind,
            String runId,
            String resourceId,
            RuntimeModels.Config limits) {
        return releases.bind(actor, kind, runId, resourceId, limits);
    }

    static String traceId() {
        String value = MDC.get("traceId");
        return value == null ? UUID.randomUUID().toString() : value;
    }

    /** 管理员仅读本组织脱敏元数据；正文、模型请求及凭据不进入治理响应。 */
    public List<Revision> history(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        return jdbc.query(
                "SELECT revision,config_json,author_id,reason,created_at_ms FROM runtime_revision"
                        + " WHERE organization_id=? ORDER BY revision DESC LIMIT 30",
                (rs, n) ->
                        new Revision(
                                rs.getInt(1),
                                json.read(rs.getString(2), Config.class),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getLong(5)),
                actor.organizationId());
    }

    public List<Admission> admissions(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        return jdbc.query(
                "SELECT id,kind,run_id,resource_id,trace_id,config_revision,admitted_at_ms FROM"
                    + " runtime_admission WHERE organization_id=? ORDER BY admitted_at_ms DESC,id"
                    + " LIMIT 50",
                (rs, n) ->
                        new Admission(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getInt(6),
                                rs.getLong(7)),
                actor.organizationId());
    }
}

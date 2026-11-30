package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.Usage;
import cn.travelcopilot.Models.*;
import cn.travelcopilot.RuntimeModels.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.function.*;

/** 模型预算预占：未知费用不释放额度；记录为配置单价估算，并非供应商账单。 */
@Service
public class ModelBudget {
    // 两个适配器均限制序列化请求为64KiB；额外4096 Token为协议开销预留。
    static final long INPUT_TOKEN_ALLOWANCE = 65536 + 4096;
    private final JdbcTemplate jdbc;
    private final RuntimeGovernance governance;
    private final TransactionTemplate transaction;
    private final String mode;
    private final String model;

    public ModelBudget(
            JdbcTemplate jdbc,
            RuntimeGovernance governance,
            TransactionTemplate transaction,
            @Value("${travel.ai.mode:DEMO}") String mode,
            @Value("${travel.ai.model:}") String model) {
        this.jdbc = jdbc;
        this.governance = governance;
        this.transaction = RuntimeGovernance.readCommitted(transaction);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.mode = mode;
        this.model = model;
    }

    /** 在独立短事务预占后调用模型；调用失败/usage缺失均保留预占，绝不自动重放请求。 */
    public <T> T execute(
            Actor actor,
            String resourceId,
            String operation,
            Function<Context, T> call,
            Function<T, Usage> usage) {
        Ticket ticket = reserve(actor, resourceId, operation);
        long started = System.nanoTime();
        try {
            T result = call.apply(new Context(ticket.config().maxOutputTokens(), ticket.assets()));
            settle(actor, ticket, usage.apply(result), null, started);
            return result;
        } catch (RuntimeException failure) {
            String code =
                    failure instanceof BusinessException business ? business.code : "AI_INTERNAL";
            settle(actor, ticket, null, code, started);
            throw failure;
        }
    }

    Ticket reserve(Actor actor, String resourceId, String operation) {
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "MODEL");
                    Revision revision = governance.current(actor);
                    Config config = revision.config();
                    boolean demo = "DEMO".equals(mode);
                    require(
                            demo
                                    || ("LIVE".equals(mode)
                                            && model.equals(config.pricedModel())
                                            && !model.isBlank()
                                            && config.inputCentsPerMillion() > 0
                                            && config.outputCentsPerMillion() > 0),
                            503,
                            "MODEL_PRICING_REQUIRED",
                            "请先为当前模型配置预算与Token单价");
                    long reserved =
                            demo
                                    ? 0
                                    : cost(INPUT_TOKEN_ALLOWANCE, config.maxOutputTokens(), config);
                    String day = day();
                    require(
                            demo || reserved + accounted(actor, day) <= config.dailyBudgetCents(),
                            429,
                            "MODEL_BUDGET_EXCEEDED",
                            "今日模型预算不足；未发送模型请求，请联系管理员调整预算");
                    String id = UUID.randomUUID().toString();
                    jdbc.update(
                            "INSERT INTO"
                                + " model_charge(id,organization_id,owner_id,resource_id,operation,trace_id,config_revision,budget_day,reserved_cents,status,created_at_ms)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,'RUNNING',?)",
                            id,
                            actor.organizationId(),
                            actor.id(),
                            resourceId,
                            operation,
                            RuntimeGovernance.traceId(),
                            revision.revision(),
                            day,
                            reserved,
                            System.currentTimeMillis());
                    return new Ticket(
                            id,
                            config,
                            demo,
                            reserved,
                            governance.bind(actor, operation, id, resourceId, config));
                });
    }

    /** 完成记录仅允许RUNNING一次结算；进程中断的RUNNING保留全额预占，不推断调用成功。 */
    void settle(Actor actor, Ticket ticket, Usage usage, String errorCode, long startedNanos) {
        transaction.executeWithoutResult(
                tx -> {
                    governance.lock(actor, "MODEL");
                    Long prompt =
                            ticket.demo()
                                    ? Long.valueOf(0)
                                    : usage == null ? null : usage.promptTokens();
                    Long completion =
                            ticket.demo()
                                    ? Long.valueOf(0)
                                    : usage == null ? null : usage.completionTokens();
                    boolean valid =
                            prompt != null
                                    && completion != null
                                    && prompt >= 0
                                    && completion >= 0
                                    && prompt <= 10000000
                                    && completion <= 10000000;
                    Long charge = null;
                    if (ticket.demo()) charge = 0L;
                    else if (valid) charge = cost(prompt, completion, ticket.config());
                    jdbc.update(
                            "UPDATE model_charge SET"
                                + " status=?,charged_cents=?,prompt_tokens=?,completion_tokens=?,error_code=?,elapsed_ms=?"
                                + " WHERE organization_id=? AND owner_id=? AND id=? AND"
                                + " status='RUNNING'",
                            errorCode == null ? "SUCCEEDED" : "FAILED",
                            charge,
                            prompt,
                            completion,
                            errorCode,
                            Math.max(0, (System.nanoTime() - startedNanos) / 1000000),
                            actor.organizationId(),
                            actor.id(),
                            ticket.id());
                });
    }

    static long cost(long prompt, long completion, Config config) {
        return (prompt * config.inputCentsPerMillion()
                        + completion * config.outputCentsPerMillion()
                        + 999999)
                / 1000000;
    }

    private static String day() {
        return LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
    }

    private long accounted(Actor actor, String day) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(COALESCE(charged_cents,reserved_cents)),0)"
                        + " FROM model_charge WHERE organization_id=? AND budget_day=?",
                Long.class,
                actor.organizationId(),
                day);
    }

    public Budget budget(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        String day = day();
        long unknown =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM model_charge WHERE organization_id=? AND budget_day=?"
                                + " AND charged_cents IS NULL",
                        Long.class,
                        actor.organizationId(),
                        day);
        return new Budget(
                day,
                governance.current(actor).config().dailyBudgetCents(),
                accounted(actor, day),
                unknown);
    }

    public List<Charge> calls(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        return jdbc.query(
                "SELECT * FROM model_charge WHERE organization_id=? ORDER BY created_at_ms DESC,id"
                        + " LIMIT 50",
                (rs, n) ->
                        new Charge(
                                rs.getString("id"),
                                rs.getString("operation"),
                                rs.getString("resource_id"),
                                rs.getString("trace_id"),
                                rs.getInt("config_revision"),
                                rs.getString("status"),
                                rs.getLong("reserved_cents"),
                                rs.getObject("charged_cents", Long.class),
                                rs.getObject("prompt_tokens", Long.class),
                                rs.getObject("completion_tokens", Long.class),
                                rs.getString("error_code"),
                                rs.getLong("created_at_ms"),
                                rs.getObject("elapsed_ms", Long.class)),
                actor.organizationId());
    }

    public record Context(int maxOutputTokens, ReleaseModels.Assets assets) {}

    record Ticket(
            String id,
            Config config,
            boolean demo,
            long reservedCents,
            ReleaseModels.Assets assets) {}
}

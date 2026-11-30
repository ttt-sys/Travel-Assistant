package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.ReleaseModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Validator;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 发布与回滚采用组织锁及配置指纹；执行绑定复核单调修订指纹，避免任务锁反转及嵌套连接争用。 */
@Service
public class ReleaseService {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;
    private final SkillCatalog catalog;
    private final Validator validator;
    private final TransactionTemplate write;
    private final TransactionTemplate read;

    public ReleaseService(
            JdbcTemplate jdbc,
            ObjectMapper mapper,
            SkillCatalog catalog,
            Validator validator,
            TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.json = new JsonCodec(mapper);
        this.catalog = catalog;
        this.validator = validator;
        write = RuntimeGovernance.readCommitted(transaction);
        read = new TransactionTemplate(Objects.requireNonNull(transaction.getTransactionManager()));
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        read.setReadOnly(true);
    }

    /** 当前发布的提示词/Skill；无发布包时使用内置内容，执行绑定仍冻结实际内容。 */
    public Assets assets(Actor actor) {
        var rows =
                jdbc.query(
                        "SELECT m.snapshot_json FROM release_head h JOIN assistant_release r ON"
                            + " r.organization_id=h.organization_id AND r.revision=h.revision JOIN"
                            + " release_manifest m ON m.organization_id=r.organization_id AND"
                            + " m.content_hash=r.content_hash WHERE h.organization_id=?",
                        (rs, n) -> json.read(rs.getString(1), Snapshot.class).assets(),
                        actor.organizationId());
        return rows.isEmpty() ? defaults() : rows.getFirst();
    }

    private Assets defaults() {
        Map<String, String> skills = new TreeMap<>();
        catalog.manifests().forEach(item -> skills.put(item.id(), catalog.instructions(item.id())));
        return new Assets(AssistantPrompts.DRAFT, AssistantPrompts.RANK, skills);
    }

    /** 全部返回内容仅限本组织管理员；指纹同时检查单模块页面的未发布变更。 */
    public Overview overview(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        return read.execute(
                tx -> {
                    Capture current = capture(actor);
                    var history =
                            jdbc.query(
                                    "SELECT revision,content_hash,reason,created_at_ms FROM"
                                            + " assistant_release WHERE organization_id=? ORDER BY"
                                            + " revision DESC LIMIT 30",
                                    (rs, n) ->
                                            new Revision(
                                                    rs.getInt(1),
                                                    rs.getString(2),
                                                    rs.getString(3),
                                                    rs.getLong(4)),
                                    actor.organizationId());
                    var bindings =
                            jdbc.query(
                                    "SELECT"
                                        + " kind,run_id,resource_id,release_revision,content_hash,drifted,created_at_ms"
                                        + " FROM release_binding WHERE organization_id=? ORDER BY"
                                        + " created_at_ms DESC,id LIMIT 50",
                                    (rs, n) ->
                                            new Binding(
                                                    rs.getString(1),
                                                    rs.getString(2),
                                                    rs.getString(3),
                                                    rs.getInt(4),
                                                    rs.getString(5),
                                                    rs.getBoolean(6),
                                                    rs.getLong(7)),
                                    actor.organizationId());
                    return new Overview(
                            current.revision(),
                            current.fingerprint(),
                            current.drifted(),
                            current.snapshot(),
                            history,
                            bindings);
                });
    }

    /** 发布捕获当前运行限额、制度指针、工具开关；仅提示词和Skill正文允许在此编辑。 */
    public Revision publish(Actor actor, Publish input) {
        TripService.role(actor, Role.ADMIN);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "发布包参数不合法");
        validateAssets(input.assets());
        return write.execute(
                tx -> {
                    lock(actor);
                    Capture current = capture(actor);
                    check(current, input.expectedRevision(), input.fingerprint());
                    Snapshot old = current.snapshot();
                    var snapshot =
                            new Snapshot(
                                    old.limits(),
                                    input.assets(),
                                    old.skillCatalog(),
                                    old.tools(),
                                    old.policies());
                    return append(actor, current.revision(), snapshot, input.reason());
                });
    }

    /** 原子恢复配置内容并追加新发布；后来新增的制度撤回发布，原文件/历史审批不删除。 */
    public Revision rollback(Actor actor, Rollback input) {
        TripService.role(actor, Role.ADMIN);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "回滚参数不合法");
        return write.execute(
                tx -> {
                    lock(actor);
                    Capture current = capture(actor);
                    check(current, input.expectedRevision(), input.fingerprint());
                    Snapshot target = release(actor, input.targetRevision());
                    require(
                            target.skillCatalog().equals(catalog.manifests()),
                            409,
                            "RELEASE_INCOMPATIBLE",
                            "Skill工具清单已升级，不能恢复不兼容发布包");
                    restorePolicies(actor, target.policies());
                    restoreTools(actor, target.tools());
                    restoreLimits(actor, current.snapshot().limits(), target.limits());
                    return append(
                            actor,
                            current.revision(),
                            target,
                            "回滚至r" + input.targetRevision() + "：" + input.reason());
                });
    }

    /** 按本组织发布编号读取完整内容；越界和不存在均404，不枚举其他组织版本。 */
    public Snapshot release(Actor actor, int revision) {
        TripService.role(actor, Role.ADMIN);
        var rows =
                jdbc.query(
                        "SELECT m.snapshot_json FROM assistant_release r JOIN release_manifest m ON"
                                + " m.organization_id=r.organization_id AND"
                                + " m.content_hash=r.content_hash WHERE r.organization_id=? AND"
                                + " r.revision=?",
                        (rs, n) -> json.read(rs.getString(1), Snapshot.class),
                        actor.organizationId(),
                        revision);
        require(!rows.isEmpty(), 404, "NOT_FOUND", "发布包不存在");
        return rows.getFirst();
    }

    /** 按本组织内容哈希读取实际配置；只提供管理员已授权的元数据和管理正文。 */
    public Snapshot manifest(Actor actor, String hash) {
        TripService.role(actor, Role.ADMIN);
        require(hash != null && hash.matches("[a-f0-9]{64}"), 400, "INVALID_INPUT", "快照编号不合法");
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM release_manifest WHERE organization_id=? AND"
                                + " content_hash=?",
                        (rs, n) -> json.read(rs.getString(1), Snapshot.class),
                        actor.organizationId(),
                        hash);
        require(!rows.isEmpty(), 404, "NOT_FOUND", "执行快照不存在");
        return rows.getFirst();
    }

    /** 与业务事务一起保存绑定；双读单调修订指纹核验快照，不占用第二条连接，模型使用返回的提示词。 */
    Assets bind(
            Actor actor,
            String kind,
            String runId,
            String resourceId,
            RuntimeModels.Config actualLimits) {
        Capture captured = capture(actor);
        // 两次状态读取之间覆盖了正文读取；修订号只增不减，能识别改回原值的并发操作。
        // 不在任务事务内使用REQUIRES_NEW，否则满连接池时每个请求都可能等待第二条连接。
        require(
                captured.fingerprint().equals(capture(actor).fingerprint()),
                409,
                "RELEASE_CHANGED",
                "配置在执行准备期间改变，请重试");
        Snapshot observed = captured.snapshot();
        Snapshot snapshot =
                new Snapshot(
                        actualLimits,
                        observed.assets(),
                        observed.skillCatalog(),
                        observed.tools(),
                        observed.policies());
        String hash = store(actor, snapshot);
        jdbc.update(
                "INSERT INTO release_binding VALUES(?,?,?,?,?,?,?, ?,?)",
                UUID.randomUUID().toString(),
                actor.organizationId(),
                kind,
                runId,
                resourceId,
                captured.revision(),
                hash,
                captured.drifted() || !actualLimits.equals(observed.limits()),
                System.currentTimeMillis());
        return snapshot.assets();
    }

    private Capture capture(Actor actor) {
        int revision =
                jdbc.queryForObject(
                        "SELECT revision FROM release_head WHERE organization_id=?",
                        Integer.class,
                        actor.organizationId());
        var limit =
                jdbc.queryForObject(
                        "SELECT h.revision,r.config_json FROM runtime_head h JOIN runtime_revision"
                            + " r ON h.organization_id=r.organization_id AND h.revision=r.revision"
                            + " WHERE h.organization_id=?",
                        (rs, n) ->
                                new LimitState(
                                        rs.getInt(1),
                                        json.read(rs.getString(2), RuntimeModels.Config.class)),
                        actor.organizationId());
        var toolStates =
                jdbc.query(
                        "SELECT capability_id,enabled,revision FROM capability_setting WHERE"
                                + " organization_id=? ORDER BY capability_id",
                        (rs, n) -> new ToolState(rs.getString(1), rs.getBoolean(2), rs.getInt(3)),
                        actor.organizationId());
        var documentStates =
                jdbc.query(
                        "SELECT id,revision,latest_version,published_version FROM policy_document"
                                + " WHERE organization_id=? ORDER BY id",
                        (rs, n) ->
                                new DocumentState(
                                        rs.getString(1),
                                        rs.getInt(2),
                                        rs.getInt(3),
                                        rs.getObject(4, Integer.class)),
                        actor.organizationId());
        Map<String, Boolean> tools = new TreeMap<>();
        toolStates.forEach(item -> tools.put(item.id(), item.enabled()));
        Snapshot snapshot =
                new Snapshot(
                        limit.config(), assets(actor), catalog.manifests(), tools, policies(actor));
        String fingerprint =
                hash(json.write(new State(revision, limit.revision(), toolStates, documentStates)));
        String activeHash =
                revision == 0
                        ? null
                        : jdbc.queryForObject(
                                "SELECT content_hash FROM assistant_release WHERE organization_id=?"
                                        + " AND revision=?",
                                String.class,
                                actor.organizationId(),
                                revision);
        return new Capture(
                revision, fingerprint, !hash(json.write(snapshot)).equals(activeHash), snapshot);
    }

    private List<Policy> policies(Actor actor) {
        return jdbc.query(
                "SELECT"
                    + " d.id,d.title,d.department_id,v.version_no,v.content_hash,v.effective_from,v.effective_to,v.rules_json"
                    + " FROM policy_document d JOIN policy_version v ON"
                    + " v.organization_id=d.organization_id AND v.document_id=d.id AND"
                    + " v.version_no=d.published_version WHERE d.organization_id=? ORDER BY d.id",
                (rs, n) ->
                        new Policy(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getInt(4),
                                rs.getString(5),
                                rs.getDate(6).toLocalDate(),
                                rs.getDate(7).toLocalDate(),
                                json.read(rs.getString(8), KnowledgeModels.Rules.class)),
                actor.organizationId());
    }

    private void lock(Actor actor) {
        jdbc.queryForObject(
                "SELECT id FROM organization WHERE id=? FOR UPDATE",
                String.class,
                actor.organizationId());
        jdbc.queryForObject(
                "SELECT revision FROM release_head WHERE organization_id=? FOR UPDATE",
                Integer.class,
                actor.organizationId());
        jdbc.queryForList(
                "SELECT capability_id FROM capability_setting WHERE organization_id=? ORDER BY"
                        + " capability_id FOR UPDATE",
                String.class,
                actor.organizationId());
        jdbc.queryForObject(
                "SELECT revision FROM runtime_head WHERE organization_id=? FOR UPDATE",
                Integer.class,
                actor.organizationId());
    }

    private void check(Capture state, int revision, String fingerprint) {
        require(
                state.revision() == revision && state.fingerprint().equals(fingerprint),
                409,
                "RELEASE_CHANGED",
                "配置已变化，请刷新并重新核对发布内容");
    }

    private void validateAssets(Assets assets) {
        require(
                assets.skills().keySet().equals(Set.of("rail", "flight", "hotel", "map")),
                400,
                "INVALID_SKILL",
                "Skill正文清单不完整");
        require(
                assets.draftPrompt().contains("${today}")
                        && assets.draftPrompt().contains("${draft}"),
                400,
                "PROMPT_TEMPLATE",
                "需求提示词必须保留${today}和${draft}占位符");
    }

    private Revision append(Actor actor, int previous, Snapshot snapshot, String reason) {
        String hash = store(actor, snapshot);
        long now = System.currentTimeMillis();
        jdbc.update(
                "INSERT INTO assistant_release VALUES(?,?,?,?,?,?)",
                actor.organizationId(),
                previous + 1,
                hash,
                actor.id(),
                reason,
                now);
        jdbc.update(
                "UPDATE release_head SET revision=? WHERE organization_id=?",
                previous + 1,
                actor.organizationId());
        return new Revision(previous + 1, hash, reason, now);
    }

    private String store(Actor actor, Snapshot snapshot) {
        String body = json.write(snapshot), hash = hash(body);
        // 同内容并发保存先取得排他锁，避免重复键异常后的共享锁升级造成死锁；永不覆盖正文。
        jdbc.update(
                "INSERT INTO release_manifest VALUES(?,?,?) ON DUPLICATE KEY UPDATE"
                        + " content_hash=content_hash",
                actor.organizationId(),
                hash,
                body);
        String prior =
                jdbc.queryForObject(
                        "SELECT snapshot_json FROM release_manifest WHERE organization_id=? AND"
                                + " content_hash=? FOR UPDATE",
                        String.class,
                        actor.organizationId(),
                        hash);
        require(body.equals(prior), 500, "MANIFEST_INTEGRITY", "配置快照校验失败");
        return hash;
    }

    private void restoreTools(Actor actor, Map<String, Boolean> tools) {
        for (var entry : tools.entrySet())
            jdbc.update(
                    "UPDATE capability_setting SET enabled=?,revision=revision+1"
                            + " WHERE organization_id=? AND capability_id=? AND enabled<>?",
                    entry.getValue(),
                    actor.organizationId(),
                    entry.getKey(),
                    entry.getValue());
    }

    private void restoreLimits(
            Actor actor, RuntimeModels.Config current, RuntimeModels.Config target) {
        if (current.equals(target)) return;
        int revision =
                jdbc.queryForObject(
                        "SELECT revision FROM runtime_head WHERE organization_id=?",
                        Integer.class,
                        actor.organizationId());
        jdbc.update(
                "INSERT INTO runtime_revision VALUES(?,?,?,?,?,?)",
                actor.organizationId(),
                revision + 1,
                json.write(target),
                actor.id(),
                "统一发布包回滚",
                System.currentTimeMillis());
        jdbc.update(
                "UPDATE runtime_head SET revision=? WHERE organization_id=?",
                revision + 1,
                actor.organizationId());
    }

    private void restorePolicies(Actor actor, List<Policy> target) {
        Map<String, Policy> desired = new HashMap<>();
        target.forEach(policy -> desired.put(policy.documentId(), policy));
        for (Policy policy : target) {
            var hashes =
                    jdbc.queryForList(
                            "SELECT content_hash FROM policy_version WHERE organization_id=? AND"
                                    + " document_id=? AND version_no=?",
                            String.class,
                            actor.organizationId(),
                            policy.documentId(),
                            policy.version());
            require(
                    hashes.size() == 1 && hashes.getFirst().equals(policy.contentHash()),
                    409,
                    "RELEASE_INCOMPATIBLE",
                    "发布包引用的制度原文缺失或改变");
        }
        var documents =
                jdbc.query(
                        "SELECT id,published_version FROM policy_document WHERE organization_id=?"
                                + " ORDER BY id",
                        (rs, n) ->
                                new DocumentState(
                                        rs.getString(1), 0, 0, rs.getObject(2, Integer.class)),
                        actor.organizationId());
        for (var document : documents) {
            Integer next =
                    desired.containsKey(document.id())
                            ? desired.get(document.id()).version()
                            : null;
            if (Objects.equals(next, document.published())) continue;
            jdbc.update(
                    "UPDATE policy_document SET published_version=?,revision=revision+1 WHERE"
                            + " organization_id=? AND id=?",
                    next,
                    actor.organizationId(),
                    document.id());
            jdbc.update(
                    "INSERT INTO policy_audit VALUES(?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    actor.organizationId(),
                    document.id(),
                    actor.id(),
                    "RELEASE_ROLLBACK",
                    next == null ? 0 : next,
                    System.currentTimeMillis());
        }
    }

    private static String hash(String content) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private record Capture(int revision, String fingerprint, boolean drifted, Snapshot snapshot) {}

    private record LimitState(int revision, RuntimeModels.Config config) {}

    private record ToolState(String id, boolean enabled, int revision) {}

    private record DocumentState(String id, int revision, int latest, Integer published) {}

    private record State(
            int revision,
            int limitsRevision,
            List<ToolState> tools,
            List<DocumentState> documents) {}
}

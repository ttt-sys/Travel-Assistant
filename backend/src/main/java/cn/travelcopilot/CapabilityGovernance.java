package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;

import jakarta.validation.constraints.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** 组织级能力开关与脱敏调用审计。开关只收紧能力，不能替代申请和制度的资源权限。 */
@Service
public class CapabilityGovernance {
    private static final Set<String> IDS =
            Set.of(
                    "skill.rail",
                    "skill.flight",
                    "skill.hotel",
                    "skill.map",
                    "mcp.weather",
                    "mcp.policy");
    private final JdbcTemplate jdbc;
    private final SkillCatalog catalog;
    private final ReleaseService releases;

    public CapabilityGovernance(JdbcTemplate jdbc, SkillCatalog catalog, ReleaseService releases) {
        this.jdbc = jdbc;
        this.catalog = catalog;
        this.releases = releases;
    }

    /** 规划只加载选定交通及必要住宿指令；DEMO执行器消费其工具白名单，正文供适配真实模型时使用。 */
    public List<SkillCatalog.LoadedSkill> loadPlanning(
            Actor actor, String transportSkill, TripInput request) {
        List<String> ids = planningIds(transportSkill, request);
        authorize(actor, ids);
        return ids.stream()
                .map(id -> id.substring(6))
                .map(
                        id ->
                                new SkillCatalog.LoadedSkill(
                                        catalog.manifest(id), instructions(actor, id)))
                .toList();
    }

    /** 从当前发布包按ID读取正文；工具白名单始终来自服务端内置清单。 */
    public String instructions(Actor actor, String id) {
        catalog.manifest(id);
        return releases.assets(actor).skills().get(id);
    }

    /** 按固定顺序读组织配置；任务提交事务内加行锁，使配置复查与结果落库相对启停操作串行。 */
    public List<Setting> settings(Actor actor) {
        String lock =
                org.springframework.transaction.support.TransactionSynchronizationManager
                                .isActualTransactionActive()
                        ? " FOR UPDATE"
                        : "";
        return jdbc.query(
                "SELECT capability_id,enabled,revision FROM capability_setting WHERE"
                        + " organization_id=? ORDER BY capability_id"
                        + lock,
                (row, index) -> new Setting(row.getString(1), row.getBoolean(2), row.getInt(3)),
                actor.organizationId());
    }

    /** 仅组织管理员可修改；预期版本不符409，不修改其他组织。 */
    public Setting update(Actor actor, String id, SettingInput input) {
        TripService.role(actor, Role.ADMIN);
        require(IDS.contains(id), 404, "NOT_FOUND", "能力不存在");
        require(
                input != null
                        && input.enabled() != null
                        && input.revision() != null
                        && input.revision() >= 0,
                400,
                "INVALID_INPUT",
                "启停参数不合法");
        require(
                jdbc.update(
                                "UPDATE capability_setting SET enabled=?,revision=revision+1 WHERE"
                                        + " organization_id=? AND capability_id=? AND revision=?",
                                input.enabled(),
                                actor.organizationId(),
                                id,
                                input.revision())
                        == 1,
                409,
                "STALE_VERSION",
                "能力配置已改变，请刷新");
        return new Setting(id, input.enabled(), input.revision() + 1);
    }

    /** 获取启用配置快照。执行完成后必须调用recheck，拒绝禁用或配置变化后的迟到结果。 */
    public List<Setting> authorize(Actor actor, List<String> ids) {
        var byId = new HashMap<String, Setting>();
        settings(actor).forEach(setting -> byId.put(setting.id(), setting));
        var selected = new ArrayList<Setting>();
        for (String id : ids) {
            require(IDS.contains(id), 422, "TOOL_NOT_ALLOWED", "能力不在允许清单内");
            Setting setting = byId.get(id);
            require(setting != null && setting.enabled(), 409, "CAPABILITY_DISABLED", "所需能力已禁用");
            selected.add(setting);
        }
        return List.copyOf(selected);
    }

    /** 状态和版本均须与调用前一致；禁用后再次启用也不能接受旧调用的结果。 */
    public void recheck(Actor actor, List<Setting> observed) {
        require(
                authorize(actor, observed.stream().map(Setting::id).toList()).equals(observed),
                409,
                "CAPABILITY_CHANGED",
                "执行期间能力配置已变化，请重试");
    }

    /** 返回交通和实际需要的住宿能力ID；零晚住宿不加载酒店Skill。 */
    public List<String> planningIds(String transportSkill, TripInput request) {
        require(
                Set.of("rail", "flight").contains(transportSkill),
                400,
                "INVALID_SKILL",
                "交通Skill须为高铁或机票");
        return request.endDate().isAfter(request.startDate())
                ? List.of("skill." + transportSkill, "skill.hotel")
                : List.of("skill." + transportSkill);
    }

    /** 调用记录不保存原文；进程退出时RUNNING表示结果未知，不补写成功。 */
    public String begin(Actor actor, String tripId, String capabilityId, String operation) {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO"
                    + " capability_call(id,organization_id,owner_id,trip_id,capability_id,operation,status,started_at_ms)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                id,
                actor.organizationId(),
                actor.id(),
                tripId,
                capabilityId,
                operation,
                "RUNNING",
                System.currentTimeMillis());
        return id;
    }

    /** 仅结束本人的RUNNING记录；错误码为空表示成功，耗时采用单调时钟计算毫秒数。 */
    public void finish(Actor actor, String id, String errorCode, long startedNanos) {
        require(
                jdbc.update(
                                "UPDATE capability_call SET status=?,error_code=?,elapsed_ms=?"
                                        + " WHERE organization_id=? AND owner_id=? AND id=? AND"
                                        + " status='RUNNING'",
                                errorCode == null ? "SUCCEEDED" : "FAILED",
                                errorCode,
                                Math.max(0, (System.nanoTime() - startedNanos) / 1_000_000),
                                actor.organizationId(),
                                actor.id(),
                                id)
                        == 1,
                409,
                "CALL_STATE",
                "调用记录状态已改变");
    }

    /** 员工仅查看本人，管理员查看本组织；最近50条，不返回参数及响应原文。 */
    public List<CallLog> calls(Actor actor) {
        String condition = actor.role() == Role.ADMIN ? "" : " AND owner_id=?";
        Object[] values =
                actor.role() == Role.ADMIN
                        ? new Object[] {actor.organizationId()}
                        : new Object[] {actor.organizationId(), actor.id()};
        return jdbc.query(
                "SELECT"
                    + " id,trip_id,capability_id,operation,status,error_code,started_at_ms,elapsed_ms"
                    + " FROM capability_call WHERE organization_id=?"
                        + condition
                        + " ORDER BY started_at_ms DESC,id DESC LIMIT 50",
                (row, index) ->
                        new CallLog(
                                row.getString(1),
                                row.getString(2),
                                row.getString(3),
                                row.getString(4),
                                row.getString(5),
                                row.getString(6),
                                row.getLong(7),
                                (Long) row.getObject(8)),
                values);
    }

    public record Setting(String id, boolean enabled, int revision) {}

    public record SettingInput(@NotNull Boolean enabled, @NotNull @Min(0) Integer revision) {}

    public record CallLog(
            String id,
            String tripId,
            String capabilityId,
            String operation,
            String status,
            String errorCode,
            long startedAtMs,
            Long elapsedMs) {}
}

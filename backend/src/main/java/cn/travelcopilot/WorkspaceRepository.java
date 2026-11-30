package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.WorkspaceModels.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** 跨任务表的只读索引；复用当前组织、所有者及申请可见范围，管理员不获得业务访问权。 */
@Repository
public class WorkspaceRepository {
    private static final int PAGE_SIZE = 25;
    private static final Set<String> STATES =
            Set.of("ALL", "ACTIVE", "WAITING", "FAILED", "SUCCEEDED", "CANCELLED", "EXPIRED");
    private final JdbcTemplate jdbc;

    public WorkspaceRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 搜索精确任务/申请ID，筛选在分页前完成；统计与列表使用同一数据库快照。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Tasks tasks(Actor actor, int page, String state, String query) {
        require(actor.role() != Role.ADMIN, 403, "FORBIDDEN", "组织管理员请使用能力配置与调用审计入口");
        require(page >= 0 && page <= 1000, 400, "INVALID_PAGE", "页码范围为0–1000");
        require(STATES.contains(state), 400, "INVALID_FILTER", "任务状态筛选不正确");
        require(query != null && query.length() <= 36, 400, "INVALID_INPUT", "任务或申请编号最多36个字符");
        List<Object> args = new ArrayList<>();
        String union = taskUnion(actor, args);
        String source = " FROM (" + union + ") task_index";
        List<StatusCount> groups =
                jdbc.query(
                        "SELECT status,COUNT(*)" + source + " GROUP BY status",
                        (row, n) -> new StatusCount(row.getString(1), row.getLong(2)),
                        args.toArray());
        String where = " WHERE " + stateCondition(state);
        if (!query.isBlank()) {
            where += " AND (id=? OR trip_id=?)";
            args.add(query.trim());
            args.add(query.trim());
        }
        long total =
                jdbc.queryForObject("SELECT COUNT(*)" + source + where, Long.class, args.toArray());
        args.add(page * PAGE_SIZE);
        List<TaskRow> rows =
                jdbc.query(
                        "SELECT id,kind,trip_id,status,updated_at_ms"
                                + source
                                + where
                                + " ORDER BY updated_at_ms DESC,kind,id LIMIT 25 OFFSET ?",
                        (row, n) ->
                                new TaskRow(
                                        row.getString(1),
                                        TaskKind.valueOf(row.getString(2)),
                                        row.getString(3),
                                        row.getString(4),
                                        row.getLong(5)),
                        args.toArray());
        return new Tasks(new Page<>(rows, total, page, PAGE_SIZE), counts(groups));
    }

    private String taskUnion(Actor actor, List<Object> args) {
        List<String> selects = new ArrayList<>();
        if (actor.role() == Role.EMPLOYEE) {
            selects.add(select("agent_run", "trip_id", TaskKind.PLANNING, actor, args));
            selects.add(select("analysis_task", "trip_id", TaskKind.ANALYSIS, actor, args));
        }
        selects.add(
                select("coordination_run", "source_trip_id", TaskKind.COORDINATION, actor, args));
        if (actor.role() == Role.EMPLOYEE || actor.role() == Role.FINANCE) {
            selects.add(
                    select("remote_expense_run", "trip_id", TaskKind.REMOTE_EXPENSE, actor, args));
        }
        return String.join(" UNION ALL ", selects);
    }

    private String select(
            String table, String tripColumn, TaskKind kind, Actor actor, List<Object> args) {
        // 表名、列名和类型均来自本类固定调用，客户端无法控制SQL结构。
        String sql =
                "SELECT r.id,'"
                        + kind.name()
                        + "' AS kind,r."
                        + tripColumn
                        + " AS trip_id,r.status,r.updated_at_ms FROM "
                        + table
                        + " r JOIN travel_application t ON t.organization_id=r.organization_id AND"
                        + " t.id=r."
                        + tripColumn
                        + " WHERE r.organization_id=? AND r.owner_id=?";
        args.add(actor.organizationId());
        args.add(actor.id());
        if (actor.role() == Role.EMPLOYEE) {
            sql += " AND t.owner_id=?";
            args.add(actor.id());
        } else if (actor.role() == Role.MANAGER) {
            sql += " AND t.department_id=?";
            args.add(actor.departmentId());
        }
        if (kind == TaskKind.REMOTE_EXPENSE) {
            sql += " AND r.owner_role=?";
            args.add(actor.role().name());
        }
        return sql;
    }

    private String stateCondition(String state) {
        return switch (state) {
            case "ACTIVE" ->
                    "status IN"
                        + " ('QUEUED','RUNNING','SUBMITTING','REMOTE_RUNNING','CANCEL_REQUESTED')";
            case "WAITING" -> "status IN ('WAITING_USER','WAITING_CONFIRMATION','WAITING_RETRY')";
            case "ALL" -> "1=1";
            default -> "status='" + state + "'"; // 已通过固定集合校验。
        };
    }

    private Counts counts(List<StatusCount> groups) {
        long total = 0,
                active = 0,
                waiting = 0,
                succeeded = 0,
                failed = 0,
                cancelled = 0,
                expired = 0;
        for (StatusCount group : groups) {
            total += group.count();
            switch (group.status()) {
                case "QUEUED", "RUNNING", "SUBMITTING", "REMOTE_RUNNING", "CANCEL_REQUESTED" ->
                        active += group.count();
                case "WAITING_USER", "WAITING_CONFIRMATION", "WAITING_RETRY" ->
                        waiting += group.count();
                case "SUCCEEDED" -> succeeded += group.count();
                case "FAILED" -> failed += group.count();
                case "CANCELLED" -> cancelled += group.count();
                case "EXPIRED" -> expired += group.count();
                default -> throw new IllegalStateException("Unknown task status");
            }
        }
        return new Counts(total, active, waiting, succeeded, failed, cancelled, expired);
    }

    private record StatusCount(String status, long count) {}
}

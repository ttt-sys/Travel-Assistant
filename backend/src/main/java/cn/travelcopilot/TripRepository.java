package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 关系表是申请事实来源；组织、资源范围在查询阶段限定，行锁与版本号保护流程推进。 */
@Repository
public class TripRepository {
    private static final String APPLICATION_COLUMNS =
            "id,organization_id,department_id,owner_id,owner_name,status,version,created_at_ms,"
                + "updated_at_ms,origin,destination,start_date,end_date,purpose,budget_cents,"
                + "preferences,plan_revision,selected_plan_id,approved_plan_id,planning_json,meeting_location,departure_period,price_preference";
    private final JdbcTemplate jdbc;
    private final JsonCodec json;
    private final TripDetailsRepository details;

    public TripRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = new JsonCodec(json);
        this.details = new TripDetailsRepository(jdbc, this.json);
    }

    /** 员工本人、经理本部门、财务本组织；管理员不因管理身份获得差旅读取权。每页最多50条。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Trip> list(Actor actor, int page) {
        var args = new ArrayList<Object>();
        String scope = scope(actor, args);
        args.add(page * 50);
        return jdbc.query(
                "SELECT "
                        + APPLICATION_COLUMNS
                        + " FROM travel_application WHERE "
                        + scope
                        + " ORDER BY created_at_ms DESC,id LIMIT 50 OFFSET ?",
                (rs, n) -> read(rs),
                args.toArray());
    }

    /** 权限范围内搜索全部申请，先筛选再分页；关键词按字面匹配，不把%与_当作通配符。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public WorkspaceModels.Page<Trip> search(Actor actor, int page, String state, String query) {
        require(page >= 0 && page <= 1000, 400, "INVALID_PAGE", "页码范围为0–1000");
        require(
                java.util.Set.of("ALL", "PENDING", "COMPLETED").contains(state),
                400,
                "INVALID_FILTER",
                "申请状态筛选不正确");
        require(query != null && query.length() <= 100, 400, "INVALID_INPUT", "关键词最多100个字符");
        var args = new ArrayList<Object>();
        String condition = scope(actor, args);
        if (state.equals("COMPLETED")) condition += " AND status='COMPLETED'";
        if (state.equals("PENDING")) {
            condition +=
                    switch (actor.role()) {
                        case MANAGER -> " AND status='SUBMITTED'";
                        case FINANCE -> " AND status='EXPENSE_SUBMITTED'";
                        default ->
                                " AND status IN"
                                    + " ('DRAFT','REJECTED','APPROVED','BOOKING_UNKNOWN','BOOKED','EXPENSE_REJECTED')";
                    };
        }
        if (!query.isBlank()) {
            String literal =
                    "%"
                            + query.trim().replace("!", "!!").replace("%", "!%").replace("_", "!_")
                            + "%";
            condition +=
                    " AND (origin LIKE ? ESCAPE '!' OR destination LIKE ? ESCAPE '!' OR purpose"
                        + " LIKE ? ESCAPE '!' OR owner_name LIKE ? ESCAPE '!')";
            for (int index = 0; index < 4; index++) args.add(literal);
        }
        long total =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM travel_application WHERE " + condition,
                        Long.class,
                        args.toArray());
        args.add(page * 50);
        List<Trip> rows =
                jdbc.query(
                        "SELECT "
                                + APPLICATION_COLUMNS
                                + " FROM travel_application WHERE "
                                + condition
                                + " ORDER BY created_at_ms DESC,id LIMIT 50 OFFSET ?",
                        (rs, n) -> read(rs),
                        args.toArray());
        return new WorkspaceModels.Page<>(rows, total, page, 50);
    }

    /** 不可见与不存在统一404。lock=true仅由外层写事务使用；子表在同一事务快照内读取。 */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Trip get(String id, Actor actor, boolean lock) {
        var args = new ArrayList<Object>();
        String scope = scope(actor, args);
        args.add(id);
        var rows =
                jdbc.query(
                        "SELECT "
                                + APPLICATION_COLUMNS
                                + " FROM travel_application WHERE "
                                + scope
                                + " AND id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, n) -> read(rs),
                        args.toArray());
        require(rows.size() == 1, 404, "NOT_FOUND", "差旅申请不存在或无权访问");
        return rows.getFirst();
    }

    /** 仅对已授权申请返回保留的方案批次，不能按裸方案ID跨组织读取。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<PlanRevision> planHistory(String id, Actor actor) {
        return details.history(get(id, actor, false));
    }

    /** 新申请及其子记录由调用方事务原子插入；组织、部门取自认证上下文。 */
    public void insert(Trip trip) {
        var input = trip.request;
        jdbc.update(
                "INSERT INTO"
                    + " travel_application(id,organization_id,department_id,owner_id,owner_name,status,version,created_at_ms,updated_at_ms,origin,destination,start_date,end_date,purpose,budget_cents,preferences,plan_revision,selected_plan_id,approved_plan_id,planning_json)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                trip.id,
                trip.organizationId,
                trip.departmentId,
                trip.ownerId,
                trip.ownerName,
                trip.status.name(),
                trip.version,
                trip.createdAt.toEpochMilli(),
                trip.updatedAt.toEpochMilli(),
                input.origin(),
                input.destination(),
                input.startDate(),
                input.endDate(),
                input.purpose(),
                input.budgetCents(),
                input.preferences(),
                trip.planRevision,
                trip.selectedPlanId,
                trip.approvedPlan == null ? null : trip.approvedPlan.id(),
                json.write(trip.planning));
        // V3历史迁移仍调用本入口且当时尚无V5列；仅带新约束的在线请求写扩展字段。
        if (input.meetingLocation() != null
                || input.departurePeriod() != null
                || input.pricePreference() != null) {
            jdbc.update(
                    "UPDATE travel_application SET"
                            + " meeting_location=?,departure_period=?,price_preference=? WHERE"
                            + " organization_id=? AND id=?",
                    input.meetingLocation(),
                    input.departurePeriod() == null ? null : input.departurePeriod().name(),
                    input.pricePreference() == null ? null : input.pricePreference().name(),
                    trip.organizationId,
                    trip.id);
        }
        details.save(trip);
    }

    /** 条件更新递增版本。子表失败会使外层事务回滚，审计不会先于业务独立提交。 */
    public void save(Trip trip) {
        int oldVersion = trip.version;
        trip.version++;
        trip.updatedAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var input = trip.request;
        int count =
                jdbc.update(
                        "UPDATE travel_application SET"
                            + " status=?,version=?,updated_at_ms=?,origin=?,destination=?,start_date=?,end_date=?,purpose=?,budget_cents=?,preferences=?,plan_revision=?,selected_plan_id=?,approved_plan_id=?,planning_json=?,meeting_location=?,departure_period=?,price_preference=?"
                            + " WHERE organization_id=? AND id=? AND version=?",
                        trip.status.name(),
                        trip.version,
                        trip.updatedAt.toEpochMilli(),
                        input.origin(),
                        input.destination(),
                        input.startDate(),
                        input.endDate(),
                        input.purpose(),
                        input.budgetCents(),
                        input.preferences(),
                        trip.planRevision,
                        trip.selectedPlanId,
                        trip.approvedPlan == null ? null : trip.approvedPlan.id(),
                        json.write(trip.planning),
                        input.meetingLocation(),
                        input.departurePeriod() == null ? null : input.departurePeriod().name(),
                        input.pricePreference() == null ? null : input.pricePreference().name(),
                        trip.organizationId,
                        trip.id,
                        oldVersion);
        require(count == 1, 409, "STALE_VERSION", "申请已更新，请刷新后重试");
        details.save(trip);
    }

    /** 在已持有申请锁的事务中记录审批决定；版本号指向本次待提交的申请版本。 */
    public void recordApproval(Trip trip, Actor actor, Decision decision, String stage) {
        jdbc.update(
                "INSERT INTO"
                    + " approval_record(id,organization_id,trip_id,stage,approved,note,actor_id,actor_name,decided_at_ms,application_version,plan_revision)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                trip.organizationId,
                trip.id,
                stage,
                decision.approved(),
                decision.note(),
                actor.id(),
                actor.name(),
                Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toEpochMilli(),
                trip.version + 1,
                trip.planRevision);
    }

    private String scope(Actor actor, List<Object> args) {
        require(actor.role() != Role.ADMIN, 403, "FORBIDDEN", "组织管理员不具备差旅数据访问权限");
        args.add(actor.organizationId());
        String scope = "organization_id=?";
        if (actor.role() == Role.EMPLOYEE) {
            scope += " AND owner_id=?";
            args.add(actor.id());
        }
        if (actor.role() == Role.MANAGER) {
            scope += " AND department_id=?";
            args.add(actor.departmentId());
        }
        return scope;
    }

    private Trip read(ResultSet rs) throws SQLException {
        Trip trip = new Trip();
        trip.id = rs.getString("id");
        trip.organizationId = rs.getString("organization_id");
        trip.departmentId = rs.getString("department_id");
        trip.ownerId = rs.getString("owner_id");
        trip.ownerName = rs.getString("owner_name");
        trip.status = Status.valueOf(rs.getString("status"));
        trip.version = rs.getInt("version");
        trip.createdAt = Instant.ofEpochMilli(rs.getLong("created_at_ms"));
        trip.updatedAt = Instant.ofEpochMilli(rs.getLong("updated_at_ms"));
        trip.request =
                new TripInput(
                        rs.getString("origin"),
                        rs.getString("destination"),
                        rs.getDate("start_date").toLocalDate(),
                        rs.getDate("end_date").toLocalDate(),
                        rs.getString("purpose"),
                        rs.getLong("budget_cents"),
                        rs.getString("preferences"),
                        rs.getString("meeting_location"),
                        rs.getString("departure_period") == null
                                ? null
                                : ConversationModels.DeparturePeriod.valueOf(
                                        rs.getString("departure_period")),
                        rs.getString("price_preference") == null
                                ? null
                                : ConversationModels.PricePreference.valueOf(
                                        rs.getString("price_preference")));
        trip.planRevision = rs.getInt("plan_revision");
        trip.selectedPlanId = rs.getString("selected_plan_id");
        trip.planning = json.read(rs.getString("planning_json"), Planning.class);
        details.load(trip, rs.getString("approved_plan_id"));
        return trip;
    }
}

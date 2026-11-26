package cn.travelcopilot;

import cn.travelcopilot.FulfillmentModels.*;
import cn.travelcopilot.Models.Trip;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 分项任务与待发送动作共用一份事务快照；外部调用完成后凭租约令牌提交，迟到结果不会覆盖新执行。 */
@Repository
public class FulfillmentRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;

    public FulfillmentRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.json = new JsonCodec(mapper);
    }

    /** 必须先锁申请再锁任务；所有写路径遵守同一顺序。 */
    Task find(Trip trip, boolean lock) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM travel_fulfillment WHERE organization_id=? AND"
                                + " trip_id=? AND plan_revision=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, n) -> json.read(rs.getString(1), Task.class),
                        trip.organizationId,
                        trip.id,
                        trip.planRevision);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    void insert(Task task) {
        jdbc.update(
                "INSERT INTO"
                    + " travel_fulfillment(id,organization_id,owner_id,trip_id,plan_revision,status,next_attempt_ms,lease_until_ms,snapshot_json)"
                    + " VALUES(?,?,?,?,?,?,?,0,?)",
                task.id,
                task.organizationId,
                task.ownerId,
                task.tripId,
                task.planRevision,
                task.status.name(),
                task.nextAttemptMs,
                json.write(task));
    }

    Task findById(Trip trip, String id) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM travel_fulfillment WHERE organization_id=? AND"
                                + " trip_id=? AND id=? FOR UPDATE",
                        (rs, n) -> json.read(rs.getString(1), Task.class),
                        trip.organizationId,
                        trip.id,
                        id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    void save(Task task, String token, long leaseUntilMs) {
        int count =
                jdbc.update(
                        "UPDATE travel_fulfillment SET"
                            + " status=?,next_attempt_ms=?,lease_token=?,lease_until_ms=?,snapshot_json=?"
                            + " WHERE organization_id=? AND id=?",
                        task.status.name(),
                        task.nextAttemptMs,
                        token,
                        leaseUntilMs,
                        json.write(task),
                        task.organizationId,
                        task.id);
        BusinessException.require(count == 1, 409, "TASK_CONFLICT", "预订任务不存在");
    }

    boolean owns(Task task, String token) {
        return jdbc.queryForObject(
                        "SELECT COUNT(*) FROM travel_fulfillment WHERE organization_id=? AND id=?"
                                + " AND lease_token=? AND lease_until_ms>?",
                        Integer.class,
                        task.organizationId,
                        task.id,
                        token,
                        System.currentTimeMillis())
                == 1;
    }

    record Due(String organizationId, String ownerId, String tripId, String id) {}

    List<Due> due() {
        long now = System.currentTimeMillis();
        return jdbc.query(
                "SELECT organization_id,owner_id,trip_id,id FROM travel_fulfillment WHERE status IN"
                    + " ('WAITING_APPROVAL','QUOTING','BOOKING','COMPENSATING') AND"
                    + " next_attempt_ms<=? AND lease_until_ms<=? ORDER BY next_attempt_ms LIMIT 20",
                (rs, n) ->
                        new Due(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                now,
                now);
    }

    boolean available(Task task) {
        return jdbc.queryForObject(
                        "SELECT COUNT(*) FROM travel_fulfillment WHERE id=? AND lease_until_ms<=?",
                        Integer.class,
                        task.id,
                        System.currentTimeMillis())
                == 1;
    }
}

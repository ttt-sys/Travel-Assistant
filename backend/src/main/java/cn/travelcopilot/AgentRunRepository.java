package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;

/** 任务、步骤、事件和幂等回执存储；写操作由调用方事务包围并锁定任务行。 */
@Repository
public class AgentRunRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec codec;

    public AgentRunRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.codec = new JsonCodec(mapper);
    }

    Checkpoint get(Actor actor, String id, boolean lock) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM agent_run WHERE organization_id=? AND owner_id=?"
                                + " AND id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, row) -> codec.read(rs.getString(1), Checkpoint.class),
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(rows.size() == 1, 404, "NOT_FOUND", "任务不存在或不可见");
        return rows.getFirst();
    }

    Checkpoint findRequest(Actor actor, String requestId) {
        var rows =
                jdbc.query(
                        "SELECT r.snapshot_json FROM agent_run r JOIN agent_request_key k ON"
                                + " k.organization_id=r.organization_id AND k.run_id=r.id WHERE"
                                + " k.organization_id=? AND k.owner_id=? AND k.request_id=?",
                        (rs, row) -> codec.read(rs.getString(1), Checkpoint.class),
                        actor.organizationId(),
                        actor.id(),
                        requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    Checkpoint findVersion(Actor actor, String tripId, int version) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json FROM agent_run WHERE organization_id=? AND owner_id=?"
                                + " AND trip_id=? AND trip_version=?",
                        (rs, row) -> codec.read(rs.getString(1), Checkpoint.class),
                        actor.organizationId(),
                        actor.id(),
                        tripId,
                        version);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    List<RunView> list(Actor actor, String tripId) {
        return jdbc.query(
                "SELECT snapshot_json FROM agent_run WHERE organization_id=? AND owner_id=? AND"
                        + " trip_id=? ORDER BY updated_at_ms DESC,id DESC LIMIT 20",
                (rs, row) -> codec.read(rs.getString(1), Checkpoint.class).view(),
                actor.organizationId(),
                actor.id(),
                tripId);
    }

    void insert(Checkpoint run) {
        jdbc.update(
                "INSERT INTO"
                    + " agent_run(id,organization_id,owner_id,trip_id,trip_version,request_id,status,lease_until_ms,updated_at_ms,snapshot_json)"
                    + " VALUES(?,?,?,?,?,?,?,0,?,?)",
                run.id,
                run.organizationId,
                run.ownerId,
                run.tripId,
                run.tripVersion,
                run.requestId,
                run.status.name(),
                run.updatedAt.toEpochMilli(),
                codec.write(run));
        bindRequest(run, run.requestId);
    }

    void bindRequest(Checkpoint run, String requestId) {
        jdbc.update(
                "INSERT INTO agent_request_key(organization_id,owner_id,request_id,run_id)"
                        + " VALUES(?,?,?,?)",
                run.organizationId,
                run.ownerId,
                requestId,
                run.id);
    }

    void save(Checkpoint run, String token, long leaseUntilMillis) {
        int affected =
                jdbc.update(
                        "UPDATE agent_run SET"
                            + " status=?,lease_token=?,lease_until_ms=?,updated_at_ms=?,snapshot_json=?"
                            + " WHERE organization_id=? AND owner_id=? AND id=?",
                        run.status.name(),
                        token,
                        leaseUntilMillis,
                        run.updatedAt.toEpochMilli(),
                        codec.write(run),
                        run.organizationId,
                        run.ownerId,
                        run.id);
        require(affected == 1, 409, "TASK_CONFLICT", "任务已变化，请刷新");
    }

    /** 仅内部调度可跨组织扫描，批量上限 20；资源操作仍重新解析组织内的员工身份。 */
    List<String> due(long nowMillis) {
        return jdbc.query(
                "SELECT id FROM agent_run WHERE status IN ('QUEUED','RUNNING') AND"
                        + " lease_until_ms<=? ORDER BY updated_at_ms,id LIMIT 20",
                (rs, row) -> rs.getString(1),
                nowMillis);
    }

    Lease lockInternal(String id) {
        return readInternal(id, true);
    }

    /** 调度预读不持有行锁，便于事务外读取私有对象；提交前必须重新加锁核对事件序号与租约。 */
    Lease readInternal(String id) {
        return readInternal(id, false);
    }

    private Lease readInternal(String id, boolean lock) {
        var rows =
                jdbc.query(
                        "SELECT snapshot_json,lease_token,lease_until_ms FROM agent_run WHERE id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, row) ->
                                new Lease(
                                        codec.read(rs.getString(1), Checkpoint.class),
                                        rs.getString(2),
                                        rs.getLong(3)),
                        id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    void event(Checkpoint run, String type, String message) {
        run.updatedAt = Instant.now();
        var event = new RunEvent(++run.lastEventSequence, type, message, run.status, run.updatedAt);
        jdbc.update(
                "INSERT INTO agent_event(organization_id,run_id,sequence_no,snapshot_json)"
                        + " VALUES(?,?,?,?)",
                run.organizationId,
                run.id,
                event.sequence(),
                codec.write(event));
    }

    List<RunEvent> events(Actor actor, String id, int after) {
        return jdbc.query(
                "SELECT e.snapshot_json FROM agent_event e JOIN agent_run r ON"
                    + " r.organization_id=e.organization_id AND r.id=e.run_id WHERE"
                    + " r.organization_id=? AND r.owner_id=? AND r.id=? AND e.sequence_no>? ORDER"
                    + " BY e.sequence_no LIMIT 200",
                (rs, row) -> codec.read(rs.getString(1), RunEvent.class),
                actor.organizationId(),
                actor.id(),
                id,
                after);
    }

    void insertStep(Checkpoint run, RunStep step, JsonNode arguments) {
        jdbc.update(
                "INSERT INTO"
                    + " agent_step(organization_id,run_id,sequence_no,tool_name,status,arguments_json,snapshot_json)"
                    + " VALUES(?,?,?,?,?,?,?)",
                run.organizationId,
                run.id,
                step.sequence(),
                step.toolName(),
                step.status(),
                codec.write(arguments),
                codec.write(step));
    }

    void finishStep(Checkpoint run, RunStep step, JsonNode result) {
        jdbc.update(
                "UPDATE agent_step SET status=?,result_json=?,snapshot_json=? WHERE"
                        + " organization_id=? AND run_id=? AND sequence_no=?",
                step.status(),
                codec.write(result),
                codec.write(step),
                run.organizationId,
                run.id,
                step.sequence());
    }

    Integer effectVersion(Checkpoint run) {
        var versions =
                jdbc.query(
                        "SELECT trip_version FROM agent_effect WHERE organization_id=? AND run_id=?"
                                + " AND operation='SAVE_PLANS'",
                        (rs, row) -> rs.getInt(1),
                        run.organizationId,
                        run.id);
        return versions.isEmpty() ? null : versions.getFirst();
    }

    void recordEffect(Checkpoint run, int version) {
        jdbc.update(
                "INSERT INTO"
                    + " agent_effect(organization_id,run_id,operation,trip_version,created_at_ms)"
                    + " VALUES(?,?,'SAVE_PLANS',?,?)",
                run.organizationId,
                run.id,
                version,
                Instant.now().toEpochMilli());
    }
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.CoordinationModels.*;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 根任务和节点同事务持久化；写调用必须先持有根任务行锁，根→子任务→申请的锁序固定。 */
@Repository
public class CoordinationRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec codec;

    public CoordinationRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        codec = new JsonCodec(mapper);
    }

    Run get(Actor actor, String id, boolean lock) {
        List<Run> runs =
                jdbc.query(
                        "SELECT snapshot_json FROM coordination_run WHERE organization_id=? AND"
                                + " owner_id=? AND id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, row) -> codec.read(rs.getString(1), Run.class),
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(runs.size() == 1, 404, "NOT_FOUND", "协作任务不存在或不可见");
        return runs.getFirst();
    }

    Run findRequest(Actor actor, String requestId) {
        List<Run> runs =
                jdbc.query(
                        "SELECT snapshot_json FROM coordination_run WHERE organization_id=? AND"
                                + " owner_id=? AND request_id=?",
                        (rs, row) -> codec.read(rs.getString(1), Run.class),
                        actor.organizationId(),
                        actor.id(),
                        requestId);
        return runs.isEmpty() ? null : runs.getFirst();
    }

    List<View> list(Actor actor, String tripId) {
        return jdbc.query(
                "SELECT snapshot_json FROM coordination_run WHERE organization_id=? AND owner_id=?"
                    + " AND (source_trip_id=? OR id IN (SELECT run_id FROM coordination_node WHERE"
                    + " organization_id=? AND planner_run_id IN (SELECT id FROM agent_run WHERE"
                    + " organization_id=? AND trip_id=?))) ORDER BY updated_at_ms DESC,id DESC"
                    + " LIMIT 20",
                (rs, row) -> codec.read(rs.getString(1), Run.class).view(),
                actor.organizationId(),
                actor.id(),
                tripId,
                actor.organizationId(),
                actor.organizationId(),
                tripId);
    }

    void insert(Run run) {
        jdbc.update(
                "INSERT INTO"
                    + " coordination_run(id,organization_id,owner_id,source_trip_id,parent_run_id,request_id,status,revision,updated_at_ms,snapshot_json)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                run.id,
                run.organizationId,
                run.ownerId,
                run.sourceTripId,
                run.parentRunId,
                run.input.requestId(),
                run.status.name(),
                run.revision,
                run.updatedAtMs,
                codec.write(run));
        for (int index = 0; index < run.nodes.size(); index++) {
            Node node = run.nodes.get(index);
            jdbc.update(
                    "INSERT INTO"
                        + " coordination_node(organization_id,run_id,id,parent_id,agent_kind,sequence_no,status,snapshot_json)"
                        + " VALUES(?,?,?,?,?,?,?,?)",
                    run.organizationId,
                    run.id,
                    node.id,
                    node.parentId,
                    node.agent.name(),
                    index,
                    node.status.name(),
                    codec.write(node));
        }
    }

    void save(Run run, long nowMillis) {
        run.revision++;
        run.updatedAtMs = nowMillis;
        require(
                jdbc.update(
                                "UPDATE coordination_run SET"
                                    + " status=?,revision=?,updated_at_ms=?,snapshot_json=? WHERE"
                                    + " organization_id=? AND owner_id=? AND id=?",
                                run.status.name(),
                                run.revision,
                                run.updatedAtMs,
                                codec.write(run),
                                run.organizationId,
                                run.ownerId,
                                run.id)
                        == 1,
                409,
                "COORDINATION_CONFLICT",
                "协作任务已变化");
        for (int index = 0; index < run.nodes.size(); index++) {
            Node node = run.nodes.get(index);
            int changed =
                    jdbc.update(
                            "UPDATE coordination_node SET status=?,planner_run_id=?,snapshot_json=?"
                                    + " WHERE organization_id=? AND run_id=? AND id=?",
                            node.status.name(),
                            node.plannerRunId,
                            codec.write(node),
                            run.organizationId,
                            run.id,
                            node.id);
            if (changed == 0)
                jdbc.update(
                        "INSERT INTO"
                            + " coordination_node(organization_id,run_id,id,parent_id,agent_kind,sequence_no,status,snapshot_json)"
                            + " VALUES(?,?,?,?,?,?,?,?)",
                        run.organizationId,
                        run.id,
                        node.id,
                        node.parentId,
                        node.agent.name(),
                        index,
                        node.status.name(),
                        codec.write(node));
        }
    }

    /** 有界内部调度；身份和资源权限在每次推进时重新从数据库核验。 */
    List<String> due() {
        return jdbc.query(
                "SELECT id FROM coordination_run WHERE status IN ('QUEUED','RUNNING') ORDER BY"
                        + " updated_at_ms,id LIMIT 20",
                (rs, row) -> rs.getString(1));
    }

    Run lockInternal(String id) {
        List<Run> runs =
                jdbc.query(
                        "SELECT snapshot_json FROM coordination_run WHERE id=? FOR UPDATE",
                        (rs, row) -> codec.read(rs.getString(1), Run.class),
                        id);
        return runs.isEmpty() ? null : runs.getFirst();
    }
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AnalysisModels.*;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.util.*;

/** 任务与小型报表同库原子提交；状态 CAS 阻止旧执行覆盖取消、重试或恢复后的结果。 */
@Repository
public class AnalysisRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;

    public AnalysisRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        json = new JsonCodec(mapper);
    }

    void lockOwner(Actor actor) {
        jdbc.queryForObject(
                "SELECT id FROM app_user WHERE organization_id=? AND id=? FOR UPDATE",
                String.class,
                actor.organizationId(),
                actor.id());
    }

    Task byRequest(Actor actor, String requestId) {
        var rows =
                jdbc.query(
                        "SELECT * FROM analysis_task WHERE organization_id=? AND owner_id=? AND"
                                + " request_id=?",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        requestId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    Task owned(Actor actor, String id) {
        var rows =
                jdbc.query(
                        "SELECT * FROM analysis_task WHERE organization_id=? AND owner_id=? AND"
                                + " id=?",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(!rows.isEmpty(), 404, "NOT_FOUND", "报表任务不存在或无权访问");
        return rows.getFirst();
    }

    List<View> list(Actor actor, String tripId) {
        return jdbc
                .query(
                        "SELECT * FROM analysis_task WHERE organization_id=? AND owner_id=? AND"
                                + " trip_id=? ORDER BY created_at_ms DESC,id LIMIT 50",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        tripId)
                .stream()
                .map(Task::view)
                .toList();
    }

    void checkCapacity(Actor actor) {
        int active =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM analysis_task WHERE organization_id=? AND owner_id=?"
                                + " AND status IN ('QUEUED','RUNNING')",
                        Integer.class,
                        actor.organizationId(),
                        actor.id());
        require(active < 5, 429, "ANALYSIS_LIMIT", "每人最多同时保留5个待执行报表");
    }

    void insert(
            Actor actor, String tripId, StartInput input, Snapshot snapshot, String id, long now) {
        jdbc.update(
                "INSERT INTO"
                    + " analysis_task(id,organization_id,owner_id,trip_id,request_id,trip_version,kind,status,attempt,input_json,created_at_ms,updated_at_ms,lease_until_ms,expires_at_ms)"
                    + " VALUES(?,?,?,?,?,?,?,'QUEUED',0,?,?,?,0,0)",
                id,
                actor.organizationId(),
                actor.id(),
                tripId,
                input.requestId(),
                input.version(),
                input.kind().name(),
                json.write(snapshot),
                now,
                now);
    }

    /** 必须由短事务调用；竞争者采用状态条件更新，不在数据库锁内执行容器。 */
    Task claim(long now) {
        var rows =
                jdbc.query(
                        "SELECT * FROM analysis_task WHERE status='QUEUED' ORDER BY"
                                + " created_at_ms,id LIMIT 1",
                        this::read);
        if (rows.isEmpty()) return null;
        Task task = rows.getFirst();
        String execution = UUID.randomUUID().toString();
        int changed =
                jdbc.update(
                        "UPDATE analysis_task SET"
                            + " status='RUNNING',attempt=attempt+1,execution_id=?,updated_at_ms=?,lease_until_ms=?,first_started_at_ms=COALESCE(first_started_at_ms,?)"
                            + " WHERE id=? AND status='QUEUED'",
                        execution,
                        now,
                        now + 60000,
                        // 迁移前已执行的旧任务不把重试时间伪装成首次执行时间。
                        task.view().attempt() == 0 ? Long.valueOf(now) : null,
                        task.view().id());
        return changed == 0
                ? null
                : jdbc.queryForObject(
                        "SELECT * FROM analysis_task WHERE id=?", this::read, task.view().id());
    }

    void succeed(Task task, Report report, long now) {
        jdbc.update(
                "UPDATE analysis_task SET"
                    + " status='SUCCEEDED',report_json=?,updated_at_ms=?,expires_at_ms=?,lease_until_ms=0"
                    + " WHERE id=? AND execution_id=? AND status='RUNNING' AND lease_until_ms>?",
                json.write(report),
                now,
                now + 7 * 86400000L,
                task.view().id(),
                task.executionId(),
                now);
    }

    void fail(Task task, String code, long now) {
        jdbc.update(
                "UPDATE analysis_task SET"
                    + " status='FAILED',error_code=?,updated_at_ms=?,lease_until_ms=0 WHERE id=?"
                    + " AND execution_id=? AND status='RUNNING'",
                code,
                now,
                task.view().id(),
                task.executionId());
    }

    void cancel(Task task, long now) {
        jdbc.update(
                "UPDATE analysis_task SET status='CANCELLED',updated_at_ms=?,lease_until_ms=0 WHERE"
                        + " id=? AND status IN ('QUEUED','RUNNING')",
                now,
                task.view().id());
    }

    void retry(Task task, long now) {
        require(
                jdbc.update(
                                "UPDATE analysis_task SET"
                                    + " status='QUEUED',execution_id=NULL,error_code=NULL,updated_at_ms=?"
                                    + " WHERE id=? AND status='FAILED' AND attempt<3",
                                now,
                                task.view().id())
                        == 1,
                409,
                "ANALYSIS_STATE",
                "仅失败任务可以重试，最多执行3次");
    }

    /** 恢复仅标记中断，不猜测容器结果；重试使用新的执行标识。过期正文分批清除。 */
    void maintain(long now) {
        jdbc.update(
                "UPDATE analysis_task SET"
                    + " status='FAILED',error_code='SANDBOX_INTERRUPTED',updated_at_ms=?,lease_until_ms=0"
                    + " WHERE status='RUNNING' AND lease_until_ms<=?",
                now,
                now);
        var expired =
                jdbc.queryForList(
                        "SELECT id FROM analysis_task WHERE status='SUCCEEDED' AND expires_at_ms<=?"
                                + " LIMIT 100",
                        String.class,
                        now);
        for (String id : expired)
            jdbc.update(
                    "UPDATE analysis_task SET status='EXPIRED',report_json=NULL,updated_at_ms=?"
                            + " WHERE id=? AND status='SUCCEEDED' AND expires_at_ms<=?",
                    now,
                    id,
                    now);
    }

    private Task read(ResultSet rs, int index) throws SQLException {
        var view =
                new View(
                        rs.getString("id"),
                        rs.getString("trip_id"),
                        rs.getInt("trip_version"),
                        Kind.valueOf(rs.getString("kind")),
                        State.valueOf(rs.getString("status")),
                        rs.getInt("attempt"),
                        rs.getString("error_code"),
                        rs.getLong("created_at_ms"),
                        rs.getLong("updated_at_ms"),
                        rs.getLong("expires_at_ms"));
        return new Task(
                view,
                rs.getString("organization_id"),
                rs.getString("owner_id"),
                rs.getString("request_id"),
                rs.getString("execution_id"),
                json.read(rs.getString("input_json"), Snapshot.class),
                rs.getString("report_json"));
    }
}

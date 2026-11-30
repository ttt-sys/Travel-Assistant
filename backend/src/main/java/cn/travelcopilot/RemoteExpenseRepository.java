package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.Actor;
import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.util.*;

/** 本地远程任务回执库；租约保护认领，revision隔离取消、重试与迟到响应。 */
@Repository
public class RemoteExpenseRepository {
    private static final String COLUMNS =
            "id,organization_id,owner_id,owner_role,trip_id,trip_version,request_id,status,remote_task_id,remote_state,recovery_count,cancel_requested,error_code,snapshot_json,result_json,revision,deadline_at_ms,created_at_ms,updated_at_ms";
    private final JdbcTemplate jdbc;
    private final JsonCodec json;

    public RemoteExpenseRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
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

    Task findRequest(Actor actor, String requestId) {
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_run WHERE organization_id=? AND owner_id=?"
                                + " AND request_id=?",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        requestId);
        return tasks.isEmpty() ? null : tasks.getFirst();
    }

    Task owned(Actor actor, String id) {
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_run WHERE organization_id=? AND owner_id=?"
                                + " AND id=?",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(!tasks.isEmpty(), 404, "NOT_FOUND", "远程协作任务不存在或无权访问");
        return tasks.getFirst();
    }

    List<View> list(Actor actor, String tripId) {
        return jdbc
                .query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_run WHERE organization_id=? AND owner_id=?"
                                + " AND owner_role=? AND trip_id=? ORDER BY created_at_ms DESC,id"
                                + " LIMIT 20",
                        this::read,
                        actor.organizationId(),
                        actor.id(),
                        actor.role().name(),
                        tripId)
                .stream()
                .map(Task::view)
                .toList();
    }

    void capacity(Actor actor) {
        int active =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM remote_expense_run WHERE organization_id=? AND"
                                + " owner_id=? AND status IN"
                                + " ('QUEUED','SUBMITTING','REMOTE_RUNNING','CANCEL_REQUESTED')",
                        Integer.class,
                        actor.organizationId(),
                        actor.id());
        require(active < 3, 429, "A2A_CAPACITY", "每人最多3个执行中的远程报销任务");
    }

    void insert(Actor actor, String id, StartInput input, Snapshot snapshot, long now) {
        jdbc.update(
                "INSERT INTO"
                    + " remote_expense_run(id,organization_id,owner_id,owner_role,trip_id,trip_version,request_id,status,recovery_count,cancel_requested,snapshot_json,revision,lease_until_ms,deadline_at_ms,next_poll_at_ms,created_at_ms,updated_at_ms)"
                    + " VALUES(?,?,?,?,?,?,?,'QUEUED',0,FALSE,?,0,0,?,?,?,?)",
                id,
                actor.organizationId(),
                actor.id(),
                actor.role().name(),
                snapshot.tripId(),
                input.version(),
                input.requestId(),
                json.write(snapshot),
                now + 90000,
                now,
                now,
                now);
    }

    /** 短事务内CAS认领。进程中断后租约过期再次读取同一本地ID，不另造messageId。 */
    Task claim(long now) {
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_run WHERE status IN"
                                + " ('QUEUED','SUBMITTING','REMOTE_RUNNING','CANCEL_REQUESTED') AND"
                                + " lease_until_ms<=? AND next_poll_at_ms<=? ORDER BY"
                                + " next_poll_at_ms,id LIMIT 1",
                        this::read,
                        now,
                        now);
        if (tasks.isEmpty()) return null;
        Task task = tasks.getFirst();
        int changed =
                jdbc.update(
                        "UPDATE remote_expense_run SET"
                            + " status=?,revision=revision+1,lease_until_ms=?,updated_at_ms=?,first_started_at_ms=COALESCE(first_started_at_ms,?)"
                            + " WHERE id=? AND revision=? AND lease_until_ms<=?",
                        task.view().status() == State.QUEUED
                                ? State.SUBMITTING.name()
                                : task.view().status().name(),
                        now + 30000,
                        now,
                        // 轮询或租约恢复不能为迁移前运行中的任务补造首次执行时间。
                        task.view().status() == State.QUEUED ? Long.valueOf(now) : null,
                        task.view().id(),
                        task.revision(),
                        now);
        return changed == 0
                ? null
                : jdbc.queryForObject(
                        "SELECT " + COLUMNS + " FROM remote_expense_run WHERE id=?",
                        this::read,
                        task.view().id());
    }

    void accept(Task task, RemoteTask remote, State state, long now) {
        jdbc.update(
                "UPDATE remote_expense_run SET"
                    + " status=?,remote_task_id=?,remote_state=?,result_json=?,error_code=NULL,revision=revision+1,lease_until_ms=0,next_poll_at_ms=?,updated_at_ms=?"
                    + " WHERE id=? AND revision=?",
                state.name(),
                remote.id(),
                remote.state(),
                state == State.SUCCEEDED ? json.write(remote.result()) : null,
                now + 1000,
                now,
                task.view().id(),
                task.revision());
    }

    void fail(Task task, String code, boolean recoverable, long now) {
        jdbc.update(
                "UPDATE remote_expense_run SET"
                    + " status=?,error_code=?,revision=revision+1,lease_until_ms=0,updated_at_ms=?"
                    + " WHERE id=? AND revision=?",
                recoverable ? State.WAITING_RETRY.name() : State.FAILED.name(),
                code,
                now,
                task.view().id(),
                task.revision());
    }

    void resume(Task task, long now) {
        require(
                task.view().status() == State.WAITING_RETRY && task.view().recoveryCount() < 3,
                409,
                "A2A_STATE",
                "仅通信中断任务可恢复，最多恢复3次");
        int changed =
                jdbc.update(
                        "UPDATE remote_expense_run SET"
                            + " status=?,error_code=NULL,recovery_count=recovery_count+1,revision=revision+1,lease_until_ms=0,deadline_at_ms=?,next_poll_at_ms=?,updated_at_ms=?"
                            + " WHERE id=? AND revision=?",
                        task.view().cancelRequested()
                                ? State.CANCEL_REQUESTED.name()
                                : State.SUBMITTING.name(),
                        now + 90000,
                        now,
                        now,
                        task.view().id(),
                        task.revision());
        require(changed == 1, 409, "A2A_STATE", "任务已变化，请刷新后重试");
    }

    void cancel(Task task, long now) {
        if (Set.of(State.SUCCEEDED, State.FAILED, State.CANCELLED).contains(task.view().status()))
            return;
        State state =
                task.view().status() == State.QUEUED ? State.CANCELLED : State.CANCEL_REQUESTED;
        require(
                jdbc.update(
                                "UPDATE remote_expense_run SET"
                                    + " status=?,cancel_requested=TRUE,revision=revision+1,lease_until_ms=0,deadline_at_ms=?,next_poll_at_ms=?,updated_at_ms=?"
                                    + " WHERE id=? AND revision=?",
                                state.name(),
                                now + 90000,
                                now,
                                now,
                                task.view().id(),
                                task.revision())
                        == 1,
                409,
                "A2A_STATE",
                "任务已变化，请刷新后重试");
    }

    private Task read(ResultSet row, int index) throws SQLException {
        View view =
                new View(
                        row.getString("id"),
                        row.getString("trip_id"),
                        row.getInt("trip_version"),
                        State.valueOf(row.getString("status")),
                        row.getString("remote_task_id"),
                        row.getString("remote_state"),
                        row.getInt("recovery_count"),
                        row.getBoolean("cancel_requested"),
                        row.getString("error_code"),
                        row.getLong("created_at_ms"),
                        row.getLong("updated_at_ms"),
                        json.read(row.getString("result_json"), Result.class));
        return new Task(
                view,
                new Scope(row.getString("organization_id"), row.getString("owner_id")),
                row.getString("owner_role"),
                row.getString("request_id"),
                json.read(row.getString("snapshot_json"), Snapshot.class),
                row.getInt("revision"),
                row.getLong("deadline_at_ms"));
    }
}

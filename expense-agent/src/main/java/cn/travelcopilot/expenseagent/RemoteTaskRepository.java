package cn.travelcopilot.expenseagent;

import cn.travelcopilot.expenseagent.DelegationVerifier.Principal;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.*;
import java.util.*;

/** 独立H2任务库；该文件库只供一个服务进程打开，创建同步块限制该进程队列容量。 */
@Repository
public class RemoteTaskRepository {
    record Task(
            String id,
            String contextId,
            Principal principal,
            String messageId,
            String inputJson,
            String inputHash,
            String state,
            String resultJson,
            long updatedAtMs) {}

    private static final String COLUMNS =
            "id,context_id,organization_id,owner_id,message_id,input_json,input_hash,state,result_json,updated_at_ms";
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public RemoteTaskRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 同messageId同内容重放原任务，包括已经完成的回执；不同内容拒绝，不是重启终态任务。 */
    synchronized Task create(Principal principal, String messageId, ExpenseAnalysis.Input input) {
        String snapshot = encode(input);
        String digest =
                DelegationVerifier.sha256(
                        snapshot.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Task prior = findMessage(principal, messageId);
        if (prior != null) return replay(prior, digest);
        if (jdbc.queryForObject(
                        "SELECT COUNT(*) FROM remote_expense_task WHERE state IN"
                                + " ('submitted','working')",
                        Integer.class)
                >= 100) throw new RpcFailure(-32010, "Agent queue is full");
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        try {
            jdbc.update(
                    "INSERT INTO"
                        + " remote_expense_task(id,context_id,organization_id,owner_id,message_id,input_json,input_hash,state,created_at_ms,updated_at_ms,lease_until_ms)"
                        + " VALUES(?,?,?,?,?,?,?,'submitted',?,?,0)",
                    id,
                    UUID.randomUUID().toString(),
                    principal.organizationId(),
                    principal.ownerId(),
                    messageId,
                    snapshot,
                    digest,
                    now,
                    now);
        } catch (DuplicateKeyException concurrent) {
            return replay(findMessage(principal, messageId), digest);
        }
        return get(principal, id);
    }

    Task get(Principal principal, String id) {
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_task WHERE organization_id=? AND owner_id=?"
                                + " AND id=?",
                        this::read,
                        principal.organizationId(),
                        principal.ownerId(),
                        id);
        if (tasks.isEmpty()) throw new RpcFailure(-32001, "Task not found");
        return tasks.getFirst();
    }

    Task cancel(Principal principal, String id) {
        get(principal, id);
        int changed =
                jdbc.update(
                        "UPDATE remote_expense_task SET"
                                + " state='canceled',updated_at_ms=?,lease_until_ms=0 WHERE"
                                + " organization_id=? AND owner_id=? AND id=? AND state IN"
                                + " ('submitted','working')",
                        System.currentTimeMillis(),
                        principal.organizationId(),
                        principal.ownerId(),
                        id);
        if (changed == 0) throw new RpcFailure(-32002, "Task cannot be canceled");
        return get(principal, id);
    }

    Task claim(long now) {
        // 分析是无外部副作用的纯计算，崩溃后的working可以重新排队；完成发布仍由CAS保护。
        jdbc.update(
                "UPDATE remote_expense_task SET state='submitted',lease_until_ms=0 WHERE"
                        + " state='working' AND lease_until_ms<=?",
                now);
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_task WHERE state='submitted' ORDER BY"
                                + " created_at_ms,id LIMIT 1",
                        this::read);
        if (tasks.isEmpty()) return null;
        Task task = tasks.getFirst();
        if (jdbc.update(
                        "UPDATE remote_expense_task SET"
                                + " state='working',updated_at_ms=?,lease_until_ms=? WHERE id=? AND"
                                + " state='submitted'",
                        now,
                        now + 30000,
                        task.id())
                == 0) return null;
        return get(task.principal(), task.id());
    }

    void complete(Task task, ExpenseAnalysis.Result result) {
        jdbc.update(
                "UPDATE remote_expense_task SET"
                    + " state='completed',result_json=?,updated_at_ms=?,lease_until_ms=0 WHERE id=?"
                    + " AND state='working' AND updated_at_ms=?",
                encode(result),
                System.currentTimeMillis(),
                task.id(),
                task.updatedAtMs());
    }

    void fail(Task task) {
        jdbc.update(
                "UPDATE remote_expense_task SET state='failed',updated_at_ms=?,lease_until_ms=0"
                        + " WHERE id=? AND state='working' AND updated_at_ms=?",
                System.currentTimeMillis(),
                task.id(),
                task.updatedAtMs());
    }

    private Task findMessage(Principal principal, String messageId) {
        var tasks =
                jdbc.query(
                        "SELECT "
                                + COLUMNS
                                + " FROM remote_expense_task WHERE organization_id=? AND owner_id=?"
                                + " AND message_id=?",
                        this::read,
                        principal.organizationId(),
                        principal.ownerId(),
                        messageId);
        return tasks.isEmpty() ? null : tasks.getFirst();
    }

    private Task replay(Task prior, String digest) {
        if (prior == null || !prior.inputHash().equals(digest))
            throw new RpcFailure(-32602, "Message id already used for different input");
        return prior;
    }

    private Task read(ResultSet row, int index) throws SQLException {
        return new Task(
                row.getString("id"),
                row.getString("context_id"),
                new Principal(row.getString("organization_id"), row.getString("owner_id")),
                row.getString("message_id"),
                row.getString("input_json"),
                row.getString("input_hash"),
                row.getString("state"),
                row.getString("result_json"),
                row.getLong("updated_at_ms"));
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode expense task", failure);
        }
    }
}

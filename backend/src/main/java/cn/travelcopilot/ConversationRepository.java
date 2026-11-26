package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

/** 原始对话仅限本组织本人访问。所有查询先限定组织与所有者，管理员/经理没有旁路读取权。 */
@Repository
public class ConversationRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;
    private final DraftPolicy policy;

    public ConversationRepository(JdbcTemplate jdbc, ObjectMapper mapper, DraftPolicy policy) {
        this.jdbc = jdbc;
        this.json = new JsonCodec(mapper);
        this.policy = policy;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Summary> list(Actor actor, int page) {
        return jdbc.query(
                "SELECT id,version,draft_json,trip_id,updated_at_ms FROM travel_conversation WHERE"
                    + " organization_id=? AND owner_id=? ORDER BY updated_at_ms DESC,id LIMIT 30"
                    + " OFFSET ?",
                (rs, n) -> {
                    Draft draft = json.read(rs.getString("draft_json"), Draft.class);
                    String title =
                            (draft.origin() == null ? "待定" : draft.origin())
                                    + " → "
                                    + (draft.destination() == null ? "待定" : draft.destination());
                    return new Summary(
                            rs.getString("id"),
                            rs.getInt("version"),
                            title,
                            rs.getString("trip_id"),
                            Instant.ofEpochMilli(rs.getLong("updated_at_ms")));
                },
                actor.organizationId(),
                actor.id(),
                page * 30);
    }

    /** lock=true仅供外层写事务；其余读取保持主记录与轮次的一致快照。 */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Conversation get(Actor actor, String id, boolean lock) {
        var rows =
                jdbc.query(
                        "SELECT id,version,draft_json,trip_id,created_at_ms,updated_at_ms FROM"
                            + " travel_conversation WHERE organization_id=? AND owner_id=? AND id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (rs, n) -> read(actor, rs),
                        actor.organizationId(),
                        actor.id(),
                        id);
        require(rows.size() == 1, 404, "NOT_FOUND", "对话不存在或无权访问");
        return rows.getFirst();
    }

    public void insert(Actor actor, String id) {
        long now = Instant.now().toEpochMilli();
        jdbc.update(
                "INSERT INTO"
                    + " travel_conversation(id,organization_id,owner_id,version,draft_json,created_at_ms,updated_at_ms)"
                    + " VALUES(?,?,?,?,?,?,?)",
                id,
                actor.organizationId(),
                actor.id(),
                0,
                json.write(Draft.empty()),
                now,
                now);
    }

    /** 调用方须先锁定并验证会话；草稿与新轮次同事务提交。 */
    public void save(
            Actor actor, Conversation current, Draft draft, String tripId, Turn turn, String hash) {
        int count =
                jdbc.update(
                        "UPDATE travel_conversation SET"
                                + " version=version+1,draft_json=?,trip_id=?,updated_at_ms=? WHERE"
                                + " organization_id=? AND owner_id=? AND id=? AND version=?",
                        json.write(draft),
                        tripId,
                        Instant.now().toEpochMilli(),
                        actor.organizationId(),
                        actor.id(),
                        current.id(),
                        current.version());
        require(count == 1, 409, "STALE_VERSION", "对话已更新，请刷新后重试");
        if (turn != null)
            jdbc.update(
                    "INSERT INTO"
                        + " conversation_turn(organization_id,conversation_id,sequence_no,request_id,input_hash,snapshot_json)"
                        + " VALUES(?,?,?,?,?,?)",
                    actor.organizationId(),
                    current.id(),
                    turn.sequence(),
                    turn.requestId(),
                    hash,
                    json.write(turn));
    }

    /** 先读取已授权会话后才调用；相同键不同内容拒绝，不把旧回答当作新请求的结果。 */
    public boolean replayed(Actor actor, String id, String requestId, String hash) {
        var hashes =
                jdbc.queryForList(
                        "SELECT t.input_hash FROM conversation_turn t JOIN travel_conversation c ON"
                                + " c.organization_id=t.organization_id AND c.id=t.conversation_id"
                                + " WHERE c.organization_id=? AND c.owner_id=? AND c.id=? AND"
                                + " t.request_id=?",
                        String.class,
                        actor.organizationId(),
                        actor.id(),
                        id,
                        requestId);
        if (hashes.isEmpty()) return false;
        require(
                hashes.getFirst().equals(hash),
                409,
                "IDEMPOTENCY_CONFLICT",
                "同一发送编号不能用于不同内容，请重新发送");
        return true;
    }

    private Conversation read(Actor actor, ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        Draft draft = json.read(rs.getString("draft_json"), Draft.class);
        var issues = policy.issues(draft);
        List<Turn> turns =
                jdbc.query(
                        "SELECT snapshot_json FROM conversation_turn WHERE organization_id=? AND"
                                + " conversation_id=? ORDER BY sequence_no LIMIT 40",
                        (row, n) -> json.read(row.getString("snapshot_json"), Turn.class),
                        actor.organizationId(),
                        id);
        return new Conversation(
                id,
                rs.getInt("version"),
                draft,
                rs.getString("trip_id"),
                Instant.ofEpochMilli(rs.getLong("created_at_ms")),
                Instant.ofEpochMilli(rs.getLong("updated_at_ms")),
                turns,
                issues,
                issues.isEmpty());
    }
}

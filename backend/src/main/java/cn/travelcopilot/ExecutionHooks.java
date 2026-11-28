package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.Usage;
import cn.travelcopilot.Models.Actor;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/** 持久化调用前后元数据；RUNNING在进程中断后保留，不能伪称业务已完成。 */
@Service
public class ExecutionHooks {
    public record Record(
            String id,
            String resourceId,
            String operation,
            String status,
            long startedAtMs,
            Long elapsedMs,
            int inputChars,
            int contextChars,
            int omittedTurns,
            Long promptTokens,
            Long completionTokens) {}

    private final JdbcTemplate jdbc;

    public ExecutionHooks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 调用前写记录。身份来自已鉴权服务；不接受用户提供operation或原文。 */
    public String begin(
            Actor actor, String resourceId, String operation, ConversationContext.Window context) {
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO"
                    + " execution_hook(id,organization_id,owner_id,resource_id,operation,status,started_at_ms,input_chars,context_chars,omitted_turns)"
                    + " VALUES(?,?,?,?,?,'RUNNING',?,?,?,?)",
                id,
                actor.organizationId(),
                actor.id(),
                resourceId,
                operation,
                System.currentTimeMillis(),
                context == null ? 0 : context.originalChars(),
                context == null ? 0 : context.retainedChars(),
                context == null ? 0 : context.omittedTurns());
        return id;
    }

    /** 成功/失败均结束记录，耗时单位毫秒；供应商未返回token时保持null。 */
    public void finish(String id, boolean success, long startedNanos, Usage usage) {
        jdbc.update(
                "UPDATE execution_hook SET"
                    + " status=?,elapsed_ms=?,prompt_tokens=?,completion_tokens=? WHERE id=? AND"
                    + " status='RUNNING'",
                success ? "SUCCEEDED" : "FAILED",
                Math.max(0, (System.nanoTime() - startedNanos) / 1000000),
                usage == null ? null : usage.promptTokens(),
                usage == null ? null : usage.completionTokens(),
                id);
    }

    /** 最近50次本人调用，按组织/用户过滤；不将调用成功等同审批成功。 */
    public List<Record> list(Actor actor) {
        return jdbc.query(
                "SELECT"
                    + " id,resource_id,operation,status,started_at_ms,elapsed_ms,input_chars,context_chars,omitted_turns,prompt_tokens,completion_tokens"
                    + " FROM execution_hook WHERE organization_id=? AND owner_id=? ORDER BY"
                    + " started_at_ms DESC,id DESC LIMIT 50",
                (rs, n) ->
                        new Record(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getLong(5),
                                rs.getObject(6, Long.class),
                                rs.getInt(7),
                                rs.getInt(8),
                                rs.getInt(9),
                                rs.getObject(10, Long.class),
                                rs.getObject(11, Long.class)),
                actor.organizationId(),
                actor.id());
    }
}

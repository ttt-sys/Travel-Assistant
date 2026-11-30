package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

import java.util.*;

/** 本组织全部持久化任务的快照聚合；按主键分批读取，未记录时间不补零，不把最近50条当全量。 */
@Service
public class RuntimeMetrics {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;

    public RuntimeMetrics(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        json = new JsonCodec(mapper);
    }

    /** 一个只读RR快照覆盖各表；返回统计值，不返回快照正文、用户身份或工具参数。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview overview(Actor actor) {
        TripService.role(actor, Role.ADMIN);
        List<TaskMetric> tasks = new ArrayList<>();
        tasks.add(scan(actor, "agent_run", "PLANNING", true));
        tasks.add(scan(actor, "coordination_run", "COORDINATION", true));
        tasks.add(scan(actor, "analysis_task", "ANALYSIS", false));
        tasks.add(scan(actor, "remote_expense_run", "REMOTE_EXPENSE", false));
        var calls =
                jdbc.query(
                        "SELECT"
                            + " operation,status,COUNT(*),AVG(elapsed_ms),SUM(prompt_tokens),SUM(completion_tokens),SUM(CASE"
                            + " WHEN prompt_tokens IS NULL OR completion_tokens IS NULL THEN 1 ELSE"
                            + " 0 END),SUM(COALESCE(charged_cents,reserved_cents)) FROM"
                            + " model_charge WHERE organization_id=? GROUP BY operation,status"
                            + " ORDER BY operation,status",
                        (rs, n) ->
                                new CallMetric(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getLong(3),
                                        rs.getObject(4, Double.class),
                                        rs.getObject(5, Long.class),
                                        rs.getObject(6, Long.class),
                                        rs.getLong(7),
                                        rs.getLong(8)),
                        actor.organizationId());
        var tools =
                jdbc.query(
                        "SELECT capability_id,status,COUNT(*),AVG(elapsed_ms) FROM capability_call"
                                + " WHERE organization_id=? GROUP BY capability_id,status ORDER BY"
                                + " capability_id,status",
                        (rs, n) ->
                                new ToolMetric(
                                        rs.getString(1),
                                        rs.getString(2),
                                        rs.getLong(3),
                                        rs.getObject(4, Double.class)),
                        actor.organizationId());
        var errors =
                jdbc.query(
                        "SELECT error_code,COUNT(*) FROM model_charge WHERE organization_id=? AND"
                                + " error_code IS NOT NULL GROUP BY error_code ORDER BY error_code",
                        (rs, n) -> new ErrorCount(rs.getString(1), rs.getLong(2)),
                        actor.organizationId());
        return new Overview(System.currentTimeMillis(), tasks, calls, tools, errors);
    }

    private TaskMetric scan(Actor actor, String table, String kind, boolean snapshot) {
        var total = new Accumulator(kind);
        String cursor = "";
        while (true) {
            // table和列名仅来自上面四个固定调用，客户端不能拼接SQL结构。
            String columns =
                    snapshot
                            ? "snapshot_json"
                            : "created_at_ms,updated_at_ms,first_started_at_ms,error_code";
            var batch =
                    jdbc.query(
                            "SELECT id,status,"
                                    + columns
                                    + " FROM "
                                    + table
                                    + " WHERE organization_id=? AND id>? ORDER BY id LIMIT 200",
                            (rs, n) ->
                                    new Row(
                                            rs.getString(1),
                                            rs.getString(2),
                                            snapshot ? rs.getString(3) : null,
                                            snapshot ? 0 : rs.getLong(3),
                                            snapshot ? 0 : rs.getLong(4),
                                            snapshot ? null : rs.getObject(5, Long.class),
                                            snapshot ? null : rs.getString(6)),
                            actor.organizationId(),
                            cursor);
            for (Row row : batch) {
                if (kind.equals("PLANNING")) planning(total, row);
                else if (kind.equals("COORDINATION")) coordination(total, row);
                else
                    total.record(
                            row.status(), row.created(), row.updated(), row.started(), row.error());
            }
            if (batch.size() < 200) break;
            cursor = batch.getLast().id();
        }
        return total.view();
    }

    private void planning(Accumulator total, Row row) {
        var run = json.read(row.snapshot(), AgentRunModels.Checkpoint.class);
        Long started =
                run.steps.stream()
                        .map(AgentRunModels.RunStep::startedAt)
                        .filter(Objects::nonNull)
                        .map(java.time.Instant::toEpochMilli)
                        .min(Long::compareTo)
                        .orElse(null);
        total.record(
                row.status(),
                run.createdAt.toEpochMilli(),
                run.updatedAt.toEpochMilli(),
                started,
                run.errorCode);
        for (var step : run.steps)
            total.steps.add(
                    step.startedAt() == null ? null : step.startedAt().toEpochMilli(),
                    step.finishedAt() == null ? null : step.finishedAt().toEpochMilli());
    }

    private void coordination(Accumulator total, Row row) {
        var run = json.read(row.snapshot(), CoordinationModels.Run.class);
        Long started =
                run.nodes.stream()
                        .map(node -> node.startedAtMs)
                        .filter(Objects::nonNull)
                        .min(Long::compareTo)
                        .orElse(null);
        total.record(row.status(), run.createdAtMs, run.updatedAtMs, started, run.errorCode);
        for (var node : run.nodes) total.steps.add(node.startedAtMs, node.finishedAtMs);
    }

    private record Row(
            String id,
            String status,
            String snapshot,
            long created,
            long updated,
            Long started,
            String error) {}

    private static final class Accumulator {
        final String kind;
        final Map<String, Long> states = new TreeMap<>(), errors = new TreeMap<>();
        final Durations queue = new Durations(),
                lifecycle = new Durations(),
                steps = new Durations();

        Accumulator(String kind) {
            this.kind = kind;
        }

        void record(String state, long created, long updated, Long started, String error) {
            states.merge(state, 1L, Long::sum);
            queue.add(created, started);
            if (Set.of("SUCCEEDED", "FAILED", "CANCELLED").contains(state))
                lifecycle.add(created, updated);
            if (error != null)
                errors.merge(error.matches("[A-Z0-9_]{1,60}") ? error : "UNKNOWN", 1L, Long::sum);
        }

        TaskMetric view() {
            long success = states.getOrDefault("SUCCEEDED", 0L),
                    failure = states.getOrDefault("FAILED", 0L);
            return new TaskMetric(
                    kind,
                    states.values().stream().mapToLong(Long::longValue).sum(),
                    states,
                    success + failure == 0 ? null : 100.0 * success / (success + failure),
                    queue.view(),
                    lifecycle.view(),
                    steps.view(),
                    errors);
        }
    }

    private static final class Durations {
        long known, unknown, sum, max;

        void add(Long start, Long end) {
            if (start == null || end == null || end < start) {
                unknown++;
                return;
            }
            long duration = end - start;
            known++;
            sum += duration;
            max = Math.max(max, duration);
        }

        DurationMetric view() {
            return new DurationMetric(
                    known,
                    unknown,
                    known == 0 ? null : (double) sum / known,
                    known == 0 ? null : Long.valueOf(max));
        }
    }

    public record DurationMetric(long samples, long unknown, Double averageMs, Long maximumMs) {}

    public record TaskMetric(
            String kind,
            long total,
            Map<String, Long> states,
            Double successRate,
            DurationMetric queueWait,
            DurationMetric lifecycle,
            DurationMetric steps,
            Map<String, Long> errors) {}

    public record CallMetric(
            String operation,
            String status,
            long count,
            Double averageMs,
            Long promptTokens,
            Long completionTokens,
            long unknownUsageCalls,
            long accountedCents) {}

    public record ToolMetric(String capability, String status, long count, Double averageMs) {}

    public record ErrorCount(String code, long count) {}

    public record Overview(
            long observedAtMs,
            List<TaskMetric> tasks,
            List<CallMetric> calls,
            List<ToolMetric> tools,
            List<ErrorCount> modelErrors) {}
}

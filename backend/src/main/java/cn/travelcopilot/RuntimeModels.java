package cn.travelcopilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.util.List;

/** 运行限额与版本契约；金额均为人民币分，Token价格以百万Token为单位。 */
public final class RuntimeModels {
    private RuntimeModels() {}

    /** 限制未结束任务（包括人工等待），不等同于执行线程数。 */
    public record Limits(@Min(1) @Max(100) int perUser, @Min(1) @Max(1000) int perOrganization) {}

    /** 零预算或空模型名称会拒绝LIVE调用；DEMO不产生供应商费用。 */
    public record Config(
            @NotNull @Valid Limits planning,
            @NotNull @Valid Limits coordination,
            @NotNull @Valid Limits analysis,
            @NotNull @Valid Limits remoteExpense,
            @Min(0) @Max(1000000) long dailyBudgetCents,
            @NotNull @Size(max = 100) String pricedModel,
            @Min(0) @Max(1000000) long inputCentsPerMillion,
            @Min(0) @Max(1000000) long outputCentsPerMillion,
            @Min(128) @Max(4096) int maxOutputTokens) {
        public static Config defaults() {
            return new Config(
                    new Limits(50, 200),
                    new Limits(50, 200),
                    new Limits(5, 50),
                    new Limits(3, 50),
                    0,
                    "",
                    0,
                    0,
                    1024);
        }

        Limits limits(String kind) {
            return switch (kind) {
                case "PLANNING" -> planning;
                case "COORDINATION" -> coordination;
                case "ANALYSIS" -> analysis;
                case "REMOTE_EXPENSE" -> remoteExpense;
                default -> throw new IllegalArgumentException("Unknown task kind");
            };
        }
    }

    public record Revision(
            int revision, Config config, String authorId, String reason, long createdAtMs) {}

    public record Update(
            @Min(0) int expectedRevision,
            @NotNull @Valid Config config,
            @NotBlank @Size(max = 200) String reason) {}

    public record Rollback(
            @Min(0) int expectedRevision,
            @Min(0) int targetRevision,
            @NotBlank @Size(max = 200) String reason) {}

    public record Admission(
            String id,
            String kind,
            String runId,
            String resourceId,
            String traceId,
            int configRevision,
            long admittedAtMs) {}

    public record Charge(
            String id,
            String operation,
            String resourceId,
            String traceId,
            int configRevision,
            String status,
            long reservedCents,
            Long chargedCents,
            Long promptTokens,
            Long completionTokens,
            String errorCode,
            long createdAtMs,
            Long elapsedMs) {}

    public record Budget(String day, long limitCents, long accountedCents, long unknownCalls) {}

    public record Overview(
            Revision current,
            List<Revision> history,
            List<Admission> admissions,
            List<Charge> calls,
            Budget budget) {}
}

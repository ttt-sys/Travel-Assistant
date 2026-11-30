package cn.travelcopilot;

import jakarta.validation.constraints.*;

import java.util.List;

/** 报表协议：金额单位为人民币分，仅允许两个固定模板，不接收脚本、路径或下载地址。 */
public final class AnalysisModels {
    private AnalysisModels() {}

    public enum Kind {
        BUDGET_COMPARISON,
        EXPENSE_SUMMARY
    }

    public enum State {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELLED,
        EXPIRED
    }

    public record StartInput(
            @NotBlank @Pattern(regexp = "[a-f0-9-]{36}") String requestId,
            @NotNull @Min(0) Integer version,
            @NotNull Kind kind) {}

    public record Entry(String label, long amountCents) {}

    public record Snapshot(Kind kind, long budgetCents, List<Entry> entries) {}

    public record Row(String label, long amountCents, long remainingCents) {}

    public record Report(String executionId, List<Row> rows) {}

    public record View(
            String id,
            String tripId,
            int tripVersion,
            Kind kind,
            State status,
            int attempt,
            String errorCode,
            long createdAtMs,
            long updatedAtMs,
            long expiresAtMs) {}

    /** 内部快照不经任务列表返回；执行标识是取消、重试与迟到结果之间的隔离边界。 */
    record Task(
            View view,
            String organizationId,
            String ownerId,
            String requestId,
            String executionId,
            Snapshot snapshot,
            String reportJson) {}
}

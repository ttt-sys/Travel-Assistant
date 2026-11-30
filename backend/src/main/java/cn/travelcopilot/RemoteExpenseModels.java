package cn.travelcopilot;

import jakarta.validation.constraints.*;

import java.util.List;

/** A2A报销委派契约。金额为人民币分，receiptRef为单次快照范围内摘要，无原始票据或附件路径。 */
public final class RemoteExpenseModels {
    private RemoteExpenseModels() {}

    public record StartInput(
            @NotBlank @Pattern(regexp = "[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    String requestId,
            @NotNull @Min(0) Integer version) {}

    public record Scope(String organizationId, String ownerId) {}

    public record Line(String category, long amountCents, String receiptRef) {}

    public record Snapshot(
            String tripId,
            int tripVersion,
            boolean booked,
            long budgetCents,
            List<Line> lines,
            List<String> receiptRefs) {}

    public record Finding(String code, int lineIndex) {}

    public record Result(
            String tripId,
            int tripVersion,
            long totalCents,
            int receiptCount,
            List<Finding> findings) {}

    public record RemoteTask(String id, String contextId, String state, Result result) {}

    public enum State {
        QUEUED,
        SUBMITTING,
        REMOTE_RUNNING,
        WAITING_RETRY,
        CANCEL_REQUESTED,
        CANCELLED,
        SUCCEEDED,
        FAILED
    }

    public record View(
            String id,
            String tripId,
            int tripVersion,
            State status,
            String remoteTaskId,
            String remoteState,
            int recoveryCount,
            boolean cancelRequested,
            String errorCode,
            long createdAtMs,
            long updatedAtMs,
            Result result) {}

    /** revision保护取消和恢复意图；调用先领租约再进行网络I/O。 */
    record Task(
            View view,
            Scope scope,
            String ownerRole,
            String requestId,
            Snapshot snapshot,
            int revision,
            long deadlineAtMs) {}
}

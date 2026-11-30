package cn.travelcopilot;

import java.util.List;

/** 工作台只读投影；分页从0开始，时间为UTC毫秒，任务索引不返回工具参数及业务正文。 */
public final class WorkspaceModels {
    private WorkspaceModels() {}

    public record Page<T>(List<T> items, long total, int page, int pageSize) {}

    public enum TaskKind {
        PLANNING,
        COORDINATION,
        ANALYSIS,
        REMOTE_EXPENSE
    }

    public record TaskRow(
            String id, TaskKind kind, String tripId, String status, long updatedAtMs) {}

    /** 数量为当前身份可见的全部任务；成功率分母仅含成功及失败，取消和等待不计入。 */
    public record Counts(
            long total,
            long active,
            long waiting,
            long succeeded,
            long failed,
            long cancelled,
            long expired) {}

    public record Tasks(Page<TaskRow> records, Counts counts) {}
}

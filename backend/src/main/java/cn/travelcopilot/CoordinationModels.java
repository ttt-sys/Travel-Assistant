package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.DeparturePeriod;
import cn.travelcopilot.ConversationModels.PricePreference;
import cn.travelcopilot.Models.*;

import jakarta.validation.constraints.*;

import java.util.*;

/** 第六阶段结构化协作契约；只暴露业务步骤，不存储模型隐藏推理或认证令牌。 */
public final class CoordinationModels {
    private CoordinationModels() {}

    public enum Intent {
        STATUS,
        PLAN,
        REPLAN,
        APPROVAL,
        EXPENSE,
        CLARIFY
    }

    public enum State {
        QUEUED,
        RUNNING,
        WAITING_CONFIRMATION,
        WAITING_USER,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    public enum AgentKind {
        SUPERVISOR,
        PLANNER,
        APPROVAL_ASSISTANT,
        EXPENSE_ASSISTANT
    }

    /** version 为申请版本；parentRunId 可空。排除报价仅接受当前申请已有的报价 ID。 */
    public record StartInput(
            @NotNull @Min(0) Integer version,
            @NotBlank @Pattern(regexp = "[a-zA-Z0-9-]{1,36}") String requestId,
            @NotBlank @Size(max = 500) String message,
            @Size(max = 36) String parentRunId,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference,
            @Size(max = 3) List<@NotBlank @Size(max = 80) String> excludedOfferIds) {}

    public record RevisionInput(@NotNull @Min(0) Integer revision) {}

    /** 仅替换尚未保存的候选，不能修改已批准方案或触发外部撤单。 */
    public record ReplanInput(
            @NotNull @Min(0) Integer revision,
            @NotEmpty @Size(max = 3) List<@NotBlank @Size(max = 80) String> excludedOfferIds,
            @NotBlank @Size(max = 300) String reason) {}

    public record PlanChange(
            int version,
            String reason,
            List<String> excludedOfferIds,
            String retainedPlannerRunId,
            long atMs) {}

    /** DEMO 分类器是本地确定性适配器；L2 不冒充真实轻量模型调用。 */
    public record Route(String tier, Intent intent, String reason, String classifier) {}

    /** 时间与预算来自数据库，摘要不作为授权或金额事实来源。 */
    public record ContextSummary(
            String tripId,
            int version,
            Status status,
            String route,
            String dates,
            long budgetCents) {}

    public record Finding(String code, String message) {}

    public record Advice(
            String summary,
            List<Finding> findings,
            List<KnowledgeModels.Citation> sources,
            List<String> receiptNumbers,
            Long totalCents) {}

    /** 节点有独立身份、依赖和受限能力；modelCalls/costCents 在 DEMO 恒为 0。 */
    public static class Node {
        public String id = UUID.randomUUID().toString();
        public String parentId;
        public AgentKind agent;
        public String title;
        public List<String> dependsOn = List.of();
        public List<String> tools = List.of();
        public State status = State.QUEUED;
        public int attempts;
        public int maxAttempts = 1;
        public long timeoutMillis = 90_000;
        public int maxToolSteps;
        public int modelCalls;
        public long costCents;
        public Long startedAtMs;
        public Long finishedAtMs;
        public String plannerRunId;

        /** 独立报销委派的本地回执ID；旧版节点或本地演示模式为空。 */
        public String remoteRunId;

        public String errorCode;
        public Advice output;
    }

    public record View(
            String id,
            String sourceTripId,
            String workTripId,
            String parentRunId,
            int generation,
            int revision,
            State status,
            String mode,
            Route route,
            ContextSummary context,
            TripInput proposedRequest,
            List<String> changes,
            List<String> excludedOfferIds,
            List<Node> nodes,
            List<Plan> plans,
            List<PlanChange> planChanges,
            String message,
            String errorCode,
            long createdAtMs,
            long updatedAtMs) {}

    /** 内部快照；身份字段不允许来自 HTTP 输入，工作申请只在人工确认后建立。 */
    static final class Run {
        public String id;
        public String organizationId;
        public String ownerId;
        public Role ownerRole;
        public String sourceTripId;
        public String workTripId;
        public int workTripVersion;
        public String parentRunId;
        public int generation;
        public int revision;
        public StartInput input;
        public State status;
        public Route route;
        public ContextSummary context;
        public TripInput proposedRequest;
        public List<String> changes = new ArrayList<>();
        public List<String> excludedOfferIds = List.of();
        public List<Node> nodes = new ArrayList<>();
        public List<Plan> plans = List.of();
        public List<PlanChange> planChanges = new ArrayList<>();
        public String message;
        public String errorCode;
        public long createdAtMs;
        public long updatedAtMs;

        View view() {
            return new View(
                    id,
                    sourceTripId,
                    workTripId,
                    parentRunId,
                    generation,
                    revision,
                    status,
                    "DEMO",
                    route,
                    context,
                    proposedRequest,
                    List.copyOf(changes),
                    excludedOfferIds,
                    List.copyOf(nodes),
                    plans,
                    List.copyOf(planChanges),
                    message,
                    errorCode,
                    createdAtMs,
                    updatedAtMs);
        }
    }
}

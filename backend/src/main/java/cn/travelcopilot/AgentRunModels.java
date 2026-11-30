package cn.travelcopilot;

import cn.travelcopilot.Models.Plan;
import cn.travelcopilot.Models.TripInput;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 持久化规划任务契约。公开视图只包含步骤摘要，不暴露工具参数、身份快照或租约。 */
public final class AgentRunModels {
    private AgentRunModels() {}

    public enum RunStatus {
        QUEUED,
        RUNNING,
        WAITING_USER,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    /** requestId 在组织、员工范围唯一；重试相同内容返回同一任务。 */
    public record StartInput(
            @NotNull @Min(0) Integer version,
            @NotNull @Pattern(regexp = "[a-zA-Z0-9-]{1,36}") String requestId,
            @Pattern(regexp = "rail|flight") String transportSkill) {
        public StartInput {
            if (transportSkill == null) transportSkill = "rail";
        }

        public StartInput(Integer version, String requestId) {
            this(version, requestId, "rail");
        }
    }

    /** 业务执行步骤，不含模型隐藏推理。时间采用 ISO-8601 UTC。 */
    public record RunStep(
            int sequence,
            String toolName,
            String status,
            String summary,
            Instant startedAt,
            Instant finishedAt) {}

    /** sequence 为单任务连续递增游标；消息仅使用服务端白名单摘要。 */
    public record RunEvent(
            int sequence, String type, String message, RunStatus status, Instant at) {}

    /** deadlineAt 是当前尝试的执行截止时间；等待用户时不自动确认或超时写入。 */
    public record RunView(
            String id,
            String tripId,
            int tripVersion,
            RunStatus status,
            String mode,
            int attempt,
            int completedSteps,
            int decisionCount,
            int maxSteps,
            int maxDecisions,
            Instant deadlineAt,
            int lastEventSequence,
            Instant createdAt,
            Instant updatedAt,
            String errorCode,
            String errorMessage,
            List<RunStep> steps,
            List<Plan> plans) {}

    /** 内部检查点；与成功步骤和事件同事务更新，禁止直接作为 HTTP 响应。 */
    static final class Checkpoint {
        public String id;
        public String organizationId;
        public String ownerId;
        public String tripId;
        public int tripVersion;
        public String requestId;

        /** 旧检查点缺省高铁；一个申请版本只允许一种交通Skill，换方案需编辑申请版本。 */
        public String transportSkill = "rail";

        public List<SkillCatalog.LoadedSkill> skills = List.of();
        public RunStatus status;
        public TripInput request;
        public int attempt = 1;
        public int decisionCount;
        public int lastEventSequence;
        public int maxSteps;
        public int maxDecisions;
        public Instant createdAt;
        public Instant updatedAt;
        public Instant deadlineAt;
        public String errorCode;
        public String errorMessage;
        public Map<String, JsonNode> results = new LinkedHashMap<>();
        public List<RunStep> steps = new ArrayList<>();
        public List<Plan> plans = List.of();

        RunView view() {
            return new RunView(
                    id,
                    tripId,
                    tripVersion,
                    status,
                    "DEMO",
                    attempt,
                    results.size(),
                    decisionCount,
                    maxSteps,
                    maxDecisions,
                    deadlineAt,
                    lastEventSequence,
                    createdAt,
                    updatedAt,
                    errorCode,
                    errorMessage,
                    List.copyOf(steps),
                    List.copyOf(plans));
        }
    }

    record Lease(Checkpoint checkpoint, String token, long untilMillis) {}
}

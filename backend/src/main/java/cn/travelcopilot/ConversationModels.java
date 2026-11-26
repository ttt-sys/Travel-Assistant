package cn.travelcopilot;

import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/** 对话草稿允许缺项；只有通过完整业务校验并由本人确认后才能转换为正式申请。 */
public final class ConversationModels {
    private ConversationModels() {}

    public enum DeparturePeriod {
        ANY,
        MORNING,
        AFTERNOON
    }

    public enum PricePreference {
        BALANCED,
        LOWEST
    }

    /** 金额为人民币分；null 表示尚未提供，不能猜测补齐。日期采用上海业务时区的本地日期。 */
    public record Draft(
            @Size(max = 20) String origin,
            @Size(max = 20) String destination,
            LocalDate startDate,
            LocalDate endDate,
            @Size(max = 300) String purpose,
            Long budgetCents,
            @Size(max = 600) String preferences,
            @Size(max = 200) String meetingLocation,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference) {
        public static Draft empty() {
            return new Draft(
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    DeparturePeriod.ANY,
                    PricePreference.BALANCED);
        }
    }

    public record MessageInput(
            @NotNull @Min(0) Integer version,
            @NotBlank @Pattern(regexp = "[a-zA-Z0-9-]{1,36}") String requestId,
            @NotBlank @Size(max = 2000) String content) {}

    public record DraftInput(@NotNull @Min(0) Integer version, @NotNull @Valid Draft draft) {}

    public record Issue(String field, String message) {}

    public record Change(String field, String label, String before, String after) {}

    /** usage 只记录供应商实际返回的 token；缺失时为 null，不能当作免费或零消耗。 */
    public record Usage(Long promptTokens, Long completionTokens) {}

    public record Extraction(
            ObjectNode patch, String mode, String model, Usage usage, String notice) {}

    public record Turn(
            int sequence,
            String requestId,
            String userContent,
            String reply,
            String mode,
            String model,
            Usage usage,
            List<Change> changes,
            Instant at) {}

    public record Conversation(
            String id,
            int version,
            Draft draft,
            String tripId,
            Instant createdAt,
            Instant updatedAt,
            List<Turn> turns,
            List<Issue> issues,
            boolean ready) {}

    public record Summary(String id, int version, String title, String tripId, Instant updatedAt) {}
}

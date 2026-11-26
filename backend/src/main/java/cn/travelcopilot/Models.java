package cn.travelcopilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 请求契约与差旅快照。所有金额均为人民币分，日期采用 ISO 本地日期。 */
public final class Models {
    private Models() {}

    public enum Role {
        EMPLOYEE,
        MANAGER,
        FINANCE,
        ADMIN
    }

    public enum Status {
        DRAFT,
        SUBMITTED,
        REJECTED,
        APPROVED,
        BOOKING_UNKNOWN,
        BOOKING_FAILED,
        BOOKED,
        EXPENSE_SUBMITTED,
        EXPENSE_REJECTED,
        COMPLETED
    }

    /** 身份与资源范围来自服务端会话；组织和部门不能由业务请求覆盖。 */
    public record Actor(
            String id,
            String username,
            String name,
            Role role,
            String organizationId,
            String organizationCode,
            String organizationName,
            String departmentId,
            String departmentName) {}

    public record Login(
            @NotBlank @Size(max = 40) String username,
            @NotBlank @Size(max = 100) String password,
            @Pattern(regexp = "[a-z0-9-]{1,30}") String organizationCode) {}

    public record TripInput(
            @NotBlank @Size(max = 20) String origin,
            @NotBlank @Size(max = 20) String destination,
            @NotNull LocalDate startDate,
            @NotNull LocalDate endDate,
            @NotBlank @Size(min = 4, max = 300) String purpose,
            @Min(100) @Max(10000000) long budgetCents,
            @Size(max = 600) String preferences,
            @Size(max = 200) String meetingLocation,
            ConversationModels.DeparturePeriod departurePeriod,
            ConversationModels.PricePreference pricePreference) {
        /** 兼容第一阶段及离线迁移的七字段申请；新增约束缺省时保持原规划规则。 */
        public TripInput(
                String origin,
                String destination,
                LocalDate startDate,
                LocalDate endDate,
                String purpose,
                long budgetCents,
                String preferences) {
            this(
                    origin,
                    destination,
                    startDate,
                    endDate,
                    purpose,
                    budgetCents,
                    preferences,
                    null,
                    null,
                    null);
        }
    }

    public record VersionInput(@NotNull @Min(0) Integer version) {}

    public record Selection(@NotNull @Min(0) Integer version, @NotBlank String planId) {}

    public record Decision(
            @NotNull @Min(0) Integer version,
            @NotNull Boolean approved,
            @NotBlank @Size(max = 300) String note) {}

    public enum BookingMode {
        NORMAL,
        TIMEOUT_AFTER_SUCCESS,
        SOLD_OUT
    }

    public record BookingInput(@NotNull @Min(0) Integer version, @NotNull BookingMode mode) {}

    public record ExpenseLine(
            @NotBlank @Pattern(regexp = "TRANSPORT|HOTEL|MEAL|OTHER") String category,
            @NotNull LocalDate date,
            @NotBlank @Size(max = 80) String receiptNo,
            @Min(1) @Max(10000000) long amountCents,
            @NotBlank @Size(max = 200) String description) {}

    public record ExpenseInput(
            @NotNull @Min(0) Integer version,
            @NotEmpty @Size(max = 30) List<@NotNull @Valid ExpenseLine> items) {}

    public record Offer(
            String id,
            String kind,
            String name,
            String detail,
            long unitCents,
            int quantity,
            long totalCents) {}

    public record Plan(
            String id,
            String title,
            String reason,
            List<Offer> offers,
            long totalCents,
            boolean compliant,
            List<String> violations) {}

    /** 历史迁移事件的 actorId 可空；新增事件必须来自已认证身份。 */
    public record Event(
            String id, Instant at, String actor, String action, String detail, String actorId) {}

    public record PlanRevision(int revision, Instant createdAt, Plan plan) {}

    public record Booking(String orderNo, long amountCents, String status, BookingMode mode) {}

    public record Expense(List<ExpenseLine> items, long totalCents) {}

    public record Planning(
            String mode, String status, Instant at, String error, List<String> steps) {}

    /** 持久化聚合快照，仅由业务服务变更。version 每次写入递增，防止旧页面覆盖新决策。 */
    public static class Trip {
        public String id;
        public String ownerId;
        public String ownerName;
        public String organizationId;
        public String departmentId;

        /** 当前方案批次对应申请版本；重新规划新增批次，旧方案保留。 */
        public int planRevision;

        public Status status = Status.DRAFT;
        public int version;
        public Instant createdAt;
        public Instant updatedAt;
        public TripInput request;
        public List<Plan> plans = new ArrayList<>();
        public String selectedPlanId;

        /** 提交审批时保存完整价格快照，预订只使用这份快照。 */
        public Plan approvedPlan;

        public Planning planning;
        public Booking booking;
        public Expense expense;
        public List<Event> events = new ArrayList<>();
    }
}

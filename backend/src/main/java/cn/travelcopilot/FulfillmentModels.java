package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import jakarta.validation.constraints.*;

import java.util.ArrayList;
import java.util.List;

/** 审批后的分项预订任务。金额单位分，时间戳单位毫秒；仅用于独立模拟供应商。 */
public final class FulfillmentModels {
    private FulfillmentModels() {}

    public enum Mode {
        NORMAL,
        RESPONSE_LOST,
        HOTEL_SOLD_OUT,
        CANCEL_FAILURE,
        PRICE_CHANGED,
        QUOTE_EXPIRED
    }

    public enum State {
        WAITING_APPROVAL,
        QUOTING,
        BOOKING,
        COMPENSATING,
        MANUAL_REQUIRED,
        SUCCEEDED,
        COMPENSATED,
        PRICE_CHANGED,
        EXPIRED,
        CANCELLED
    }

    public record StartInput(@NotNull @Min(0) Integer version, @NotNull Mode mode) {}

    public record Quote(
            String quoteId,
            String offerId,
            String kind,
            long amountCents,
            long expiresAtMs,
            int available) {}

    public record Order(String key, String status, String orderNo, long amountCents) {}

    /** 每项固定幂等键；UNKNOWN 必须查单。发送前的状态就是事务性待发送记录。 */
    public static class Item {
        public String key;
        public Quote quote;
        public String status = "PENDING";
        public String orderNo;
    }

    public record Event(int sequence, long atMs, String message) {}

    /** 内部持久化快照。对外通过授权后的详情接口读取，不接受客户端上传此结构。 */
    public static class Task {
        public String id;
        public String organizationId;
        public String ownerId;
        public String tripId;
        public int planRevision;
        public Plan plan;
        public TripInput request;
        public Mode mode;
        public State status = State.WAITING_APPROVAL;
        public long nextAttemptMs;
        public int failures;
        public int actions;
        public boolean operatorRetry;
        public String message;
        public List<Item> items = new ArrayList<>();
        public List<Event> events = new ArrayList<>();
    }

    record Work(Task task, String token, String operation, int index) {}
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;
import static cn.travelcopilot.TripService.*;

import cn.travelcopilot.Models.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

/** 本地模拟预订。业务键为 trip_id，供应商成功但响应丢失时保留 UNKNOWN，查询恢复而非重复创建。 */
@Service
public class BookingService {
    private final TripRepository repository;
    private final TransactionTemplate transaction;
    private final JdbcTemplate jdbc;

    public BookingService(
            TripRepository repository, TransactionTemplate transaction, JdbcTemplate jdbc) {
        this.repository = repository;
        this.transaction = transaction;
        this.jdbc = jdbc;
    }

    /** 重复请求同一申请返回已有订单；SOLD_OUT 为明确失败，UNKNOWN 必须经查询确认。 */
    public Trip book(Actor actor, String id, BookingInput input) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip trip = repository.get(id, actor, true);
                    require(
                            jdbc.queryForObject(
                                            "SELECT COUNT(*) FROM travel_fulfillment WHERE"
                                                    + " organization_id=? AND trip_id=? AND"
                                                    + " plan_revision=?",
                                            Integer.class,
                                            trip.organizationId,
                                            id,
                                            trip.planRevision)
                                    == 0,
                            409,
                            "FULFILLMENT_ACTIVE",
                            "此申请已使用分项预订，请查看预订任务进度");
                    if (trip.booking != null && !"FAILED".equals(trip.booking.status()))
                        return trip;
                    checkVersion(trip, input.version());
                    state(trip, Status.APPROVED);
                    require(trip.approvedPlan != null, 409, "APPROVAL_REQUIRED", "请先完成行程审批");
                    if (input.mode() == BookingMode.SOLD_OUT) {
                        trip.booking =
                                new Booking(
                                        null,
                                        trip.approvedPlan.totalCents(),
                                        "FAILED",
                                        input.mode());
                        event(trip, actor, "模拟预订失败", "模拟供应商库存不足，未生成订单，可重试");
                    } else {
                        String orderNo =
                                "SIM-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
                        jdbc.update(
                                "INSERT INTO"
                                    + " booking_supplier_order(organization_id,trip_id,order_no,amount_cents,created_at_ms)"
                                    + " VALUES(?,?,?,?,?)",
                                trip.organizationId,
                                id,
                                orderNo,
                                trip.approvedPlan.totalCents(),
                                Instant.now().toEpochMilli());
                        boolean unknown = input.mode() == BookingMode.TIMEOUT_AFTER_SUCCESS;
                        trip.booking =
                                new Booking(
                                        unknown ? null : orderNo,
                                        trip.approvedPlan.totalCents(),
                                        unknown ? "UNKNOWN" : "CONFIRMED",
                                        input.mode());
                        trip.status = unknown ? Status.BOOKING_UNKNOWN : Status.BOOKED;
                        event(
                                trip,
                                actor,
                                unknown ? "模拟响应超时" : "模拟预订成功",
                                unknown
                                        ? "供应商结果待确认，请查询预订结果；重复点击不会重新下单"
                                        : "已生成模拟订单 " + orderNo + "，不产生真实出票或扣款");
                    }
                    repository.save(trip);
                    return trip;
                });
    }

    /** 使用原差旅业务键查询已持久化的供应商记录，重复查询不重复推进状态。 */
    public Trip reconcile(Actor actor, String id) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip trip = repository.get(id, actor, true);
                    if (trip.booking != null && "CONFIRMED".equals(trip.booking.status()))
                        return trip;
                    state(trip, Status.BOOKING_UNKNOWN);
                    var orders =
                            jdbc.query(
                                    "SELECT order_no,amount_cents FROM booking_supplier_order WHERE"
                                            + " organization_id=? AND trip_id=?",
                                    (rs, n) ->
                                            new Booking(
                                                    rs.getString(1),
                                                    rs.getLong(2),
                                                    "CONFIRMED",
                                                    trip.booking.mode()),
                                    trip.organizationId,
                                    id);
                    require(orders.size() == 1, 503, "SUPPLIER_PENDING", "供应商仍未返回明确结果，请稍后查询");
                    var order = orders.getFirst();
                    trip.booking = order;
                    trip.status = Status.BOOKED;
                    event(trip, actor, "预订结果已确认", "查询到原模拟订单 " + trip.booking.orderNo() + "，未重复预订");
                    repository.save(trip);
                    return trip;
                });
    }
}

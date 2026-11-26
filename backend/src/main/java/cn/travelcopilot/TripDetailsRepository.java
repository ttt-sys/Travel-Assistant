package cn.travelcopilot;

import cn.travelcopilot.Models.*;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

/** 申请子表读写；所有方法只接收已授权申请，组织条件始终随业务键传递。 */
final class TripDetailsRepository {
    private final JdbcTemplate jdbc;
    private final JsonCodec json;

    TripDetailsRepository(JdbcTemplate jdbc, JsonCodec json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void load(Trip trip, String approvedPlanId) {
        trip.plans =
                jdbc.query(
                        "SELECT snapshot FROM itinerary_plan WHERE organization_id=? AND trip_id=?"
                                + " AND revision=? ORDER BY position_no",
                        (rs, n) -> json.read(rs.getString(1), Plan.class),
                        trip.organizationId,
                        trip.id,
                        trip.planRevision);
        trip.approvedPlan =
                trip.plans.stream()
                        .filter(p -> p.id().equals(approvedPlanId))
                        .findFirst()
                        .orElse(null);
        var bookings =
                jdbc.query(
                        "SELECT order_no,amount_cents,status,mode FROM travel_booking WHERE"
                                + " organization_id=? AND trip_id=?",
                        (rs, n) ->
                                new Booking(
                                        rs.getString(1),
                                        rs.getLong(2),
                                        rs.getString(3),
                                        BookingMode.valueOf(rs.getString(4))),
                        trip.organizationId,
                        trip.id);
        trip.booking = bookings.isEmpty() ? null : bookings.getFirst();
        var claims =
                jdbc.queryForList(
                        "SELECT total_cents FROM expense_claim WHERE organization_id=? AND"
                                + " trip_id=?",
                        Long.class,
                        trip.organizationId,
                        trip.id);
        if (!claims.isEmpty()) {
            var items =
                    jdbc.query(
                            "SELECT category,expense_date,receipt_no,amount_cents,description FROM"
                                + " expense_claim_line WHERE organization_id=? AND trip_id=? ORDER"
                                + " BY line_no",
                            (rs, n) ->
                                    new ExpenseLine(
                                            rs.getString(1),
                                            rs.getDate(2).toLocalDate(),
                                            rs.getString(3),
                                            rs.getLong(4),
                                            rs.getString(5)),
                            trip.organizationId,
                            trip.id);
            trip.expense = new Expense(items, claims.getFirst());
        }
        trip.events =
                jdbc.query(
                        "SELECT id,occurred_at_ms,actor_name,action,detail,actor_id FROM"
                                + " audit_event WHERE organization_id=? AND trip_id=? ORDER BY"
                                + " sequence_no",
                        (rs, n) ->
                                new Event(
                                        rs.getString(1),
                                        Instant.ofEpochMilli(rs.getLong(2)),
                                        rs.getString(3),
                                        rs.getString(4),
                                        rs.getString(5),
                                        rs.getString(6)),
                        trip.organizationId,
                        trip.id);
    }

    void save(Trip trip) {
        savePlans(trip);
        saveBooking(trip);
        saveExpense(trip);
        appendAudit(trip);
    }

    private void savePlans(Trip trip) {
        if (trip.plans.isEmpty()) return;
        int count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM itinerary_plan WHERE organization_id=? AND trip_id=?"
                                + " AND revision=?",
                        Integer.class,
                        trip.organizationId,
                        trip.id,
                        trip.planRevision);
        // 一个方案批次只插入一次；申请锁串行化写入，历史报价不能被后续审批覆盖。
        if (count > 0) return;
        for (int position = 0; position < trip.plans.size(); position++) {
            Plan plan = trip.plans.get(position);
            jdbc.update(
                    "INSERT INTO"
                        + " itinerary_plan(organization_id,trip_id,revision,plan_id,position_no,total_cents,compliant,created_at_ms,snapshot)"
                        + " VALUES(?,?,?,?,?,?,?,?,?)",
                    trip.organizationId,
                    trip.id,
                    trip.planRevision,
                    plan.id(),
                    position,
                    plan.totalCents(),
                    plan.compliant(),
                    trip.updatedAt.toEpochMilli(),
                    json.write(plan));
        }
    }

    private void saveBooking(Trip trip) {
        if (trip.booking == null) return;
        Booking booking = trip.booking;
        int updated =
                jdbc.update(
                        "UPDATE travel_booking SET order_no=?,amount_cents=?,status=?,mode=? WHERE"
                                + " organization_id=? AND trip_id=?",
                        booking.orderNo(),
                        booking.amountCents(),
                        booking.status(),
                        booking.mode().name(),
                        trip.organizationId,
                        trip.id);
        if (updated == 0
                && jdbc.queryForObject(
                                "SELECT COUNT(*) FROM travel_booking WHERE organization_id=? AND"
                                        + " trip_id=?",
                                Integer.class,
                                trip.organizationId,
                                trip.id)
                        == 0)
            jdbc.update(
                    "INSERT INTO"
                        + " travel_booking(organization_id,trip_id,order_no,amount_cents,status,mode)"
                        + " VALUES(?,?,?,?,?,?)",
                    trip.organizationId,
                    trip.id,
                    booking.orderNo(),
                    booking.amountCents(),
                    booking.status(),
                    booking.mode().name());
    }

    private void saveExpense(Trip trip) {
        if (trip.expense == null) return;
        int count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM expense_claim WHERE organization_id=? AND trip_id=?",
                        Integer.class,
                        trip.organizationId,
                        trip.id);
        if (count == 0)
            jdbc.update(
                    "INSERT INTO expense_claim(organization_id,trip_id,total_cents) VALUES(?,?,?)",
                    trip.organizationId,
                    trip.id,
                    trip.expense.totalCents());
        else
            jdbc.update(
                    "UPDATE expense_claim SET total_cents=? WHERE organization_id=? AND trip_id=?",
                    trip.expense.totalCents(),
                    trip.organizationId,
                    trip.id);
        // 退回重提与申请版本更新共用事务；唯一键失败时旧明细整体回滚。
        jdbc.update(
                "DELETE FROM expense_claim_line WHERE organization_id=? AND trip_id=?",
                trip.organizationId,
                trip.id);
        for (int line = 0; line < trip.expense.items().size(); line++) {
            ExpenseLine item = trip.expense.items().get(line);
            jdbc.update(
                    "INSERT INTO"
                        + " expense_claim_line(organization_id,trip_id,line_no,receipt_no,category,expense_date,amount_cents,description)"
                        + " VALUES(?,?,?,?,?,?,?,?)",
                    trip.organizationId,
                    trip.id,
                    line,
                    item.receiptNo(),
                    item.category(),
                    item.date(),
                    item.amountCents(),
                    item.description());
        }
    }

    private void appendAudit(Trip trip) {
        int count =
                jdbc.queryForObject(
                        "SELECT COUNT(*) FROM audit_event WHERE organization_id=? AND trip_id=?",
                        Integer.class,
                        trip.organizationId,
                        trip.id);
        for (int position = count; position < trip.events.size(); position++) {
            Event event = trip.events.get(position);
            jdbc.update(
                    "INSERT INTO"
                        + " audit_event(id,organization_id,trip_id,sequence_no,occurred_at_ms,actor_id,actor_name,action,detail)"
                        + " VALUES(?,?,?,?,?,?,?,?,?)",
                    event.id(),
                    trip.organizationId,
                    trip.id,
                    position,
                    event.at().toEpochMilli(),
                    event.actorId(),
                    event.actor(),
                    event.action(),
                    event.detail());
        }
    }

    List<PlanRevision> history(Trip trip) {
        return jdbc.query(
                "SELECT revision,created_at_ms,snapshot FROM itinerary_plan WHERE organization_id=?"
                        + " AND trip_id=? ORDER BY revision DESC,position_no",
                (rs, n) ->
                        new PlanRevision(
                                rs.getInt(1),
                                Instant.ofEpochMilli(rs.getLong(2)),
                                json.read(rs.getString(3), Plan.class)),
                trip.organizationId,
                trip.id);
    }
}

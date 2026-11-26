package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** 从真实V1结构验证迁移保留业务状态与历史；不依赖应用种子数据。 */
class LegacyMigrationTest {
    @Test
    void legacyCompletedTripAndAuditSurviveMigrationAndSecondStartup() {
        String url = "jdbc:h2:mem:migration_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1")
                .load()
                .migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        Trip trip = legacyTrip();
        insertLegacy(jdbc, trip);
        String previousSnapshot =
                jdbc.queryForObject("SELECT snapshot FROM trip WHERE id=?", String.class, trip.id);
        var flyway =
                Flyway.configure()
                        .dataSource(url, "sa", "")
                        .locations("classpath:db/migration", "classpath:db/common")
                        .load();
        flyway.migrate();
        flyway.migrate();
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        Actor actor =
                new Actor(
                        "user-old",
                        "legacy",
                        "历史员工",
                        Role.EMPLOYEE,
                        "org-demo",
                        "demo",
                        "演示组织",
                        "dept-demo",
                        "交付部");
        Trip migrated = new TripRepository(jdbc, mapper).get(trip.id, actor, false);
        assertThat(migrated.status).isEqualTo(Status.COMPLETED);
        assertThat(migrated.version).isEqualTo(8);
        assertThat(migrated.expense.totalCents()).isEqualTo(24000);
        assertThat(migrated.booking.orderNo()).isEqualTo("SIM-LEGACY");
        assertThat(
                        jdbc.queryForObject(
                                "SELECT created_at_ms FROM booking_supplier_order WHERE trip_id=?",
                                Long.class,
                                trip.id))
                .isEqualTo(trip.createdAt.toEpochMilli());
        assertThat(migrated.events).hasSize(1);
        assertThat(migrated.events.getFirst().actorId()).isNull();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_record", Integer.class))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT snapshot FROM trip WHERE id=?", String.class, trip.id))
                .isEqualTo(previousSnapshot);
    }

    @Test
    void invalidLegacySnapshotStopsMigrationWithoutSilentlySkippingTrip() {
        String url = "jdbc:h2:mem:invalid_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        Flyway.configure()
                .dataSource(url, "sa", "")
                .locations("classpath:db/migration")
                .target("1")
                .load()
                .migrate();
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        Trip trip = legacyTrip();
        insertLegacy(jdbc, trip);
        jdbc.update("UPDATE trip SET snapshot='invalid-json' WHERE id=?", trip.id);
        var flyway =
                Flyway.configure()
                        .dataSource(url, "sa", "")
                        .locations("classpath:db/migration", "classpath:db/common")
                        .load();
        assertThatThrownBy(flyway::migrate)
                .isInstanceOf(org.flywaydb.core.api.FlywayException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM travel_application", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trip", Integer.class)).isEqualTo(1);
    }

    private Trip legacyTrip() {
        Trip trip = new Trip();
        trip.id = UUID.randomUUID().toString();
        trip.ownerId = "user-old";
        trip.ownerName = "历史员工";
        trip.status = Status.COMPLETED;
        trip.version = 8;
        trip.createdAt = Instant.parse("2026-11-01T00:00:00Z");
        trip.updatedAt = trip.createdAt.plusSeconds(3600);
        trip.request =
                new TripInput(
                        "杭州",
                        "上海",
                        LocalDate.of(2026, 11, 2),
                        LocalDate.of(2026, 11, 4),
                        "迁移历史演示单",
                        200000,
                        "");
        Plan plan = new Plan("plan-0", "经济方案", "历史报价", List.of(), 81600, true, List.of());
        trip.plans = List.of(plan);
        trip.selectedPlanId = plan.id();
        trip.approvedPlan = plan;
        trip.booking = new Booking("SIM-LEGACY", 81600, "CONFIRMED", BookingMode.NORMAL);
        trip.expense =
                new Expense(
                        List.of(
                                new ExpenseLine(
                                        "TRANSPORT",
                                        LocalDate.of(2026, 11, 2),
                                        "LEGACY-1",
                                        24000,
                                        "车票")),
                        24000);
        trip.events =
                List.of(new Event("event-old", trip.createdAt, "历史财务", "报销审核通过", "核对一致", null));
        return trip;
    }

    private void insertLegacy(JdbcTemplate jdbc, Trip trip) {
        jdbc.update(
                "INSERT INTO app_user(id,username,display_name,role,password_hash)"
                        + " VALUES('user-old','legacy','历史员工','EMPLOYEE','unused-hash')");
        var codec = new JsonCodec(JsonMapper.builder().addModule(new JavaTimeModule()).build());
        jdbc.update(
                "INSERT INTO trip(id,owner_id,status,version,created_at,updated_at,snapshot)"
                        + " VALUES(?,?,?,?,?,?,?)",
                trip.id,
                trip.ownerId,
                trip.status.name(),
                trip.version,
                java.sql.Timestamp.from(trip.createdAt),
                java.sql.Timestamp.from(trip.updatedAt),
                codec.write(trip));
        jdbc.update(
                "INSERT INTO supplier_order(trip_id,order_no,amount_cents,created_at)"
                        + " VALUES(?,?,?,?)",
                trip.id,
                trip.booking.orderNo(),
                trip.booking.amountCents(),
                java.sql.Timestamp.from(trip.createdAt));
        jdbc.update(
                "INSERT INTO expense_receipt(receipt_no,trip_id) VALUES('LEGACY-1',?)", trip.id);
    }
}

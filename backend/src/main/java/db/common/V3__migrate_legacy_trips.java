package db.common;

import cn.travelcopilot.JsonCodec;
import cn.travelcopilot.Models.*;
import cn.travelcopilot.TripRepository;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.Map;

/** 将V1聚合迁入关系表。只读旧表，按ID每批50条；数据损坏时失败，不跳过或伪造历史身份。 */
public class V3__migrate_legacy_trips extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return 1;
    }

    @Override
    public void migrate(Context context) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(), true));
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        var codec = new JsonCodec(mapper);
        var repository = new TripRepository(jdbc, mapper);
        String cursor = "";
        while (true) {
            var rows =
                    jdbc.query(
                            "SELECT id,snapshot FROM trip WHERE id>? ORDER BY id LIMIT 50",
                            (rs, n) -> Map.entry(rs.getString(1), rs.getString(2)),
                            cursor);
            if (rows.isEmpty()) break;
            for (var row : rows) {
                Trip trip = codec.read(row.getValue(), Trip.class);
                if (!row.getKey().equals(trip.id))
                    throw new IllegalStateException("Legacy trip ID mismatch");
                var scope =
                        jdbc.queryForMap(
                                "SELECT organization_id,department_id FROM app_user WHERE id=?",
                                trip.ownerId);
                trip.organizationId = (String) scope.get("organization_id");
                trip.departmentId = (String) scope.get("department_id");
                trip.planRevision = trip.version;
                repository.insert(trip);
                migrateApprovals(jdbc, trip);
            }
            cursor = rows.getLast().getKey();
        }
        jdbc.update(
                "INSERT INTO"
                    + " booking_supplier_order(organization_id,trip_id,order_no,amount_cents,created_at_ms)"
                    + " SELECT"
                    + " a.organization_id,s.trip_id,s.order_no,s.amount_cents,a.updated_at_ms FROM"
                    + " supplier_order s JOIN travel_application a ON a.id=s.trip_id");
    }

    private void migrateApprovals(JdbcTemplate jdbc, Trip trip) {
        for (Event event : trip.events) {
            String stage =
                    switch (event.action()) {
                        case "审批通过", "审批退回" -> "TRAVEL";
                        case "报销审核通过", "报销退回" -> "EXPENSE";
                        default -> null;
                    };
            if (stage == null) continue;
            // V1只保存操作人显示名，没有可靠账号ID和审批时的版本，保留空值而不猜测。
            jdbc.update(
                    "INSERT INTO"
                        + " approval_record(id,organization_id,trip_id,stage,approved,note,actor_id,actor_name,decided_at_ms,application_version,plan_revision)"
                        + " VALUES(?,?,?,?,?,?,NULL,?,?,NULL,NULL)",
                    event.id(),
                    trip.organizationId,
                    trip.id,
                    stage,
                    event.action().endsWith("通过"),
                    event.detail(),
                    event.actor(),
                    event.at().toEpochMilli());
        }
    }
}

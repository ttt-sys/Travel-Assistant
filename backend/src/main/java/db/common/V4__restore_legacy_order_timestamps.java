package db.common;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 恢复V1模拟供应商订单的真实创建时间。 V3批量复制时使用了申请更新时间；本迁移仅按旧订单业务键修正，不触碰升级后新订单。 */
public class V4__restore_legacy_order_timestamps extends BaseJavaMigration {
    @Override
    public Integer getChecksum() {
        return 1;
    }

    @Override
    public void migrate(Context context) {
        var jdbc = new JdbcTemplate(new SingleConnectionDataSource(context.getConnection(), true));
        String cursor = "";
        while (true) {
            var orders =
                    jdbc.query(
                            "SELECT a.organization_id,s.trip_id,s.created_at FROM supplier_order s"
                                    + " JOIN travel_application a ON a.id=s.trip_id"
                                    + " WHERE s.trip_id>? ORDER BY s.trip_id LIMIT 50",
                            (rs, row) ->
                                    new LegacyOrder(
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getTimestamp(3).toInstant().toEpochMilli()),
                            cursor);
            if (orders.isEmpty()) return;
            for (var order : orders) {
                int count =
                        jdbc.update(
                                "UPDATE booking_supplier_order SET created_at_ms=?"
                                        + " WHERE organization_id=? AND trip_id=?",
                                order.createdAtMillis(),
                                order.organizationId(),
                                order.tripId());
                if (count != 1) throw new IllegalStateException("Legacy supplier order missing");
            }
            cursor = orders.getLast().tripId();
        }
    }

    private record LegacyOrder(String organizationId, String tripId, long createdAtMillis) {}
}

package cn.travelcopilot;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/** 离线V1迁移工具。连接信息只读TRANSFER_DB_*环境变量，不导出会话。 导出包含密码摘要，必须放入受控备份目录；导入仅允许空的V1库，不覆盖已有记录。 */
public final class LegacyDataTransfer {
    private LegacyDataTransfer() {}

    /** export读取V1库并新建备份文件；import事务插入空MySQL V1库，后续启动执行V2/V3。 */
    public static void run(String operation, Path file) throws Exception {
        String url = required("TRANSFER_DB_URL");
        var source =
                new DriverManagerDataSource(
                        url,
                        required("TRANSFER_DB_USERNAME"),
                        System.getenv().getOrDefault("TRANSFER_DB_PASSWORD", ""));
        var jdbc = new JdbcTemplate(source);
        var mapper = JsonMapper.builder().addModule(new JavaTimeModule()).build();
        if (operation.equals("legacy-export")) {
            requireV1(jdbc);
            requireBounded(jdbc);
            var users =
                    jdbc.query(
                            "SELECT id,username,display_name,role,password_hash FROM app_user ORDER"
                                    + " BY id",
                            (rs, n) ->
                                    new UserRow(
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getString(3),
                                            rs.getString(4),
                                            rs.getString(5)));
            var trips =
                    jdbc.query(
                            "SELECT id,owner_id,status,version,created_at,updated_at,snapshot FROM"
                                    + " trip ORDER BY id",
                            (rs, n) ->
                                    new TripRow(
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getString(3),
                                            rs.getInt(4),
                                            rs.getTimestamp(5).toInstant(),
                                            rs.getTimestamp(6).toInstant(),
                                            rs.getString(7)));
            var orders =
                    jdbc.query(
                            "SELECT trip_id,order_no,amount_cents,created_at FROM supplier_order"
                                    + " ORDER BY trip_id",
                            (rs, n) ->
                                    new SupplierRow(
                                            rs.getString(1),
                                            rs.getString(2),
                                            rs.getLong(3),
                                            rs.getTimestamp(4).toInstant()));
            var receipts =
                    jdbc.query(
                            "SELECT receipt_no,trip_id FROM expense_receipt ORDER BY receipt_no",
                            (rs, n) -> new ReceiptRow(rs.getString(1), rs.getString(2)));
            Files.write(
                    file,
                    mapper.writerWithDefaultPrettyPrinter()
                            .writeValueAsBytes(new Bundle(1, users, trips, orders, receipts)),
                    StandardOpenOption.CREATE_NEW);
            System.out.println(
                    "Exported V1 bundle: users="
                            + users.size()
                            + ", trips="
                            + trips.size()
                            + ", orders="
                            + orders.size()
                            + ", receipts="
                            + receipts.size());
            return;
        }
        if (!operation.equals("legacy-import") || !url.startsWith("jdbc:mysql:"))
            throw new IllegalArgumentException("Import requires MySQL target");
        if (Files.size(file) > 50L * 1024 * 1024)
            throw new IllegalArgumentException("Bundle exceeds 50 MiB");
        Bundle bundle = mapper.readValue(Files.readAllBytes(file), Bundle.class);
        if (bundle.formatVersion() != 1 || bundle.trips().size() > 10000)
            throw new IllegalArgumentException("Unsupported bundle");
        // 目标只能为空库或上次建表后未导入的V1库，禁止向已升级的活动库写旧格式。
        try (var connection = source.getConnection();
                var tables =
                        connection
                                .getMetaData()
                                .getTables(
                                        connection.getCatalog(),
                                        null,
                                        "%",
                                        new String[] {"TABLE"})) {
            if (tables.next()) {
                requireV1(jdbc);
                requireEmpty(jdbc);
            }
        }
        Flyway.configure()
                .dataSource(source)
                .locations("classpath:db/mysql")
                .target("1")
                .load()
                .migrate();
        new TransactionTemplate(new DataSourceTransactionManager(source))
                .executeWithoutResult(
                        tx -> {
                            requireEmpty(jdbc);
                            for (var user : bundle.users())
                                jdbc.update(
                                        "INSERT INTO"
                                            + " app_user(id,username,display_name,role,password_hash)"
                                            + " VALUES(?,?,?,?,?)",
                                        user.id(),
                                        user.username(),
                                        user.name(),
                                        user.role(),
                                        user.passwordHash());
                            for (var trip : bundle.trips())
                                jdbc.update(
                                        "INSERT INTO"
                                            + " trip(id,owner_id,status,version,created_at,updated_at,snapshot)"
                                            + " VALUES(?,?,?,?,?,?,?)",
                                        trip.id(),
                                        trip.ownerId(),
                                        trip.status(),
                                        trip.version(),
                                        Timestamp.from(trip.createdAt()),
                                        Timestamp.from(trip.updatedAt()),
                                        trip.snapshot());
                            for (var order : bundle.orders())
                                jdbc.update(
                                        "INSERT INTO"
                                            + " supplier_order(trip_id,order_no,amount_cents,created_at)"
                                            + " VALUES(?,?,?,?)",
                                        order.tripId(),
                                        order.orderNo(),
                                        order.amountCents(),
                                        Timestamp.from(order.createdAt()));
                            for (var receipt : bundle.receipts())
                                jdbc.update(
                                        "INSERT INTO expense_receipt(receipt_no,trip_id)"
                                                + " VALUES(?,?)",
                                        receipt.receiptNo(),
                                        receipt.tripId());
                        });
        System.out.println(
                "Imported V1 bundle: trips="
                        + bundle.trips().size()
                        + ". Start MySQL profile to migrate to the latest schema.");
    }

    private static void requireV1(JdbcTemplate jdbc) {
        // 表名大小写与引用方式在H2/MySQL不同；Flyway API提供一致的迁移版本读取。
        var current = Flyway.configure().dataSource(jdbc.getDataSource()).load().info().current();
        if (current == null || !"1".equals(current.getVersion().getVersion()))
            throw new IllegalStateException("Only V1 databases are accepted");
    }

    private static void requireBounded(JdbcTemplate jdbc) {
        for (String table : List.of("app_user", "trip", "supplier_order", "expense_receipt"))
            if (jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class) > 10000)
                throw new IllegalStateException("Use a batch migration for larger databases");
    }

    private static void requireEmpty(JdbcTemplate jdbc) {
        for (String table : List.of("app_user", "trip", "supplier_order", "expense_receipt"))
            if (jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class) != 0)
                throw new IllegalStateException("Target must be empty; no overwrite is permitted");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("Missing environment variable: " + name);
        return value;
    }

    public record UserRow(
            String id, String username, String name, String role, String passwordHash) {}

    public record TripRow(
            String id,
            String ownerId,
            String status,
            int version,
            Instant createdAt,
            Instant updatedAt,
            String snapshot) {}

    public record SupplierRow(String tripId, String orderNo, long amountCents, Instant createdAt) {}

    public record ReceiptRow(String receiptNo, String tripId) {}

    public record Bundle(
            int formatVersion,
            List<UserRow> users,
            List<TripRow> trips,
            List<SupplierRow> orders,
            List<ReceiptRow> receipts) {}
}

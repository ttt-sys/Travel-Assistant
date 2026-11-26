package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;
import static cn.travelcopilot.TripService.*;

import cn.travelcopilot.Models.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** 私有报销凭证。演示使用数据库分块保存，元数据和内容同一事务，不暴露本地路径或公共 URL。 */
@Service
public class AttachmentService {
    public record Attachment(
            String id,
            String receiptNo,
            String fileName,
            String contentType,
            long sizeBytes,
            long createdAtMs) {}

    public record Download(Attachment attachment, byte[] content) {}

    private final TripRepository trips;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public AttachmentService(
            TripRepository trips, JdbcTemplate jdbc, TransactionTemplate transaction) {
        this.trips = trips;
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    /** 每份最多 1 MiB、每单最多 16 份；仅本人在可编辑报销阶段上传，票据号用于关联明细。 */
    public Attachment upload(Actor actor, String tripId, String receiptNo, MultipartFile file) {
        role(actor, Role.EMPLOYEE);
        require(
                receiptNo != null
                        && !receiptNo.isBlank()
                        && receiptNo.equals(receiptNo.trim())
                        && receiptNo.length() <= 80,
                422,
                "INVALID_RECEIPT",
                "请先填写有效票据编号");
        require(
                file.getSize() > 0 && file.getSize() <= 1048576,
                413,
                "FILE_SIZE",
                "凭证必须为 1 MB 以内的非空文件");
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(400, "FILE_READ", "无法读取上传文件");
        }
        String type = contentType(content);
        String original = Objects.requireNonNullElse(file.getOriginalFilename(), "凭证");
        String name = original.replaceAll("[\\\\/\\p{Cntrl}]", "_");
        require(!name.isBlank() && name.length() <= 160, 422, "FILE_NAME", "文件名须为 1–160 个字符");
        String encoded = Base64.getEncoder().encodeToString(content);
        Attachment attachment =
                new Attachment(
                        UUID.randomUUID().toString(),
                        receiptNo,
                        name,
                        type,
                        content.length,
                        Instant.now().toEpochMilli());
        return transaction.execute(
                tx -> {
                    Trip trip = trips.get(tripId, actor, true);
                    state(trip, Status.BOOKED, Status.EXPENSE_REJECTED);
                    require(
                            listInternal(trip).size() < 16,
                            422,
                            "ATTACHMENT_LIMIT",
                            "每张申请最多上传 16 份凭证");
                    jdbc.update(
                            "INSERT INTO"
                                + " expense_attachment(id,organization_id,trip_id,owner_id,receipt_no,file_name,content_type,size_bytes,created_at_ms)"
                                + " VALUES(?,?,?,?,?,?,?,?,?)",
                            attachment.id(),
                            actor.organizationId(),
                            tripId,
                            actor.id(),
                            receiptNo,
                            name,
                            type,
                            content.length,
                            attachment.createdAtMs());
                    for (int offset = 0, chunk = 0;
                            offset < encoded.length();
                            offset += 48000, chunk++)
                        jdbc.update(
                                "INSERT INTO"
                                    + " expense_attachment_chunk(attachment_id,chunk_no,content_base64)"
                                    + " VALUES(?,?,?)",
                                attachment.id(),
                                chunk,
                                encoded.substring(
                                        offset, Math.min(encoded.length(), offset + 48000)));
                    event(trip, actor, "上传报销凭证", "票据 " + receiptNo + " · " + name);
                    trips.save(trip);
                    return attachment;
                });
    }

    /** 资源授权与列表读取共用事务；经理按部门、财务按组织读取，其他员工不可见。 */
    public List<Attachment> list(Actor actor, String tripId) {
        return transaction.execute(tx -> listInternal(trips.get(tripId, actor, false)));
    }

    /** 下载先校验完整差旅权限，再读取归属当前申请的内容；无权或不存在统一 404。 */
    public Download download(Actor actor, String tripId, String id) {
        return transaction.execute(
                tx -> {
                    Trip trip = trips.get(tripId, actor, false);
                    Attachment attachment = find(trip, id);
                    String data =
                            String.join(
                                    "",
                                    jdbc.queryForList(
                                            "SELECT content_base64 FROM expense_attachment_chunk"
                                                    + " WHERE attachment_id=? ORDER BY chunk_no",
                                            String.class,
                                            id));
                    byte[] content = Base64.getDecoder().decode(data);
                    require(
                            content.length == attachment.sizeBytes(),
                            500,
                            "ATTACHMENT_CORRUPT",
                            "凭证内容损坏，请联系维护人员");
                    return new Download(attachment, content);
                });
    }

    /** 审核期间凭证冻结；删除与审计同一事务，保留真实操作痕迹。 */
    public void delete(Actor actor, String tripId, String id) {
        role(actor, Role.EMPLOYEE);
        transaction.executeWithoutResult(
                tx -> {
                    Trip trip = trips.get(tripId, actor, true);
                    state(trip, Status.BOOKED, Status.EXPENSE_REJECTED);
                    Attachment attachment = find(trip, id);
                    jdbc.update("DELETE FROM expense_attachment_chunk WHERE attachment_id=?", id);
                    jdbc.update(
                            "DELETE FROM expense_attachment WHERE organization_id=? AND trip_id=?"
                                    + " AND id=?",
                            actor.organizationId(),
                            tripId,
                            id);
                    event(trip, actor, "删除报销凭证", attachment.fileName());
                    trips.save(trip);
                });
    }

    /** 在提交报销的申请锁内调用，保证每份上传凭证都对应本次报销明细。历史无附件的报销仍兼容。 */
    void validateReceipts(Trip trip, Set<String> receiptNos) {
        require(
                listInternal(trip).stream().allMatch(item -> receiptNos.contains(item.receiptNo())),
                422,
                "ATTACHMENT_RECEIPT",
                "存在未关联本次明细的凭证，请修正票据编号或删除凭证");
    }

    private Attachment find(Trip trip, String id) {
        return listInternal(trip).stream()
                .filter(item -> item.id().equals(id))
                .findFirst()
                .orElseThrow(() -> new BusinessException(404, "NOT_FOUND", "凭证不存在或无权访问"));
    }

    private List<Attachment> listInternal(Trip trip) {
        return jdbc.query(
                "SELECT id,receipt_no,file_name,content_type,size_bytes,created_at_ms FROM"
                        + " expense_attachment WHERE organization_id=? AND trip_id=? ORDER BY"
                        + " created_at_ms,id",
                (rs, n) ->
                        new Attachment(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getLong(5),
                                rs.getLong(6)),
                trip.organizationId,
                trip.id);
    }

    private static String contentType(byte[] bytes) {
        if (bytes.length >= 8
                && bytes[0] == '%'
                && bytes[1] == 'P'
                && bytes[2] == 'D'
                && bytes[3] == 'F'
                && bytes[4] == '-') return "application/pdf";
        if (bytes.length >= 8
                && Arrays.equals(
                        Arrays.copyOf(bytes, 8),
                        new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10})) return "image/png";
        if (bytes.length >= 3
                && bytes[0] == (byte) 255
                && bytes[1] == (byte) 216
                && bytes[2] == (byte) 255) return "image/jpeg";
        throw new BusinessException(415, "FILE_TYPE", "仅支持 PDF、PNG、JPEG 凭证，不接受其他类型或伪装扩展名");
    }
}

package cn.travelcopilot;

import cn.travelcopilot.FulfillmentModels.*;

import jakarta.validation.Valid;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 第四阶段 HTTP 边界；不提供修改审批结果、订单状态或供应商幂等键的接口。 */
@RestController
@RequestMapping("/api/trips/{id}")
public class FulfillmentController {
    private final AuthService auth;
    private final FulfillmentService fulfillment;
    private final AttachmentService attachments;

    public FulfillmentController(
            AuthService auth, FulfillmentService fulfillment, AttachmentService attachments) {
        this.auth = auth;
        this.fulfillment = fulfillment;
        this.attachments = attachments;
    }

    @GetMapping("/fulfillment")
    public Map<String, Object> get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        Map<String, Object> result = new HashMap<>();
        result.put("task", fulfillment.get(auth.actor(token), id));
        return result;
    }

    @PostMapping("/fulfillment")
    public Task start(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody StartInput input) {
        return fulfillment.start(auth.actor(token), id, input);
    }

    @PostMapping("/fulfillment/retry")
    public Task retry(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return fulfillment.retry(auth.actor(token), id);
    }

    @GetMapping("/attachments")
    public List<AttachmentService.Attachment> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return attachments.list(auth.actor(token), id);
    }

    @PostMapping(value = "/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AttachmentService.Attachment upload(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @RequestParam String receiptNo,
            @RequestParam MultipartFile file) {
        return attachments.upload(auth.actor(token), id, receiptNo, file);
    }

    @DeleteMapping("/attachments/{attachmentId}")
    public Map<String, Boolean> delete(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @PathVariable String attachmentId) {
        attachments.delete(auth.actor(token), id, attachmentId);
        return Map.of("success", true);
    }

    @GetMapping("/attachments/{attachmentId}")
    public ResponseEntity<byte[]> download(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @PathVariable String attachmentId) {
        var download = attachments.download(auth.actor(token), id, attachmentId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(download.attachment().contentType()))
                .header(
                        "Content-Disposition",
                        ContentDisposition.attachment()
                                .filename(download.attachment().fileName(), StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .header("X-Content-Type-Options", "nosniff")
                .header("Cache-Control", "no-store")
                .header("Content-Security-Policy", "sandbox")
                .body(download.content());
    }
}

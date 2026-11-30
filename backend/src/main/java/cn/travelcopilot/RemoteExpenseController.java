package cn.travelcopilot;

import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** 本人远程核对任务入口。客户端只能提交申请和版本，身份与费用快照由服务端读取。 */
@RestController
@RequestMapping("/api")
public class RemoteExpenseController {
    private final AuthService auth;
    private final RemoteExpenseService service;

    public RemoteExpenseController(AuthService auth, RemoteExpenseService service) {
        this.auth = auth;
        this.service = service;
    }

    public record Configuration(boolean configured, String mode, String protocolVersion) {}

    @GetMapping("/a2a/expense/config")
    public Configuration config(
            @RequestHeader(value = "Authorization", required = false) String token) {
        auth.actor(token);
        return new Configuration(service.configured(), "DEMO", "0.3.0");
    }

    @GetMapping("/a2a/expense/discover")
    public JsonNode discover(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return service.discover(auth.actor(token));
    }

    @PostMapping("/trips/{tripId}/remote-expense-runs")
    public View start(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId,
            @Valid @RequestBody StartInput input) {
        return service.start(auth.actor(token), tripId, input);
    }

    @GetMapping("/trips/{tripId}/remote-expense-runs")
    public List<View> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId) {
        return service.list(auth.actor(token), tripId);
    }

    @GetMapping("/remote-expense-runs/{id}")
    public View get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.get(auth.actor(token), id);
    }

    @PostMapping("/remote-expense-runs/{id}/resume")
    public View resume(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.resume(auth.actor(token), id);
    }

    @PostMapping("/remote-expense-runs/{id}/cancel")
    public View cancel(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.cancel(auth.actor(token), id);
    }

    @GetMapping("/remote-expense-runs/{id}/download")
    public ResponseEntity<byte[]> download(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Content-Disposition", "attachment; filename=expense-review.json")
                .body(service.download(auth.actor(token), id));
    }
}

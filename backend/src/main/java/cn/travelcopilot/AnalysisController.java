package cn.travelcopilot;

import cn.travelcopilot.AnalysisModels.*;

import jakarta.validation.Valid;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/** 认证后的分析任务及私有文件入口；下载文件名为服务端固定值，禁止传入路径。 */
@RestController
@RequestMapping("/api")
public class AnalysisController {
    private final AuthService auth;
    private final AnalysisService service;

    public AnalysisController(AuthService auth, AnalysisService service) {
        this.auth = auth;
        this.service = service;
    }

    @GetMapping("/analysis/config")
    public Map<String, Object> config(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return Map.of(
                "configured",
                service.configured(auth.actor(token)),
                "retentionDays",
                7,
                "mode",
                "CONTAINER");
    }

    @GetMapping("/trips/{tripId}/analysis-tasks")
    public List<View> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId) {
        return service.list(auth.actor(token), tripId);
    }

    @PostMapping("/trips/{tripId}/analysis-tasks")
    public View start(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId,
            @Valid @RequestBody StartInput input) {
        return service.start(auth.actor(token), tripId, input);
    }

    @GetMapping("/analysis-tasks/{id}")
    public View get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.get(auth.actor(token), id);
    }

    @PostMapping("/analysis-tasks/{id}/cancel")
    public View cancel(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.cancel(auth.actor(token), id);
    }

    @PostMapping("/analysis-tasks/{id}/retry")
    public View retry(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.retry(auth.actor(token), id);
    }

    @GetMapping("/analysis-tasks/{id}/report")
    public ResponseEntity<Report> report(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(service.report(auth.actor(token), id));
    }

    @GetMapping("/analysis-tasks/{id}/download")
    public ResponseEntity<byte[]> download(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Type", "text/csv; charset=UTF-8")
                .header("Content-Disposition", "attachment; filename=travel-report.csv")
                .body(service.csv(auth.actor(token), id));
    }
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** 本人规划任务入口。SSE 只读取持久化事件，断开订阅不会创建、重试或取消后台任务。 */
@RestController
@RequestMapping("/api")
public class AgentRunController {
    private final AuthService auth;
    private final AgentRunService service;
    private final AgentToolRegistry registry;
    private final ObjectMapper json;
    private final Semaphore streams = new Semaphore(32);

    public AgentRunController(
            AuthService auth,
            AgentRunService service,
            AgentToolRegistry registry,
            ObjectMapper json) {
        this.auth = auth;
        this.service = service;
        this.registry = registry;
        this.json = json;
    }

    @PostMapping("/trips/{tripId}/agent-runs")
    @ResponseStatus(HttpStatus.CREATED)
    public RunView start(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId,
            @Valid @RequestBody StartInput input) {
        return service.start(auth.actor(token), tripId, input);
    }

    @GetMapping("/trips/{tripId}/agent-runs")
    public List<RunView> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String tripId) {
        return service.list(auth.actor(token), tripId);
    }

    @GetMapping("/agent-runs/{id}")
    public RunView get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.get(auth.actor(token), id);
    }

    @PostMapping("/agent-runs/{id}/cancel")
    public RunView cancel(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.cancel(auth.actor(token), id);
    }

    /** 私有结果仅通过本人认证接口读取；不返回对象路径或预签名链接。 */
    @GetMapping("/agent-runs/{id}/results/{toolName}")
    public org.springframework.http.ResponseEntity<com.fasterxml.jackson.databind.JsonNode> result(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @PathVariable String toolName) {
        return org.springframework.http.ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(service.result(auth.actor(token), id, toolName));
    }

    @PostMapping("/agent-runs/{id}/retry")
    public RunView retry(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.retry(auth.actor(token), id);
    }

    @PostMapping("/agent-runs/{id}/confirm")
    public RunView confirm(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return service.confirm(auth.actor(token), id);
    }

    @GetMapping("/agent-tools")
    public List<AgentToolRegistry.ToolDefinition> definitions(
            @RequestHeader(value = "Authorization", required = false) String token) {
        TripService.role(auth.actor(token), cn.travelcopilot.Models.Role.EMPLOYEE);
        return registry.definitions();
    }

    /** after 与 Last-Event-ID 均为已接收序号；Header 优先。每连接最多 20 秒、全局最多 32 个连接。 */
    @GetMapping(value = "/agent-runs/{id}/events", produces = "text/event-stream")
    public void events(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(defaultValue = "0") int after,
            @PathVariable String id,
            HttpServletResponse response)
            throws IOException {
        Actor actor = auth.actor(token);
        int cursor = parseCursor(lastEventId, after);
        service.events(actor, id, cursor);
        require(streams.tryAcquire(), 429, "STREAM_LIMIT", "进度连接数已满，请稍后重连");
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        long endNanos = System.nanoTime() + 20_000_000_000L;
        try {
            do {
                // 每批重新验证令牌和资源权限，注销后不继续发送后续事件。
                actor = auth.actor(token);
                RunView run = service.get(actor, id);
                for (RunEvent event : service.events(actor, id, cursor)) {
                    response.getWriter()
                            .write(
                                    "id: "
                                            + event.sequence()
                                            + "\nevent: run\ndata: "
                                            + json.writeValueAsString(event)
                                            + "\n\n");
                    cursor = event.sequence();
                }
                response.getWriter().write(": heartbeat\n\n");
                response.getWriter().flush();
                if (run.status() != RunStatus.QUEUED && run.status() != RunStatus.RUNNING) break;
                Thread.sleep(250);
            } while (System.nanoTime() < endNanos);
        } catch (BusinessException ex) {
            response.getWriter()
                    .write(
                            "event: error\ndata: "
                                    + json.writeValueAsString(
                                            Map.of(
                                                    "code",
                                                    ex.code,
                                                    "message",
                                                    ex.getMessage(),
                                                    "status",
                                                    ex.status))
                                    + "\n\n");
            response.getWriter().flush();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            streams.release();
        }
    }

    private int parseCursor(String lastEventId, int after) {
        if (lastEventId == null) return after;
        require(lastEventId.matches("[0-9]{1,6}"), 400, "INVALID_CURSOR", "事件游标格式不正确");
        return Integer.parseInt(lastEventId);
    }
}

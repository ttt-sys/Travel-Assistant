package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

/** 本人会话入口。SSE发送真实处理阶段与已校验结果，不伪装成模型逐token输出。 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {
    private static final Logger LOG = LoggerFactory.getLogger(ConversationController.class);
    private final AuthService auth;
    private final ConversationService conversations;
    private final ObjectMapper json;

    public ConversationController(
            AuthService auth, ConversationService conversations, ObjectMapper json) {
        this.auth = auth;
        this.conversations = conversations;
        this.json = json;
    }

    @GetMapping
    public List<Summary> list(
            @RequestHeader(value = "Authorization", required = false) String token,
            @RequestParam(defaultValue = "0") int page) {
        return conversations.list(auth.actor(token), page);
    }

    @PostMapping
    @ResponseStatus(org.springframework.http.HttpStatus.CREATED)
    public Conversation create(
            @RequestHeader(value = "Authorization", required = false) String token) {
        return conversations.create(auth.actor(token));
    }

    @GetMapping("/{id}")
    public Conversation get(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id) {
        return conversations.get(auth.actor(token), id);
    }

    @PutMapping("/{id}/draft")
    public Conversation edit(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody DraftInput input) {
        return conversations.edit(auth.actor(token), id, input);
    }

    @PostMapping("/{id}/confirm")
    public Trip confirm(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody VersionInput input) {
        return conversations.confirm(auth.actor(token), id, input.version());
    }

    @PostMapping("/{id}/messages")
    public Conversation message(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody MessageInput input) {
        return conversations.message(auth.actor(token), id, input, progress -> {});
    }

    /** 鉴权/DTO错误在开始流前返回HTTP错误；开始后失败使用error事件，只有done事件代表已落库。 */
    @PostMapping(value = "/{id}/messages/stream", produces = "text/event-stream")
    public void stream(
            @RequestHeader(value = "Authorization", required = false) String token,
            @PathVariable String id,
            @Valid @RequestBody MessageInput input,
            HttpServletResponse response)
            throws IOException {
        Actor actor = auth.actor(token);
        conversations.get(actor, id);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        try {
            Conversation result =
                    conversations.message(
                            actor,
                            id,
                            input,
                            stage -> send(response, "progress", Map.of("message", stage)));
            send(response, "done", result);
        } catch (UncheckedIOException ex) {
            // 客户端断开可能发生于已提交之后；客户端用同一requestId重试可读取已提交结果。
            throw ex.getCause();
        } catch (BusinessException ex) {
            send(
                    response,
                    "error",
                    Map.of("code", ex.code, "message", ex.getMessage(), "status", ex.status));
        } catch (Exception ex) {
            String trace = RuntimeGovernance.traceId();
            LOG.error(
                    "Conversation stream failure traceId={} type={}",
                    trace,
                    ex.getClass().getSimpleName());
            send(
                    response,
                    "error",
                    Map.of(
                            "code",
                            "INTERNAL_ERROR",
                            "message",
                            "对话处理失败，请刷新确认后重试",
                            "status",
                            500,
                            "traceId",
                            trace));
        }
    }

    private void send(HttpServletResponse response, String event, Object data) {
        try {
            response.getWriter()
                    .write("event: " + event + "\ndata: " + json.writeValueAsString(data) + "\n\n");
            response.getWriter().flush();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}

package cn.travelcopilot.expenseagent;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.servlet.http.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** A2A 0.3.0 JSON-RPC轮询子集。公开AgentCard仅含能力说明；任务接口必须验证服务令牌与委派扩展。 */
@RestController
public class A2aController {
    private final ObjectMapper json;
    private final RemoteTaskRepository repository;
    private final DelegationVerifier verifier;
    private final String endpoint;

    public A2aController(
            ObjectMapper json,
            RemoteTaskRepository repository,
            DelegationVerifier verifier,
            @Value("${agent.public-url}") String endpoint) {
        this.json = json;
        this.repository = repository;
        this.verifier = verifier;
        this.endpoint = endpoint;
    }

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "UP", "service", "expense-agent");
    }

    @GetMapping("/.well-known/agent-card.json")
    public ObjectNode card() {
        ObjectNode card =
                json.createObjectNode()
                        .put("protocolVersion", "0.3.0")
                        .put("name", "行知报销辅助Agent")
                        .put("description", "DEMO费用与凭证元数据核对，仅供人工参考")
                        .put("url", endpoint)
                        .put("preferredTransport", "JSONRPC")
                        .put("version", "1.0.0");
        card.putArray("additionalInterfaces")
                .addObject()
                .put("url", endpoint)
                .put("transport", "JSONRPC");
        card.putObject("capabilities")
                .put("streaming", false)
                .put("pushNotifications", false)
                .put("stateTransitionHistory", false)
                .putArray("extensions")
                .addObject()
                .put("uri", "urn:travel-copilot:delegation:v1")
                .put("required", true)
                .put(
                        "description",
                        "HMAC signed organization/owner/timestamp/request-body headers required");
        card.putObject("securitySchemes")
                .putObject("serviceToken")
                .put("type", "http")
                .put("scheme", "bearer");
        card.putArray("security").addObject().putArray("serviceToken");
        card.putArray("defaultInputModes").add("application/json");
        card.putArray("defaultOutputModes").add("application/json");
        card.putArray("skills")
                .addObject()
                .put("id", "expense.review")
                .put("name", "报销材料核对")
                .put("description", "核对授权费用快照和凭证关联，不执行财务审批")
                .putArray("tags")
                .add("expense")
                .add("DEMO");
        return card;
    }

    /** 整体请求最多32KiB；JSON-RPC错误使用协议错误码，身份失败保持HTTP401。 */
    @PostMapping(value = "/a2a", produces = "application/json")
    public ResponseEntity<ObjectNode> rpc(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(32769);
        if (body.length > 32768)
            return ResponseEntity.status(413).body(error(null, -32600, "Request too large"));
        DelegationVerifier.Principal principal;
        try {
            principal = verifier.verify(request, body, System.currentTimeMillis());
        } catch (SecurityException denied) {
            return ResponseEntity.status(401)
                    .header("WWW-Authenticate", "Bearer")
                    .body(error(null, -32000, "Authentication required"));
        }
        JsonNode id = null;
        try {
            String version = request.getHeader("A2A-Version");
            if (version != null && !"0.3".equals(version))
                throw new RpcFailure(-32004, "Unsupported protocol version");
            JsonNode rpc =
                    json.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(body);
            id = rpc == null ? null : rpc.get("id");
            if (rpc == null
                    || !rpc.isObject()
                    || !"2.0".equals(rpc.path("jsonrpc").asText())
                    || id == null
                    || (!id.isTextual() && !id.isIntegralNumber())
                    || id.toString().length() > 100)
                throw new RpcFailure(-32600, "Invalid JSON-RPC request");
            JsonNode params = rpc.path("params");
            if (!params.isObject()) throw new RpcFailure(-32602, "Invalid method parameters");
            RemoteTaskRepository.Task task =
                    switch (rpc.path("method").asText()) {
                        case "message/send" -> submit(principal, params);
                        case "tasks/get" -> repository.get(principal, taskId(params));
                        case "tasks/cancel" -> repository.cancel(principal, taskId(params));
                        default -> throw new RpcFailure(-32601, "Method not found");
                    };
            ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", id);
            response.set("result", taskView(task));
            return ResponseEntity.ok().header("Cache-Control", "no-store").body(response);
        } catch (RpcFailure failure) {
            return ResponseEntity.ok(error(id, failure.code, failure.getMessage()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            return ResponseEntity.ok(error(id, -32700, "Invalid JSON payload"));
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass()).error("A2A request failed", failure);
            return ResponseEntity.ok(error(id, -32603, "Internal server error"));
        }
    }

    private RemoteTaskRepository.Task submit(
            DelegationVerifier.Principal principal, JsonNode params) {
        JsonNode message = params.path("message");
        if (params.path("configuration").hasNonNull("pushNotificationConfig"))
            throw new RpcFailure(-32003, "Push Notification is not supported");
        if (params.path("configuration").path("blocking").asBoolean(false))
            throw new RpcFailure(-32004, "Only nonblocking messages are supported");
        JsonNode modes = params.path("configuration").path("acceptedOutputModes");
        if (!modes.isMissingNode()
                && (!modes.isArray()
                        || java.util.stream.StreamSupport.stream(modes.spliterator(), false)
                                .noneMatch(mode -> "application/json".equals(mode.asText()))))
            throw new RpcFailure(-32005, "Only application/json output is supported");
        if (message.hasNonNull("taskId") || message.hasNonNull("contextId"))
            throw new RpcFailure(-32004, "Task continuation is not supported");
        if (!"user".equals(message.path("role").asText())
                || !ExpenseAnalysis.isUuid(message.path("messageId").asText())
                || !message.path("parts").isArray()
                || message.path("parts").size() != 1)
            throw new RpcFailure(-32602, "Invalid message");
        JsonNode part = message.path("parts").get(0);
        if (!"data".equals(part.path("kind").asText()))
            throw new RpcFailure(-32005, "Only structured expense input is supported");
        ExpenseAnalysis.Input input;
        try {
            input = json.treeToValue(part.path("data"), ExpenseAnalysis.Input.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new RpcFailure(-32602, "Invalid expense data");
        }
        ExpenseAnalysis.validate(input);
        return repository.create(principal, message.path("messageId").asText(), input);
    }

    private String taskId(JsonNode params) {
        if (!ExpenseAnalysis.isUuid(params.path("id").asText()))
            throw new RpcFailure(-32602, "Invalid task id");
        return params.path("id").asText();
    }

    private ObjectNode taskView(RemoteTaskRepository.Task task) {
        ObjectNode result =
                json.createObjectNode()
                        .put("kind", "task")
                        .put("id", task.id())
                        .put("contextId", task.contextId());
        result.putObject("status")
                .put("state", task.state())
                .put("timestamp", Instant.ofEpochMilli(task.updatedAtMs()).toString());
        if (task.resultJson() != null) {
            var artifact =
                    result.putArray("artifacts")
                            .addObject()
                            .put("artifactId", task.id())
                            .put("name", "expense-review.json");
            artifact.putArray("parts")
                    .addObject()
                    .put("kind", "file")
                    .putObject("file")
                    .put("name", "expense-review.json")
                    .put("mimeType", "application/json")
                    .put(
                            "bytes",
                            Base64.getEncoder()
                                    .encodeToString(
                                            task.resultJson().getBytes(StandardCharsets.UTF_8)));
        }
        return result;
    }

    private ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode result = json.createObjectNode().put("jsonrpc", "2.0");
        result.set("id", id);
        result.putObject("error").put("code", code).put("message", message);
        return result;
    }
}

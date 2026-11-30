package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PreDestroy;

import okhttp3.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Duration;
import java.util.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 固定loopback端点的A2A 0.3.0客户端；不跟随AgentCard中的外部地址，不执行远程说明中的指令。 */
@Component
public class A2aExpenseClient {
    private final ObjectMapper json;
    private final String baseUrl;
    private final String token;
    private final String signingKey;
    private final OkHttpClient http =
            new OkHttpClient.Builder()
                    // 本机低频协作不保留空闲连接，避免服务重启/空闲断开后复用旧socket；不自动重放请求。
                    .connectionPool(new ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
                    .connectTimeout(Duration.ofMillis(500))
                    .callTimeout(Duration.ofSeconds(3))
                    .readTimeout(Duration.ofSeconds(3))
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .build();

    public A2aExpenseClient(
            ObjectMapper json,
            @Value("${travel.a2a.url:http://127.0.0.1:8101}") String baseUrl,
            @Value("${travel.a2a.token:}") String token,
            @Value("${travel.a2a.signing-key:}") String signingKey) {
        var uri = java.net.URI.create(baseUrl);
        require(
                "http".equals(uri.getScheme())
                        && "127.0.0.1".equals(uri.getHost())
                        && uri.getPort() > 0
                        && uri.getRawPath().isEmpty()
                        && uri.getUserInfo() == null
                        && uri.getQuery() == null
                        && uri.getFragment() == null,
                500,
                "A2A_CONFIGURATION",
                "A2A仅支持配置的本机端点");
        this.json = json;
        this.baseUrl = baseUrl;
        this.token = token;
        this.signingKey = signingKey;
    }

    public boolean configured() {
        return token.length() >= 32 && signingKey.length() >= 32;
    }

    /** 能力发现必须匹配协议、地址、JSON-RPC和已知Skill，不因远端卡片扩大权限。 */
    public JsonNode discover() {
        requireConfigured();
        JsonNode card =
                exchange(
                        new Request.Builder()
                                .url(baseUrl + "/.well-known/agent-card.json")
                                .get()
                                .build());
        require(
                "0.3.0".equals(card.path("protocolVersion").asText())
                        && "JSONRPC".equals(card.path("preferredTransport").asText())
                        && (baseUrl + "/a2a").equals(card.path("url").asText())
                        && card.path("skills").isArray()
                        && card.path("skills").size() == 1
                        && "expense.review".equals(card.path("skills").get(0).path("id").asText())
                        && "bearer"
                                .equals(
                                        card.path("securitySchemes")
                                                .path("serviceToken")
                                                .path("scheme")
                                                .asText()),
                502,
                "A2A_PROTOCOL",
                "远程Agent能力描述不匹配");
        return card;
    }

    public RemoteTask send(Scope scope, String messageId, Snapshot snapshot) {
        discover();
        ObjectNode params = json.createObjectNode();
        ObjectNode message =
                params.putObject("message")
                        .put("kind", "message")
                        .put("role", "user")
                        .put("messageId", messageId);
        message.putArray("parts")
                .addObject()
                .put("kind", "data")
                .set("data", json.valueToTree(snapshot));
        params.putObject("configuration")
                .put("blocking", false)
                .putArray("acceptedOutputModes")
                .add("application/json");
        return task(rpc(scope, "message/send", params));
    }

    public RemoteTask get(Scope scope, String id) {
        return task(rpc(scope, "tasks/get", json.createObjectNode().put("id", id)));
    }

    /** 远端终态不能取消；查询原任务判断结果，不创建替代任务。 */
    public RemoteTask cancel(Scope scope, String id) {
        try {
            return task(rpc(scope, "tasks/cancel", json.createObjectNode().put("id", id)));
        } catch (BusinessException failure) {
            if ("A2A_NOT_CANCELABLE".equals(failure.code)) return get(scope, id);
            throw failure;
        }
    }

    private JsonNode rpc(Scope scope, String method, ObjectNode params) {
        requireConfigured();
        String requestId = UUID.randomUUID().toString();
        ObjectNode envelope =
                json.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", requestId)
                        .put("method", method);
        envelope.set("params", params);
        try {
            byte[] body = json.writeValueAsBytes(envelope);
            String timestamp = Long.toString(System.currentTimeMillis());
            String signature =
                    sign(
                            scope.organizationId()
                                    + "\n"
                                    + scope.ownerId()
                                    + "\n"
                                    + timestamp
                                    + "\n"
                                    + hash(body));
            JsonNode response =
                    exchange(
                            new Request.Builder()
                                    .url(baseUrl + "/a2a")
                                    .header("Authorization", "Bearer " + token)
                                    .header("A2A-Version", "0.3")
                                    .header("X-Travel-Organization", scope.organizationId())
                                    .header("X-Travel-Owner", scope.ownerId())
                                    .header("X-Travel-Timestamp", timestamp)
                                    .header("X-Travel-Signature", signature)
                                    .post(
                                            RequestBody.create(
                                                    body, MediaType.get("application/json")))
                                    .build());
            require(
                    "2.0".equals(response.path("jsonrpc").asText())
                            && requestId.equals(response.path("id").asText())
                            && response.has("result") != response.has("error"),
                    502,
                    "A2A_PROTOCOL",
                    "远程响应标识或格式错误");
            if (response.has("error")) {
                String code =
                        switch (response.path("error").path("code").asInt()) {
                            case -32001 -> "A2A_TASK_NOT_FOUND";
                            case -32002 -> "A2A_NOT_CANCELABLE";
                            case -32010 -> "A2A_CAPACITY";
                            default -> "A2A_PROTOCOL";
                        };
                throw new BusinessException(502, code, "远程Agent拒绝请求，请检查任务记录");
            }
            return response.get("result");
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new IllegalStateException("Cannot encode A2A request", failure);
        }
    }

    private JsonNode exchange(Request request) {
        try (Response response = http.newCall(request).execute()) {
            require(response.code() != 401, 503, "A2A_AUTHENTICATION", "远程服务认证失败，请检查本机配置");
            require(
                    response.isSuccessful() && response.body() != null,
                    503,
                    "A2A_UNAVAILABLE",
                    "远程报销服务不可用");
            byte[] bytes = response.body().byteStream().readNBytes(65537);
            require(bytes.length <= 65536, 502, "A2A_PROTOCOL", "远程响应超过64KiB限制");
            JsonNode value =
                    json.reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(bytes);
            require(value != null && value.isObject(), 502, "A2A_PROTOCOL", "远程响应须为JSON对象");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new BusinessException(502, "A2A_PROTOCOL", "远程响应格式错误", failure);
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .warn(
                            "A2A transport failed: {} ({})",
                            failure.getClass().getSimpleName(),
                            request.method());
            throw new BusinessException(503, "A2A_UNAVAILABLE", "无法连接远程报销服务，请恢复服务后重试", failure);
        }
    }

    private RemoteTask task(JsonNode node) {
        require(
                node != null
                        && "task".equals(node.path("kind").asText())
                        && uuid(node.path("id").asText())
                        && uuid(node.path("contextId").asText()),
                502,
                "A2A_PROTOCOL",
                "远程任务标识不正确");
        String state = node.path("status").path("state").asText();
        require(
                Set.of("submitted", "working", "completed", "failed", "canceled", "rejected")
                        .contains(state),
                502,
                "A2A_PROTOCOL",
                "远程任务状态不受支持");
        Result result = null;
        if ("completed".equals(state)) {
            var artifacts = node.path("artifacts");
            require(
                    artifacts.isArray()
                            && artifacts.size() == 1
                            && artifacts.get(0).path("parts").isArray()
                            && artifacts.get(0).path("parts").size() == 1,
                    502,
                    "A2A_PROTOCOL",
                    "远程产物数量不正确");
            JsonNode part = artifacts.get(0).path("parts").get(0);
            JsonNode file = part.path("file");
            require(
                    "file".equals(part.path("kind").asText())
                            && "expense-review.json".equals(file.path("name").asText())
                            && "application/json".equals(file.path("mimeType").asText())
                            && file.path("bytes").isTextual()
                            && !file.has("uri")
                            && file.path("bytes").asText().length() <= 32768,
                    502,
                    "A2A_PROTOCOL",
                    "远程产物类型或大小不正确");
            try {
                result =
                        json.readerFor(Result.class)
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .with(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
                                .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                                .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                                .readValue(Base64.getDecoder().decode(file.path("bytes").asText()));
            } catch (IOException | IllegalArgumentException failure) {
                throw new BusinessException(502, "A2A_PROTOCOL", "远程产物解析失败", failure);
            }
        }
        return new RemoteTask(
                node.path("id").asText(), node.path("contextId").asText(), state, result);
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private boolean uuid(String value) {
        return value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    private void requireConfigured() {
        require(configured(), 503, "A2A_NOT_CONFIGURED", "尚未配置独立报销Agent");
    }

    @PreDestroy
    public void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }
}

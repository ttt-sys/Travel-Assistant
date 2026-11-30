package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PreDestroy;

import okhttp3.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/** MCP 2026-07-28只读工具客户端；固定两个本机服务，支持JSON与有界SSE，不执行服务端指令。 */
@Component
public class McpToolClient {
    static final String PROTOCOL = "2026-07-28";
    private final ObjectMapper json;
    private final Map<String, Endpoint> endpoints;
    private final OkHttpClient http =
            new OkHttpClient.Builder()
                    .connectTimeout(Duration.ofMillis(500))
                    .callTimeout(Duration.ofSeconds(3))
                    .readTimeout(Duration.ofSeconds(3))
                    .retryOnConnectionFailure(false)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build();

    public McpToolClient(
            ObjectMapper json,
            @Value("${travel.mcp.weather-url:http://127.0.0.1:8098/mcp}") String weatherUrl,
            @Value("${travel.mcp.policy-url:http://127.0.0.1:8099/mcp}") String policyUrl,
            @Value("${travel.mcp.weather-token:}") String weatherToken,
            @Value("${travel.mcp.policy-token:}") String policyToken) {
        this.json = json;
        endpoints =
                Map.of(
                        "weather",
                        new Endpoint(weatherUrl, weatherToken, "forecast"),
                        "policy",
                        new Endpoint(policyUrl, policyToken, "search"));
        endpoints
                .values()
                .forEach(
                        endpoint -> {
                            var uri = java.net.URI.create(endpoint.url());
                            require(
                                    "http".equals(uri.getScheme())
                                            && "127.0.0.1".equals(uri.getHost())
                                            && uri.getUserInfo() == null
                                            && "/mcp".equals(uri.getPath())
                                            && uri.getQuery() == null
                                            && uri.getFragment() == null,
                                    500,
                                    "MCP_CONFIGURATION",
                                    "本地MCP适配仅允许固定loopback端点");
                        });
    }

    /** 显式发现服务及工具；拒绝未知或重名工具，不把外部描述作为新的执行权限。 */
    public JsonNode discover(String namespace) {
        Endpoint endpoint = endpoint(namespace);
        JsonNode description = rpc(endpoint, "server/discover", json.createObjectNode());
        require(description.path("capabilities").has("tools"), 502, "MCP_PROTOCOL", "MCP服务未声明工具能力");
        require(
                description.path("supportedVersions").isArray()
                        && java.util.stream.StreamSupport.stream(
                                        description.path("supportedVersions").spliterator(), false)
                                .anyMatch(version -> PROTOCOL.equals(version.asText())),
                502,
                "MCP_PROTOCOL",
                "MCP服务不支持约定协议版本");
        JsonNode listing = rpc(endpoint, "tools/list", json.createObjectNode());
        JsonNode tools = listing.path("tools");
        require(
                tools.isArray()
                        && tools.size() == 1
                        && endpoint.tool().equals(tools.get(0).path("name").asText())
                        && "object".equals(tools.get(0).path("inputSchema").path("type").asText())
                        && !listing.hasNonNull("nextCursor"),
                502,
                "MCP_TOOL_REJECTED",
                "MCP工具发现与允许清单不一致");
        return tools.get(0).deepCopy();
    }

    /** 每次调用先发现并校验工具。调用只支持固定命名空间，返回结构由业务适配层再次校验。 */
    public JsonNode call(String namespace, String tool, ObjectNode arguments) {
        Endpoint endpoint = endpoint(namespace);
        require(endpoint.tool().equals(tool), 422, "TOOL_NOT_ALLOWED", "MCP工具不在允许清单内");
        discover(namespace);
        ObjectNode params = json.createObjectNode().put("name", tool);
        params.set("arguments", arguments);
        JsonNode result = rpc(endpoint, "tools/call", params);
        require(!result.path("isError").asBoolean(false), 502, "MCP_TOOL_FAILED", "MCP工具执行失败");
        require(
                result.path("structuredContent").isObject(),
                502,
                "MCP_RESULT_INVALID",
                "MCP缺少结构化结果");
        return result.get("structuredContent");
    }

    private Endpoint endpoint(String namespace) {
        Endpoint endpoint = endpoints.get(namespace);
        require(endpoint != null, 422, "TOOL_NOT_ALLOWED", "MCP命名空间不在允许清单内");
        require(endpoint.token().length() >= 32, 503, "MCP_NOT_CONFIGURED", "MCP服务尚未配置本机认证");
        return endpoint;
    }

    private JsonNode rpc(Endpoint endpoint, String method, ObjectNode params) {
        String id = UUID.randomUUID().toString();
        ObjectNode metadata = params.putObject("_meta");
        metadata.put("io.modelcontextprotocol/protocolVersion", PROTOCOL);
        metadata.putObject("io.modelcontextprotocol/clientInfo")
                .put("name", "travel-copilot")
                .put("version", "0.1.0");
        metadata.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode payload =
                json.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
        payload.set("params", params);
        Request.Builder builder =
                new Request.Builder()
                        .url(endpoint.url())
                        .header("Authorization", "Bearer " + endpoint.token())
                        .header("Accept", "application/json, text/event-stream")
                        .header("MCP-Protocol-Version", PROTOCOL)
                        .header("Mcp-Method", method)
                        .post(
                                RequestBody.create(
                                        payload.toString(),
                                        MediaType.get("application/json; charset=utf-8")));
        if (params.has("name")) builder.header("Mcp-Name", params.path("name").asText());
        try (Response response = http.newCall(builder.build()).execute()) {
            require(response.code() == 200, 503, "MCP_UNAVAILABLE", "MCP服务不可用或认证失败");
            require(response.body() != null, 502, "MCP_PROTOCOL", "MCP返回空响应");
            byte[] bytes = response.body().byteStream().readNBytes(262145);
            require(bytes.length <= 262144, 502, "MCP_RESULT_INVALID", "MCP响应超过256KiB限制");
            String contentType = response.header("Content-Type", "");
            JsonNode message;
            if (contentType.startsWith("application/json")) message = json.readTree(bytes);
            else if (contentType.startsWith("text/event-stream"))
                message = decodeEvents(new String(bytes, StandardCharsets.UTF_8), id);
            else throw new BusinessException(502, "MCP_PROTOCOL", "MCP响应类型不受支持");
            require(
                    message != null
                            && "2.0".equals(message.path("jsonrpc").asText())
                            && id.equals(message.path("id").asText())
                            && message.has("result")
                            && !message.has("error")
                            && message.get("result").isObject(),
                    502,
                    "MCP_PROTOCOL",
                    "MCP响应标识或结果不合法");
            return message.get("result");
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            throw new BusinessException(502, "MCP_PROTOCOL", "MCP响应不是有效JSON", failure);
        } catch (IOException failure) {
            throw new BusinessException(503, "MCP_UNAVAILABLE", "MCP连接失败或响应超时", failure);
        }
    }

    private JsonNode decodeEvents(String stream, String id) throws IOException {
        JsonNode result = null;
        for (String frame : stream.replace("\r\n", "\n").split("\n\n")) {
            String data =
                    frame.lines()
                            .filter(line -> line.startsWith("data:"))
                            .map(line -> line.substring(5).stripLeading())
                            .collect(java.util.stream.Collectors.joining("\n"));
            if (data.isBlank()) continue;
            JsonNode message = json.readTree(data);
            if (message.has("id")) {
                require(
                        result == null && id.equals(message.path("id").asText()),
                        502,
                        "MCP_PROTOCOL",
                        "MCP流包含重复或不匹配响应");
                result = message;
            } else
                require(
                        message.path("method").asText().startsWith("notifications/"),
                        502,
                        "MCP_PROTOCOL",
                        "MCP流包含不支持的消息");
        }
        require(
                stream.replace("\r\n", "\n").endsWith("\n\n") && result != null,
                502,
                "MCP_PROTOCOL",
                "MCP流未完整结束");
        return result;
    }

    @PreDestroy
    void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }

    private record Endpoint(String url, String token, String tool) {}
}

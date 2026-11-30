package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** 本机HTTP边界测试：服务结果不可直接成为执行权限，协议失败和超时必须显式失败。 */
class McpToolClientTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private java.util.concurrent.ExecutorService executor;
    private McpToolClient client;
    private volatile String scenario = "normal";
    private volatile boolean headersValid = true;
    private static final String TOKEN = "test-token-only-not-a-secret-0123456789";

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext(
                "/mcp",
                exchange -> {
                    requests.incrementAndGet();
                    JsonNode request = json.readTree(exchange.getRequestBody());
                    String method = request.path("method").asText();
                    headersValid &=
                            ("Bearer " + TOKEN)
                                            .equals(
                                                    exchange.getRequestHeaders()
                                                            .getFirst("Authorization"))
                                    && McpToolClient.PROTOCOL.equals(
                                            exchange.getRequestHeaders()
                                                    .getFirst("MCP-Protocol-Version"))
                                    && method.equals(
                                            exchange.getRequestHeaders().getFirst("Mcp-Method"));
                    ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
                    response.set("id", request.get("id"));
                    ObjectNode result = response.putObject("result");
                    if (method.equals("server/discover")) {
                        result.putObject("capabilities").putObject("tools");
                        result.putArray("supportedVersions")
                                .add(
                                        scenario.equals("version")
                                                ? "2025-11-25"
                                                : McpToolClient.PROTOCOL);
                    } else if (method.equals("tools/list")) {
                        var tools = result.putArray("tools");
                        tools.addObject()
                                .put(
                                        "name",
                                        scenario.equals("unknown") ? "execute_shell" : "forecast")
                                .putObject("inputSchema")
                                .put("type", "object");
                        if (scenario.equals("duplicate")) tools.add(tools.get(0).deepCopy());
                    } else {
                        result.putObject("structuredContent").put("mode", "DEMO");
                        if (scenario.equals("tool-error")) result.put("isError", true);
                        if (scenario.equals("missing-result")) result.remove("structuredContent");
                    }
                    if (scenario.equals("wrong-id")) response.put("id", "different");
                    String body = response.toString();
                    String type = "application/json";
                    if (scenario.equals("malformed")) body = "{";
                    if (scenario.equals("oversize")) body = " ".repeat(262145);
                    if (scenario.startsWith("sse")) {
                        type = "text/event-stream";
                        body =
                                "data:"
                                    + " {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}\n\n"
                                    + "data: "
                                        + body
                                        + "\n\n";
                        if (scenario.equals("sse-duplicate")) body += "data: " + response + "\n\n";
                        if (scenario.equals("sse-incomplete")) body = body.stripTrailing();
                    }
                    if (scenario.equals("timeout")) {
                        try {
                            Thread.sleep(4000);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", type);
                    try {
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    } catch (java.io.IOException disconnected) {
                        if (!scenario.equals("timeout")) throw disconnected;
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        client = new McpToolClient(json, url, url, TOKEN, TOKEN);
    }

    @AfterEach
    void stop() {
        client.close();
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void discoversAndCallsWithAuthenticatedProtocolHeaders() {
        assertThat(
                        client.call("weather", "forecast", json.createObjectNode())
                                .path("mode")
                                .asText())
                .isEqualTo("DEMO");
        assertThat(requests).hasValue(3);
        assertThat(headersValid).isTrue();
    }

    @Test
    void rejectsUnknownNamespaceOrToolBeforeNetwork() {
        rejects(() -> client.discover("../../private"), "TOOL_NOT_ALLOWED");
        rejects(
                () -> client.call("weather", "execute_shell", json.createObjectNode()),
                "TOOL_NOT_ALLOWED");
        assertThat(requests).hasValue(0);
    }

    @Test
    void rejectsUnexpectedAndDuplicateTools() {
        for (String invalid : new String[] {"unknown", "duplicate"}) {
            scenario = invalid;
            rejects(() -> client.discover("weather"), "MCP_TOOL_REJECTED");
        }
    }

    @Test
    void rejectsWrongIdsInvalidJsonAndProtocolVersions() {
        for (String invalid : new String[] {"wrong-id", "malformed", "version"}) {
            scenario = invalid;
            rejects(() -> client.discover("weather"), "MCP_PROTOCOL");
        }
    }

    @Test
    void rejectsOversizeAndFailedToolResults() {
        scenario = "oversize";
        rejects(() -> client.discover("weather"), "MCP_RESULT_INVALID");
        scenario = "tool-error";
        rejects(
                () -> client.call("weather", "forecast", json.createObjectNode()),
                "MCP_TOOL_FAILED");
        scenario = "missing-result";
        rejects(
                () -> client.call("weather", "forecast", json.createObjectNode()),
                "MCP_RESULT_INVALID");
    }

    @Test
    void readsCompleteSseButRejectsDuplicateOrIncompleteFrames() {
        scenario = "sse";
        assertThat(client.discover("weather").path("name").asText()).isEqualTo("forecast");
        for (String invalid : new String[] {"sse-duplicate", "sse-incomplete"}) {
            scenario = invalid;
            rejects(() -> client.discover("weather"), "MCP_PROTOCOL");
        }
    }

    @Test
    void timeoutFailsWithoutAutomaticRetry() {
        scenario = "timeout";
        rejects(() -> client.discover("weather"), "MCP_UNAVAILABLE");
        assertThat(requests).hasValue(1);
    }

    private void rejects(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo(code));
    }
}

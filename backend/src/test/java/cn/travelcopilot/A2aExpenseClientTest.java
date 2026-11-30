package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;

import org.junit.jupiter.api.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 使用真实本机HTTP服务器验证客户端边界，伪造回执不会被当成成功结果。 */
class A2aExpenseClientTest {
    final ObjectMapper json = new ObjectMapper();
    final String token = "a".repeat(32), key = "b".repeat(32);
    final Scope scope = new Scope("org-demo", UUID.randomUUID().toString());
    final Snapshot snapshot =
            new Snapshot(UUID.randomUUID().toString(), 0, false, 10000, List.of(), List.of());
    HttpServer server;
    A2aExpenseClient client;
    String base;
    ObjectNode responseTask;
    String responseBody;
    boolean wrongId;
    Integer errorCode;
    final AtomicReference<Throwable> serverFailure = new AtomicReference<>();

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new A2aExpenseClient(json, base, token, key);
        responseTask =
                json.createObjectNode()
                        .put("kind", "task")
                        .put("id", UUID.randomUUID().toString())
                        .put("contextId", UUID.randomUUID().toString());
        responseTask.putObject("status").put("state", "submitted");
        server.createContext(
                "/.well-known/agent-card.json",
                exchange -> {
                    var card =
                            json.createObjectNode()
                                    .put("protocolVersion", "0.3.0")
                                    .put("preferredTransport", "JSONRPC")
                                    .put("url", base + "/a2a");
                    card.putArray("skills").addObject().put("id", "expense.review");
                    card.putObject("securitySchemes")
                            .putObject("serviceToken")
                            .put("scheme", "bearer");
                    write(exchange, json.writeValueAsBytes(card));
                });
        server.createContext(
                "/a2a",
                exchange -> {
                    try {
                        byte[] bytes = exchange.getRequestBody().readAllBytes();
                        assertThat(exchange.getRequestHeaders().getFirst("Authorization"))
                                .isEqualTo("Bearer " + token);
                        String org = exchange.getRequestHeaders().getFirst("X-Travel-Organization");
                        String owner = exchange.getRequestHeaders().getFirst("X-Travel-Owner");
                        assertThat(org).isEqualTo(scope.organizationId());
                        assertThat(owner).isEqualTo(scope.ownerId());
                        String timestamp =
                                exchange.getRequestHeaders().getFirst("X-Travel-Timestamp");
                        var mac = Mac.getInstance("HmacSHA256");
                        mac.init(
                                new SecretKeySpec(
                                        key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                        String expected =
                                HexFormat.of()
                                        .formatHex(
                                                mac.doFinal(
                                                        (org
                                                                        + "\n"
                                                                        + owner
                                                                        + "\n"
                                                                        + timestamp
                                                                        + "\n"
                                                                        + A2aExpenseClient.hash(
                                                                                bytes))
                                                                .getBytes(StandardCharsets.UTF_8)));
                        assertThat(exchange.getRequestHeaders().getFirst("X-Travel-Signature"))
                                .isEqualTo(expected);
                        var request = json.readTree(bytes);
                        ObjectNode result = json.createObjectNode().put("jsonrpc", "2.0");
                        result.set(
                                "id",
                                wrongId
                                        ? json.getNodeFactory().textNode("wrong")
                                        : request.get("id"));
                        if (errorCode == null) result.set("result", responseTask);
                        else
                            result.putObject("error")
                                    .put("code", errorCode)
                                    .put("message", "remote error");
                        write(
                                exchange,
                                responseBody == null
                                        ? json.writeValueAsBytes(result)
                                        : responseBody.getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable failure) {
                        serverFailure.set(failure);
                        exchange.close();
                    }
                });
        server.start();
    }

    void write(HttpExchange exchange, byte[] bytes) throws java.io.IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterEach
    void cleanup() {
        client.close();
        server.stop(0);
        assertThat(serverFailure.get()).isNull();
    }

    void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class, error -> assertThat(error.code).isEqualTo(code));
    }

    @Test
    void discoversAndSignsExactRequestBody() {
        assertThat(client.send(scope, UUID.randomUUID().toString(), snapshot).state())
                .isEqualTo("submitted");
    }

    @Test
    void rejectsWrongEnvelopeId() {
        wrongId = true;
        assertCode(() -> client.get(scope, UUID.randomUUID().toString()), "A2A_PROTOCOL");
    }

    @Test
    void rejectsEmptyMalformedAndOversizedResponses() {
        for (String value : List.of(" ", "{} {}", "x".repeat(65537))) {
            responseBody = value;
            assertCode(() -> client.get(scope, UUID.randomUUID().toString()), "A2A_PROTOCOL");
        }
    }

    @Test
    void readsBoundedInlineArtifactAndRejectsExternalFileUri() throws Exception {
        responseTask.putObject("status").put("state", "completed");
        var file =
                responseTask
                        .putArray("artifacts")
                        .addObject()
                        .putArray("parts")
                        .addObject()
                        .put("kind", "file")
                        .putObject("file")
                        .put("name", "expense-review.json")
                        .put("mimeType", "application/json");
        file.put(
                "bytes",
                Base64.getEncoder()
                        .encodeToString(
                                json.writeValueAsBytes(
                                        new Result(snapshot.tripId(), 0, 0, 0, List.of()))));
        assertThat(client.get(scope, UUID.randomUUID().toString()).result().tripId())
                .isEqualTo(snapshot.tripId());
        file.put("uri", "http://127.0.0.1/secret");
        assertCode(() -> client.get(scope, UUID.randomUUID().toString()), "A2A_PROTOCOL");
    }

    @Test
    void cardCannotRedirectClientToAnotherHost() {
        base = "http://example.invalid";
        assertCode(client::discover, "A2A_PROTOCOL");
    }

    @Test
    void rejectsUntrustedEndpointConfiguration() {
        for (String url :
                List.of(
                        "http://example.invalid:8101",
                        "http://127.0.0.1:8101/path",
                        "http://user@127.0.0.1:8101",
                        "http://127.0.0.1:8101?x=1"))
            assertCode(() -> new A2aExpenseClient(json, url, token, key), "A2A_CONFIGURATION");
    }

    @Test
    void remoteErrorsHaveExplicitFailureCodes() {
        errorCode = -32001;
        assertCode(() -> client.get(scope, UUID.randomUUID().toString()), "A2A_TASK_NOT_FOUND");
        errorCode = -32010;
        assertCode(() -> client.get(scope, UUID.randomUUID().toString()), "A2A_CAPACITY");
    }
}

package cn.travelcopilot.expenseagent;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** 真HTTP控制器和独立H2库的协议契约；调度手动推进，便于断言取消与租约边界。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=jdbc:h2:mem:a2a-test;DB_CLOSE_DELAY=-1",
            "agent.token=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "agent.signing-key=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            "agent.worker-enabled=false"
        })
@AutoConfigureMockMvc
class A2aProtocolTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RemoteTaskRepository repository;
    @Autowired JdbcTemplate jdbc;
    final String owner = UUID.randomUUID().toString();
    final DelegationVerifier.Principal principal =
            new DelegationVerifier.Principal("org-demo", owner);
    final String key = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM remote_expense_task");
    }

    ExpenseAnalysis.Input input() {
        return new ExpenseAnalysis.Input(
                UUID.randomUUID().toString(), 2, false, 10000, List.of(), List.of());
    }

    ObjectNode send(String id, ExpenseAnalysis.Input input) {
        ObjectNode params = json.createObjectNode();
        var message =
                params.putObject("message")
                        .put("kind", "message")
                        .put("role", "user")
                        .put("messageId", id);
        message.putArray("parts")
                .addObject()
                .put("kind", "data")
                .set("data", json.valueToTree(input));
        return params;
    }

    String body(String method, JsonNode params) throws Exception {
        var request =
                json.createObjectNode()
                        .put("jsonrpc", "2.0")
                        .put("id", "test-1")
                        .put("method", method);
        request.set("params", params);
        return json.writeValueAsString(request);
    }

    MockHttpServletRequestBuilder signed(String body, String org, String owner, long now)
            throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String signature =
                DelegationVerifier.sign(
                        key,
                        org + "\n" + owner + "\n" + now + "\n" + DelegationVerifier.sha256(bytes));
        return post("/a2a")
                .contentType("application/json")
                .content(bytes)
                .header("Authorization", "Bearer aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .header("X-Travel-Organization", org)
                .header("X-Travel-Owner", owner)
                .header("X-Travel-Timestamp", now)
                .header("X-Travel-Signature", signature);
    }

    JsonNode rpc(String method, JsonNode params) throws Exception {
        var response =
                mvc.perform(
                                signed(
                                        body(method, params),
                                        principal.organizationId(),
                                        owner,
                                        System.currentTimeMillis()))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return json.readTree(response.getContentAsByteArray());
    }

    @Test
    void discoveryDeclaresOnlyImplementedCapabilities() throws Exception {
        var card =
                json.readTree(
                        mvc.perform(get("/.well-known/agent-card.json"))
                                .andReturn()
                                .getResponse()
                                .getContentAsByteArray());
        assertThat(card.path("protocolVersion").asText()).isEqualTo("0.3.0");
        assertThat(card.path("capabilities").path("streaming").asBoolean()).isFalse();
        assertThat(card.path("capabilities").path("extensions").get(0).path("required").asBoolean())
                .isTrue();
    }

    @Test
    void sendPollArtifactReplayAndCancelTerminal() throws Exception {
        var message = send(UUID.randomUUID().toString(), input());
        var first = rpc("message/send", message).path("result");
        assertThat(first.path("status").path("state").asText()).isEqualTo("submitted");
        var claimed = repository.claim(System.currentTimeMillis());
        repository.complete(
                claimed,
                ExpenseAnalysis.analyze(
                        json.readValue(claimed.inputJson(), ExpenseAnalysis.Input.class)));
        var task = rpc("tasks/get", json.createObjectNode().put("id", claimed.id())).path("result");
        assertThat(task.path("status").path("state").asText()).isEqualTo("completed");
        var result =
                json.readTree(
                        Base64.getDecoder()
                                .decode(
                                        task.path("artifacts")
                                                .get(0)
                                                .path("parts")
                                                .get(0)
                                                .path("file")
                                                .path("bytes")
                                                .asText()));
        assertThat(result.path("findings").size()).isEqualTo(2);
        assertThat(rpc("message/send", message).path("result").path("id").asText())
                .isEqualTo(claimed.id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM remote_expense_task", Integer.class))
                .isEqualTo(1);
        assertThat(
                        rpc("tasks/cancel", json.createObjectNode().put("id", claimed.id()))
                                .path("error")
                                .path("code")
                                .asInt())
                .isEqualTo(-32002);
    }

    @Test
    void sameMessageWithDifferentPayloadConflictsAndConcurrentReplayIsUnique() throws Exception {
        var snapshot = input();
        String messageId = UUID.randomUUID().toString();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Callable<String>>();
            for (int i = 0; i < 8; i++)
                jobs.add(() -> repository.create(principal, messageId, snapshot).id());
            Set<String> ids = new HashSet<>();
            for (var future : executor.invokeAll(jobs)) ids.add(future.get());
            assertThat(ids).hasSize(1);
        }
        assertThat(rpc("message/send", send(messageId, input())).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void authenticationRejectsForgedScopeTamperingAndExpiredSignature() throws Exception {
        String body = body("message/send", send(UUID.randomUUID().toString(), input()));
        assertThat(mvc.perform(post("/a2a").content(body)).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        assertThat(
                        mvc.perform(
                                        signed(
                                                body,
                                                "org-demo",
                                                owner,
                                                System.currentTimeMillis() - 120000))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(401);
        assertThat(
                        mvc.perform(
                                        signed(body, "org-demo", owner, System.currentTimeMillis())
                                                .content(body + " "))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(401);
        assertThat(
                        mvc.perform(
                                        signed(body, "org-demo", owner, System.currentTimeMillis())
                                                .with(
                                                        request -> {
                                                            request.removeHeader(
                                                                    "X-Travel-Signature");
                                                            request.addHeader(
                                                                    "X-Travel-Signature", "bad");
                                                            return request;
                                                        }))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(401);
    }

    @Test
    void taskScopeCannotBeChangedByAuthenticatedCaller() throws Exception {
        var task = repository.create(principal, UUID.randomUUID().toString(), input());
        for (String[] scope :
                List.of(
                        new String[] {"org-partner", owner},
                        new String[] {"org-demo", UUID.randomUUID().toString()})) {
            for (String method : List.of("tasks/get", "tasks/cancel")) {
                String body = body(method, json.createObjectNode().put("id", task.id()));
                var response =
                        mvc.perform(signed(body, scope[0], scope[1], System.currentTimeMillis()))
                                .andReturn()
                                .getResponse();
                assertThat(
                                json.readTree(response.getContentAsByteArray())
                                        .path("error")
                                        .path("code")
                                        .asInt())
                        .isEqualTo(-32001);
            }
        }
    }

    @Test
    void cancelFencesLateOutputAndExpiredLeaseRestoresSameTask() {
        var task = repository.create(principal, UUID.randomUUID().toString(), input());
        long now = System.currentTimeMillis();
        var first = repository.claim(now);
        var replacement = repository.claim(now + 31000);
        assertThat(replacement.id()).isEqualTo(task.id());
        repository.complete(first, ExpenseAnalysis.analyze(input()));
        assertThat(repository.get(principal, task.id()).state()).isEqualTo("working");
        repository.cancel(principal, task.id());
        repository.complete(replacement, ExpenseAnalysis.analyze(input()));
        assertThat(repository.get(principal, task.id()).state()).isEqualTo("canceled");
        assertThat(repository.get(principal, task.id()).resultJson()).isNull();
    }

    @Test
    void reconstructedRepositoryReadsPersistedTask() {
        var task = repository.create(principal, UUID.randomUUID().toString(), input());
        assertThat(new RemoteTaskRepository(jdbc, json).get(principal, task.id())).isEqualTo(task);
    }

    @Test
    void invalidAndUnsupportedInputDoesNotQueue() throws Exception {
        var message = send(UUID.randomUUID().toString(), input());
        ((ObjectNode) message.path("message").path("parts").get(0).path("data")).remove("booked");
        assertThat(rpc("message/send", message).path("error").path("code").asInt())
                .isEqualTo(-32602);
        var push = send(UUID.randomUUID().toString(), input());
        push.putObject("configuration").putObject("pushNotificationConfig");
        assertThat(rpc("message/send", push).path("error").path("code").asInt()).isEqualTo(-32003);
        assertThat(
                        rpc("message/stream", json.createObjectNode())
                                .path("error")
                                .path("code")
                                .asInt())
                .isEqualTo(-32601);
        assertThat(
                        mvc.perform(signed("{", "org-demo", owner, System.currentTimeMillis()))
                                .andReturn()
                                .getResponse()
                                .getContentAsString())
                .contains("-32700");
        assertThat(
                        mvc.perform(post("/a2a").content("a".repeat(32769)))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(413);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM remote_expense_task", Integer.class))
                .isZero();
    }

    @Test
    void unsupportedOutputModeDoesNotQueue() throws Exception {
        var message = send(UUID.randomUUID().toString(), input());
        message.putObject("configuration").putArray("acceptedOutputModes").add("text/plain");
        assertThat(rpc("message/send", message).path("error").path("code").asInt())
                .isEqualTo(-32005);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM remote_expense_task", Integer.class))
                .isZero();
    }

    @Test
    void expenseCalculationReportsMissingDuplicateUnusedAndBudgetFindings() {
        String first = "a".repeat(64);
        String second = "b".repeat(64);
        var result =
                ExpenseAnalysis.analyze(
                        new ExpenseAnalysis.Input(
                                UUID.randomUUID().toString(),
                                0,
                                true,
                                100,
                                List.of(
                                        new ExpenseAnalysis.Line("MEAL", 60, first),
                                        new ExpenseAnalysis.Line("MEAL", 60, first)),
                                List.of(second)));
        assertThat(result.totalCents()).isEqualTo(120);
        assertThat(result.findings())
                .extracting(ExpenseAnalysis.Finding::code)
                .containsExactly(
                        "RECEIPT_REQUIRED",
                        "RECEIPT_REQUIRED",
                        "DUPLICATE_RECEIPT",
                        "UNUSED_RECEIPT",
                        "OVER_BUDGET");
        assertThatThrownBy(
                        () ->
                                ExpenseAnalysis.analyze(
                                        new ExpenseAnalysis.Input(
                                                UUID.randomUUID().toString(),
                                                0,
                                                true,
                                                100,
                                                List.of(new ExpenseAnalysis.Line(null, 1, first)),
                                                List.of())))
                .isInstanceOf(RpcFailure.class);
    }
}

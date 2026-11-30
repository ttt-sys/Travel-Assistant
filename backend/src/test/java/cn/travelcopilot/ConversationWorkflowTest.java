package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.*;

/** 在H2及MySQL测试库执行对话→确认→审批→预订→报销，并验证权限、并发、失败回滚和幂等。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:conversation;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO"
        })
@AutoConfigureMockMvc
class ConversationWorkflowTest {
    @Autowired ExecutionHooks hooks;
    @Autowired ModelBudget modelBudget;
    @Autowired ConversationContextCache contextCache;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuthService auth;
    @Autowired ConversationService conversations;
    @Autowired ConversationRepository repository;
    @Autowired DraftPolicy policy;
    @Autowired DemoDraftExtractor demo;
    @Autowired TripService trips;
    @Autowired TransactionTemplate transaction;
    String employee;

    @BeforeEach
    void loginEmployee() throws Exception {
        employee = login("employee", "demo");
    }

    String login(String name, String org) throws Exception {
        return send(
                        post("/api/auth/login"),
                        null,
                        Map.of(
                                "username",
                                name,
                                "password",
                                "Travel@2026",
                                "organizationCode",
                                org),
                        200)
                .path("token")
                .asText();
    }

    JsonNode send(MockHttpServletRequestBuilder request, String token, Object body, int status)
            throws Exception {
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null)
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus())
                .withFailMessage("HTTP %s: %s", response.getStatus(), response.getContentAsString())
                .isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }

    JsonNode create() throws Exception {
        return send(post("/api/conversations"), employee, null, 201);
    }

    JsonNode message(JsonNode current, String text) throws Exception {
        return send(
                post("/api/conversations/" + current.path("id").asText() + "/messages"),
                employee,
                Map.of(
                        "version",
                        current.path("version").asInt(),
                        "requestId",
                        UUID.randomUUID().toString(),
                        "content",
                        text),
                200);
    }

    String fullRequest() {
        return "明天从杭州去上海，出差三天，参加客户项目验收，预算2000元，会议地点在虹桥会议中心";
    }

    JsonNode operation(JsonNode trip, String suffix, Object body, String token) throws Exception {
        return send(post("/api/trips/" + trip.path("id").asText() + suffix), token, body, 200);
    }

    Map<String, Object> version(JsonNode node) {
        return Map.of("version", node.path("version").asInt());
    }

    @Test
    void clarificationModificationConfirmationAndFullWorkflow() throws Exception {
        JsonNode current = message(create(), "明天去上海，出差三天");
        assertThat(current.path("ready").asBoolean()).isFalse();
        String id = current.path("id").asText();
        send(post("/api/conversations/" + id + "/confirm"), employee, version(current), 422);
        current = message(current, "从杭州出发，参加客户项目验收，预算2000元，会议地点在虹桥会议中心");
        assertThat(current.path("ready").asBoolean()).isTrue();
        current = message(current, "预算改为1500元，更便宜一点，上午出发");
        JsonNode reloaded = send(get("/api/conversations/" + id), employee, null, 200);
        assertThat(reloaded.path("turns").size()).isEqualTo(3);
        assertThat(reloaded.path("draft").path("budgetCents").asLong()).isEqualTo(150000);
        send(post("/api/conversations/" + id + "/confirm"), employee, Map.of("version", 1), 409);
        JsonNode trip =
                send(
                        post("/api/conversations/" + id + "/confirm"),
                        employee,
                        version(current),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("DRAFT");
        assertThat(trip.path("plans")).isEmpty();
        assertThat(trip.path("request").path("meetingLocation").asText()).isEqualTo("虹桥会议中心");
        JsonNode duplicate =
                send(
                        post("/api/conversations/" + id + "/confirm"),
                        employee,
                        version(current),
                        200);
        assertThat(duplicate.path("id")).isEqualTo(trip.path("id"));
        send(
                post("/api/conversations/" + id + "/messages"),
                employee,
                Map.of("version", 4, "requestId", "after-confirm", "content", "预算改为1000元"),
                409);
        trip = operation(trip, "/plan", version(trip), employee);
        assertThat(trip.path("plans").size()).isEqualTo(1);
        assertThat(trip.path("plans").get(0).path("offers").get(0).path("detail").asText())
                .contains("09:00");
        trip =
                operation(
                        trip,
                        "/select",
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "planId",
                                trip.path("plans").get(0).path("id").asText()),
                        employee);
        trip = operation(trip, "/submit", version(trip), employee);
        trip =
                operation(
                        trip,
                        "/approval",
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "approved",
                                true,
                                "note",
                                "对话申请核对无误"),
                        login("manager", "demo"));
        trip =
                operation(
                        trip,
                        "/booking",
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "mode",
                                "TIMEOUT_AFTER_SUCCESS"),
                        employee);
        assertThat(trip.path("status").asText()).isEqualTo("BOOKING_UNKNOWN");
        trip = operation(trip, "/booking/reconcile", null, employee);
        trip =
                operation(
                        trip,
                        "/expense",
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "items",
                                List.of(
                                        Map.of(
                                                "category",
                                                "TRANSPORT",
                                                "date",
                                                trip.path("request").path("startDate").asText(),
                                                "receiptNo",
                                                "CHAT-" + UUID.randomUUID(),
                                                "amountCents",
                                                24000,
                                                "description",
                                                "往返高铁费用"))),
                        employee);
        trip =
                operation(
                        trip,
                        "/expense/review",
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "approved",
                                true,
                                "note",
                                "核对通过"),
                        login("finance", "demo"));
        assertThat(trip.path("status").asText()).isEqualTo("COMPLETED");
    }

    @Test
    void manualDraftAndSseArePersistedAndUnknownFieldsRejected() throws Exception {
        JsonNode current = create();
        String id = current.path("id").asText();
        var response =
                mvc.perform(
                                post("/api/conversations/" + id + "/messages/stream")
                                        .header("Authorization", "Bearer " + employee)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(
                                                json.writeValueAsBytes(
                                                        Map.of(
                                                                "version",
                                                                0,
                                                                "requestId",
                                                                "stream",
                                                                "content",
                                                                fullRequest()))))
                        .andReturn()
                        .getResponse();
        assertThat(response.getContentType()).contains("text/event-stream");
        assertThat(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("event: progress", "event: done")
                .doesNotContain("event: error");
        current = send(get("/api/conversations/" + id), employee, null, 200);
        var draft =
                (com.fasterxml.jackson.databind.node.ObjectNode) current.path("draft").deepCopy();
        draft.put("departurePeriod", "AFTERNOON");
        draft.put("meetingLocation", "客户总部");
        current =
                send(
                        put("/api/conversations/" + id + "/draft"),
                        employee,
                        Map.of("version", 1, "draft", draft),
                        200);
        JsonNode trip =
                send(
                        post("/api/conversations/" + id + "/confirm"),
                        employee,
                        version(current),
                        200);
        trip = operation(trip, "/plan", version(trip), employee);
        assertThat(trip.path("plans").get(0).path("offers").get(0).path("detail").asText())
                .contains("14:00");
        draft.put("ownerId", "forged");
        send(
                put("/api/conversations/" + id + "/draft"),
                employee,
                Map.of("version", 2, "draft", draft),
                400);
    }

    @Test
    void messagesAreIdempotentAndRejectChangedContentOrStaleVersions() throws Exception {
        JsonNode current = create();
        String path = "/api/conversations/" + current.path("id").asText();
        var input = Map.of("version", 0, "requestId", "retry-1", "content", fullRequest());
        send(post(path + "/messages"), employee, input, 200);
        JsonNode replay = send(post(path + "/messages"), employee, input, 200);
        assertThat(replay.path("turns").size()).isEqualTo(1);
        assertThat(replay.path("version").asInt()).isEqualTo(1);
        send(
                post(path + "/messages"),
                employee,
                Map.of("version", 0, "requestId", "retry-1", "content", "预算改为1000元"),
                409);
        send(
                post(path + "/messages"),
                employee,
                Map.of("version", 0, "requestId", "new-request", "content", "预算改为1000元"),
                409);
        assertThat(send(get(path), employee, null, 200).path("draft").path("budgetCents").asLong())
                .isEqualTo(200000);
    }

    @Test
    void conversationsCannotCrossOwnersOrganizationsOrRoles() throws Exception {
        JsonNode current = message(create(), fullRequest());
        String path = "/api/conversations/" + current.path("id").asText();
        for (String token : List.of(login("colleague", "demo"), login("employee_b", "partner"))) {
            send(get(path), token, null, 404);
            send(
                    post(path + "/messages"),
                    token,
                    Map.of("version", 1, "requestId", "attack", "content", "预算改为1000元"),
                    404);
            send(
                    put(path + "/draft"),
                    token,
                    Map.of("version", 1, "draft", current.path("draft")),
                    404);
            send(post(path + "/confirm"), token, Map.of("version", 1), 404);
            assertThat(send(get("/api/conversations"), token, null, 200).findValuesAsText("id"))
                    .doesNotContain(current.path("id").asText());
        }
        for (String role : List.of("manager", "finance", "admin")) {
            String token = login(role, "demo");
            send(get(path), token, null, 403);
            send(post("/api/conversations"), token, null, 403);
            send(post(path + "/confirm"), token, Map.of("version", 1), 403);
        }
        send(get(path), null, null, 401);
    }

    @Test
    void simultaneousConfirmCreatesOneApplication() throws Exception {
        JsonNode current = message(create(), fullRequest());
        Actor actor = auth.actor("Bearer " + employee);
        String id = current.path("id").asText();
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Trip> confirm =
                    () -> {
                        gate.await();
                        return conversations.confirm(actor, id, 1);
                    };
            var a = executor.submit(confirm);
            var b = executor.submit(confirm);
            gate.countDown();
            assertThat(a.get(10, TimeUnit.SECONDS).id).isEqualTo(b.get(10, TimeUnit.SECONDS).id);
        }
        assertThat(conversations.get(actor, id).version()).isEqualTo(2);
    }

    @Test
    void simultaneousMessagesCannotOverwriteOneAnother() throws Exception {
        Conversation current = conversations.create(auth.actor("Bearer " + employee));
        Actor actor = auth.actor("Bearer " + employee);
        var gate = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<String> action =
                    () -> {
                        try {
                            conversations.message(
                                    actor,
                                    current.id(),
                                    new MessageInput(
                                            0, UUID.randomUUID().toString(), fullRequest()),
                                    stage -> {
                                        if (stage.contains("校验"))
                                            try {
                                                gate.await(10, TimeUnit.SECONDS);
                                            } catch (Exception ex) {
                                                throw new IllegalStateException(ex);
                                            }
                                    });
                            return "OK";
                        } catch (BusinessException ex) {
                            return ex.code;
                        }
                    };
            var a = executor.submit(action);
            var b = executor.submit(action);
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("OK", "STALE_VERSION");
        }
        assertThat(conversations.get(actor, current.id()).turns()).hasSize(1);
    }

    @Test
    void missingLiveConfigurationLeavesDraftAndHistoryUntouched() {
        Actor actor = auth.actor("Bearer " + employee);
        Conversation current = conversations.create(actor);
        var live =
                new ConversationExtractor(
                        json, demo, policy, "LIVE", "https://example.invalid/v1", "", "", 100);
        try {
            var service =
                    new ConversationService(
                            repository,
                            live,
                            policy,
                            trips,
                            transaction,
                            modelBudget,
                            hooks,
                            contextCache);
            assertThatThrownBy(
                            () ->
                                    service.message(
                                            actor,
                                            current.id(),
                                            new MessageInput(0, "missing-config", fullRequest()),
                                            stage -> {}))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            ex -> assertThat(ex.code).isEqualTo("AI_CONFIG"));
            assertThat(conversations.get(actor, current.id()).version()).isZero();
            assertThat(conversations.get(actor, current.id()).turns()).isEmpty();
        } finally {
            live.close();
        }
    }
}

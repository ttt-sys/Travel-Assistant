package cn.travelcopilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** 通过 HTTP 边界验证任务、授权、事件重放及确认写入；禁用定时器，确定性推进测试库任务。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:agent-run;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false"
        })
@AutoConfigureMockMvc
class AgentRunWorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AgentRunService tasks;
    String employee;

    @BeforeEach
    void loginEmployee() throws Exception {
        employee = login("employee", "demo");
    }

    @Test
    void queriedCandidatesWaitForConfirmationAndWriteOnlyOnce() throws Exception {
        JsonNode trip = createTrip();
        JsonNode run = advanceToWaiting(start(trip));
        assertThat(run.path("mode").asText()).isEqualTo("DEMO");
        assertThat(run.path("plans").size()).isGreaterThan(2);
        assertThat(run.path("completedSteps").asInt()).isEqualTo(5);
        assertThat(run.path("steps").findValuesAsText("toolName"))
                .containsExactlyInAnyOrder(
                        "get_application",
                        "read_policy",
                        "search_transport",
                        "search_hotels",
                        "calculate_budget");
        assertThat(run.path("steps").findValuesAsText("status")).allMatch("SUCCEEDED"::equals);
        for (JsonNode candidate : run.path("plans")) {
            long totalCents = 0;
            for (JsonNode offer : candidate.path("offers")) {
                assertThat(offer.path("totalCents").asLong())
                        .isEqualTo(
                                offer.path("unitCents").asLong() * offer.path("quantity").asInt());
                totalCents += offer.path("totalCents").asLong();
            }
            assertThat(candidate.path("totalCents").asLong()).isEqualTo(totalCents);
        }
        assertThat(reloadTrip(trip).path("plans")).isEmpty();
        assertThat(reloadTrip(trip).path("version")).isEqualTo(trip.path("version"));
        assertThat(action(run, "/confirm").path("status").asText()).isEqualTo("SUCCEEDED");
        JsonNode saved = reloadTrip(trip);
        assertThat(saved.path("plans")).isEqualTo(run.path("plans"));
        assertThat(saved.path("status").asText()).isEqualTo("DRAFT");
        assertThat(saved.path("selectedPlanId").isNull()).isTrue();
        assertThat(saved.path("version").asInt()).isEqualTo(trip.path("version").asInt() + 1);
        assertThat(action(run, "/confirm").path("id")).isEqualTo(run.path("id"));
        assertThat(reloadTrip(trip)).isEqualTo(saved);
        send(post(runPath(run) + "/cancel"), employee, Map.of(), 409);
        send(post(runPath(run) + "/retry"), employee, Map.of(), 409);
    }

    @Test
    void refreshAndConcurrentStartReturnTheSameVersionedTask() throws Exception {
        JsonNode trip = createTrip();
        var gate = new CountDownLatch(1);
        JsonNode first;
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<JsonNode> create =
                    () -> {
                        assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                        return start(trip);
                    };
            var firstAttempt = executor.submit(create);
            var secondAttempt = executor.submit(create);
            gate.countDown();
            first = firstAttempt.get(10, TimeUnit.SECONDS);
            assertThat(first.path("id"))
                    .isEqualTo(secondAttempt.get(10, TimeUnit.SECONDS).path("id"));
        }
        String requestId = UUID.randomUUID().toString();
        assertThat(start(trip, requestId).path("id")).isEqualTo(first.path("id"));
        assertThat(start(trip, requestId).path("id")).isEqualTo(first.path("id"));
        JsonNode history = send(get(tripPath(trip) + "/agent-runs"), employee, null, 200);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).path("id")).isEqualTo(first.path("id"));
        action(first, "/cancel");
        JsonNode edited =
                send(put(tripPath(trip)).param("version", "0"), employee, input(250000), 200);
        send(
                post(tripPath(trip) + "/agent-runs"),
                employee,
                Map.of("version", edited.path("version").asInt(), "requestId", requestId),
                409);
    }

    @Test
    void simultaneousConfirmationDoesNotDuplicateThePlanRevision() throws Exception {
        JsonNode trip = createTrip();
        JsonNode run = advanceToWaiting(start(trip));
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<JsonNode> confirm =
                    () -> {
                        assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                        return action(run, "/confirm");
                    };
            var first = executor.submit(confirm);
            var second = executor.submit(confirm);
            gate.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS).path("status").asText())
                    .isEqualTo("SUCCEEDED");
            assertThat(second.get(10, TimeUnit.SECONDS).path("status").asText())
                    .isEqualTo("SUCCEEDED");
        }
        JsonNode saved = reloadTrip(trip);
        assertThat(saved.path("version").asInt()).isEqualTo(1);
        assertThat(saved.path("events").size()).isEqualTo(trip.path("events").size() + 1);
        assertThat(saved.path("plans")).isEqualTo(run.path("plans"));
    }

    @Test
    void cancelledTaskRetainsCompletedStepsAndCanResumeWithoutRequery() throws Exception {
        JsonNode trip = createTrip();
        JsonNode waiting = advanceToWaiting(start(trip));
        JsonNode cancelled = action(waiting, "/cancel");
        assertThat(cancelled.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(action(cancelled, "/cancel").path("lastEventSequence"))
                .isEqualTo(cancelled.path("lastEventSequence"));
        send(post(runPath(cancelled) + "/confirm"), employee, Map.of(), 409);
        assertThat(reloadTrip(trip).path("plans")).isEmpty();
        JsonNode resumed = advanceToWaiting(action(cancelled, "/retry"));
        assertThat(resumed.path("id")).isEqualTo(waiting.path("id"));
        assertThat(resumed.path("attempt").asInt()).isEqualTo(waiting.path("attempt").asInt() + 1);
        assertThat(resumed.path("steps")).isEqualTo(waiting.path("steps"));
        assertThat(resumed.path("plans")).isEqualTo(waiting.path("plans"));
        assertThat(resumed.path("lastEventSequence").asLong())
                .isGreaterThan(cancelled.path("lastEventSequence").asLong());
        assertThat(action(resumed, "/confirm").path("status").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void retryBudgetStopsRepeatedCancellationFromRunningIndefinitely() throws Exception {
        JsonNode run = start(createTrip());
        for (int attempt = 1; attempt <= 3; attempt++) {
            run = action(run, "/cancel");
            assertThat(run.path("attempt").asInt()).isEqualTo(attempt);
            if (attempt < 3) run = action(run, "/retry");
        }
        send(post(runPath(run) + "/retry"), employee, Map.of(), 409);
        assertThat(send(get(runPath(run)), employee, null, 200).path("status").asText())
                .isEqualTo("CANCELLED");
    }

    @Test
    void persistedEventsReplayExactlyAfterTheCursorAndStayRedacted() throws Exception {
        JsonNode run = advanceToWaiting(start(createTrip()));
        List<JsonNode> allEvents = streamEvents(run, 0);
        long lastSequence = run.path("lastEventSequence").asLong();
        assertThat(allEvents.size()).isEqualTo(lastSequence);
        for (int index = 0; index < allEvents.size(); index++) {
            assertThat(allEvents.get(index).path("sequence").asLong()).isEqualTo(index + 1);
        }
        long cursor = allEvents.get(allEvents.size() / 2).path("sequence").asLong();
        assertThat(streamEvents(run, cursor))
                .isEqualTo(allEvents.subList((int) cursor, allEvents.size()));
        assertThat(streamEvents(run, lastSequence)).isEmpty();
        assertThat(json.writeValueAsString(allEvents))
                .doesNotContain("Travel@2026", "Bearer", employee, "内部合同编号保密", "客户私有会议地址");
        send(get(runPath(run) + "/events").param("after", "-1"), employee, null, 400);
        send(
                get(runPath(run) + "/events").param("after", String.valueOf(lastSequence + 1)),
                employee,
                null,
                400);
        send(get(runPath(run) + "/events").param("after", "not-a-number"), employee, null, 400);
        action(run, "/cancel");
    }

    @Test
    void taskReadsWritesAndStreamsCannotCrossOwnersOrganizationsOrRoles() throws Exception {
        JsonNode trip = createTrip();
        JsonNode run = action(start(trip), "/cancel");
        for (String token : List.of(login("colleague", "demo"), login("employee_b", "partner"))) {
            assertTaskInaccessible(trip, run, token, 404);
        }
        for (String username : List.of("manager", "finance", "admin")) {
            assertTaskInaccessible(trip, run, login(username, "demo"), 403);
        }
        assertTaskInaccessible(trip, run, null, 401);
    }

    @Test
    void editingApplicationInvalidatesPendingTaskAndCannotOverwriteTheNewRequest()
            throws Exception {
        JsonNode trip = createTrip();
        JsonNode run = advanceToWaiting(start(trip));
        JsonNode edited =
                send(put(tripPath(trip)).param("version", "0"), employee, input(250000), 200);
        JsonNode error = send(post(runPath(run) + "/confirm"), employee, Map.of(), 409);
        assertThat(error.path("code").asText()).isEqualTo("STALE_VERSION");
        assertThat(reloadTrip(trip)).isEqualTo(edited);
        assertThat(reloadTrip(trip).path("plans")).isEmpty();
        JsonNode next = advanceToWaiting(start(edited));
        assertThat(next.path("id")).isNotEqualTo(run.path("id"));
        assertThat(next.path("tripVersion").asInt()).isEqualTo(edited.path("version").asInt());
        action(next, "/cancel");
    }

    @Test
    void malformedTaskInputsCannotSupplyIdentityOrSkipVersions() throws Exception {
        JsonNode trip = createTrip();
        String endpoint = tripPath(trip) + "/agent-runs";
        for (Object body :
                List.of(
                        Map.of("requestId", UUID.randomUUID().toString()),
                        Map.of("version", -1, "requestId", UUID.randomUUID().toString()),
                        Map.of("version", 0, "requestId", ""),
                        Map.of(
                                "version",
                                0,
                                "requestId",
                                UUID.randomUUID().toString(),
                                "ownerId",
                                "forged"))) {
            send(post(endpoint), employee, body, 400);
        }
        assertThat(send(get(endpoint), employee, null, 200)).isEmpty();
        send(
                post(endpoint),
                employee,
                Map.of("version", 1, "requestId", UUID.randomUUID().toString()),
                409);
    }

    @Test
    void confirmedToolPlansContinueThroughApprovalBookingAndReimbursement() throws Exception {
        JsonNode trip = createTrip();
        JsonNode run = advanceToWaiting(start(trip));
        action(run, "/confirm");
        trip = reloadTrip(trip);
        JsonNode candidate = null;
        for (JsonNode plan : trip.path("plans")) {
            if (plan.path("compliant").asBoolean()) {
                candidate = plan;
                break;
            }
        }
        assertThat(candidate).isNotNull();
        trip =
                send(
                        post(tripPath(trip) + "/select"),
                        employee,
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "planId",
                                candidate.path("id").asText()),
                        200);
        trip = send(post(tripPath(trip) + "/submit"), employee, version(trip), 200);
        trip =
                send(
                        post(tripPath(trip) + "/approval"),
                        login("manager", "demo"),
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "approved",
                                true,
                                "note",
                                "任务方案核对通过"),
                        200);
        trip =
                send(
                        post(tripPath(trip) + "/booking"),
                        employee,
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "mode",
                                "TIMEOUT_AFTER_SUCCESS"),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("BOOKING_UNKNOWN");
        trip = send(post(tripPath(trip) + "/booking/reconcile"), employee, Map.of(), 200);
        String originalOrderNo = trip.path("booking").path("orderNo").asText();
        JsonNode replay =
                send(post(tripPath(trip) + "/booking/reconcile"), employee, Map.of(), 200);
        assertThat(replay.path("booking").path("orderNo").asText()).isEqualTo(originalOrderNo);
        trip =
                send(
                        post(tripPath(trip) + "/expense"),
                        employee,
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
                                                "TASK-" + UUID.randomUUID(),
                                                "amountCents",
                                                24000,
                                                "description",
                                                "客户验收往返交通"))),
                        200);
        trip =
                send(
                        post(tripPath(trip) + "/expense/review"),
                        login("finance", "demo"),
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "approved",
                                true,
                                "note",
                                "凭据核对通过"),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(trip.path("expense").path("totalCents").asLong()).isEqualTo(24000);
        assertThat(send(get(runPath(run)), employee, null, 200).path("status").asText())
                .isEqualTo("SUCCEEDED");
    }

    private String login(String username, String organizationCode) throws Exception {
        return send(
                        post("/api/auth/login"),
                        null,
                        Map.of(
                                "username",
                                username,
                                "password",
                                "Travel@2026",
                                "organizationCode",
                                organizationCode),
                        200)
                .path("token")
                .asText();
    }

    private JsonNode createTrip() throws Exception {
        return send(post("/api/trips"), employee, input(300000), 201);
    }

    private Map<String, Object> input(long budgetCents) {
        LocalDate startDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(3);
        return Map.of(
                "origin",
                "杭州",
                "destination",
                "上海",
                "startDate",
                startDate.toString(),
                "endDate",
                startDate.plusDays(2).toString(),
                "purpose",
                "内部合同编号保密客户验收",
                "budgetCents",
                budgetCents,
                "preferences",
                "",
                "meetingLocation",
                "客户私有会议地址",
                "departurePeriod",
                "ANY",
                "pricePreference",
                "BALANCED");
    }

    private JsonNode start(JsonNode trip) throws Exception {
        return start(trip, UUID.randomUUID().toString());
    }

    private JsonNode start(JsonNode trip, String requestId) throws Exception {
        return send(
                post(tripPath(trip) + "/agent-runs"),
                employee,
                Map.of("version", trip.path("version").asInt(), "requestId", requestId),
                201);
    }

    private JsonNode action(JsonNode run, String action) throws Exception {
        return send(post(runPath(run) + action), employee, Map.of(), 200);
    }

    private JsonNode reloadTrip(JsonNode trip) throws Exception {
        return send(get(tripPath(trip)), employee, null, 200);
    }

    private String tripPath(JsonNode trip) {
        return "/api/trips/" + trip.path("id").asText();
    }

    private String runPath(JsonNode run) {
        return "/api/agent-runs/" + run.path("id").asText();
    }

    private Map<String, Integer> version(JsonNode trip) {
        return Map.of("version", trip.path("version").asInt());
    }

    /** 每次 tick 推进至多一个持久化步骤，不依赖线程调度延迟或固定 sleep。 */
    private JsonNode advanceToWaiting(JsonNode run) throws Exception {
        JsonNode current = run;
        for (int tick = 0; tick < 30; tick++) {
            tasks.tick();
            current = send(get(runPath(run)), employee, null, 200);
            if ("WAITING_USER".equals(current.path("status").asText())) return current;
            assertThat(current.path("status").asText())
                    .withFailMessage("任务提前结束：%s", current)
                    .isNotIn("FAILED", "CANCELLED", "SUCCEEDED");
        }
        throw new AssertionError("任务未进入 WAITING_USER: " + current);
    }

    private void assertTaskInaccessible(JsonNode trip, JsonNode run, String token, int status)
            throws Exception {
        send(get(runPath(run)), token, null, status);
        send(get(runPath(run) + "/events").param("after", "0"), token, null, status);
        send(get(tripPath(trip) + "/agent-runs"), token, null, status);
        send(
                post(tripPath(trip) + "/agent-runs"),
                token,
                Map.of("version", 0, "requestId", UUID.randomUUID().toString()),
                status);
        for (String action : List.of("/cancel", "/retry", "/confirm"))
            send(post(runPath(run) + action), token, Map.of(), status);
    }

    private List<JsonNode> streamEvents(JsonNode run, long after) throws Exception {
        var response =
                mvc.perform(
                                get(runPath(run) + "/events")
                                        .param("after", String.valueOf(after))
                                        .header("Authorization", "Bearer " + employee))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentType()).contains("text/event-stream");
        List<JsonNode> events = new ArrayList<>();
        Long eventId = null;
        String eventType = null;
        for (String line : response.getContentAsString(StandardCharsets.UTF_8).split("\\R")) {
            if (line.startsWith("id:")) eventId = Long.valueOf(line.substring(3).trim());
            if (line.startsWith("event:")) eventType = line.substring(6).trim();
            if (line.startsWith("data:")) {
                JsonNode event = json.readTree(line.substring(5).trim());
                assertThat(eventType).isEqualTo("run");
                assertThat(eventId).isEqualTo(event.path("sequence").asLong());
                events.add(event);
            }
        }
        return events;
    }

    private JsonNode send(
            MockHttpServletRequestBuilder request, String token, Object body, int status)
            throws Exception {
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null)
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus())
                .withFailMessage(
                        "HTTP %s: %s",
                        response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(status);
        return json.readTree(response.getContentAsByteArray());
    }
}

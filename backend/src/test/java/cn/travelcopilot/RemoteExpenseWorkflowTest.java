package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Validator;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 本地真实持久化/HTTP与远程边界故障注入；完整双进程协议另由verify-a2a.mjs验证。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:remote-expense;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.analysis.worker-enabled=false",
            "travel.a2a.worker-enabled=false"
        })
@AutoConfigureMockMvc
class RemoteExpenseWorkflowTest {
    @Autowired RuntimeGovernance governance;
    @Autowired RemoteExpenseService service;
    @Autowired RemoteExpenseRepository repository;
    @Autowired TripService trips;
    @Autowired TripRepository tripRepository;
    @Autowired AuthService auth;
    @Autowired AttachmentService attachments;
    @Autowired TransactionTemplate transaction;
    @Autowired Validator validator;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired CoordinationService coordination;
    @MockitoBean A2aExpenseClient client;
    Actor employee;
    final List<String> created = new ArrayList<>();

    String token(String name, String org) {
        return "Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token");
    }

    @BeforeEach
    void setup() {
        employee = auth.actor(token("employee", "demo"));
        when(client.configured()).thenReturn(true);
        doAnswer(
                        call -> {
                            Snapshot snapshot = call.getArgument(2);
                            return completed(UUID.randomUUID().toString(), snapshot);
                        })
                .when(client)
                .send(any(), anyString(), any());
    }

    @AfterEach
    void cleanup() {
        for (String id : created) jdbc.update("DELETE FROM remote_expense_run WHERE trip_id=?", id);
    }

    Trip fixture() {
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(10);
        Trip trip =
                trips.create(
                        employee,
                        new TripInput("杭州", "上海", day, day.plusDays(1), "独立报销委派验证", 200000, ""));
        created.add(trip.id);
        return trip;
    }

    StartInput input(Trip trip) {
        return new StartInput(UUID.randomUUID().toString(), trip.version);
    }

    View start(Trip trip) {
        return service.start(employee, trip.id, input(trip));
    }

    RemoteTask completed(String id, Snapshot snapshot) {
        return new RemoteTask(
                id,
                UUID.randomUUID().toString(),
                "completed",
                new Result(
                        snapshot.tripId(),
                        snapshot.tripVersion(),
                        snapshot.lines().stream().mapToLong(Line::amountCents).sum(),
                        snapshot.receiptRefs().size(),
                        List.of()));
    }

    void due(String id) {
        jdbc.update(
                "UPDATE remote_expense_run SET next_poll_at_ms=0,lease_until_ms=0 WHERE id=?", id);
    }

    void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class, error -> assertThat(error.code).isEqualTo(code));
    }

    @Test
    void completeDownloadAndBusinessStateIsUnchanged() throws Exception {
        Trip trip = fixture();
        View task = start(trip);
        service.tick();
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.SUCCEEDED);
        assertThat(trips.get(employee, trip.id).version).isEqualTo(trip.version);
        assertThat(trips.get(employee, trip.id).status).isEqualTo(Status.DRAFT);
        var response =
                mvc.perform(
                                get("/api/remote-expense-runs/" + task.id() + "/download")
                                        .header("Authorization", token("employee", "demo")))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(json.readTree(response.getContentAsByteArray()).path("tripId").asText())
                .isEqualTo(trip.id);
    }

    @Test
    void concurrentIdempotencyUsesOneSnapshotAndConflictingVersionFails() throws Exception {
        Trip trip = fixture();
        StartInput input = input(trip);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Callable<View>>();
            for (int i = 0; i < 6; i++) jobs.add(() -> service.start(employee, trip.id, input));
            Set<String> ids = new HashSet<>();
            for (var future : executor.invokeAll(jobs)) ids.add(future.get().id());
            assertThat(ids).hasSize(1);
        }
        assertCode(
                () ->
                        service.start(
                                employee,
                                trip.id,
                                new StartInput(input.requestId(), trip.version + 1)),
                "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void lostSubmissionResponseReplaysSameMessageAndSnapshotAfterServiceReconstruction() {
        Trip trip = fixture();
        View view = start(trip);
        String remoteId = UUID.randomUUID().toString();
        doThrow(new BusinessException(503, "A2A_UNAVAILABLE", "response lost"))
                .when(client)
                .send(any(), anyString(), any());
        service.tick();
        assertThat(service.get(employee, view.id()).status()).isEqualTo(State.WAITING_RETRY);
        var original = repository.owned(employee, view.id());
        service.resume(employee, view.id());
        doReturn(completed(remoteId, original.snapshot()))
                .when(client)
                .send(any(), anyString(), any());
        new RemoteExpenseService(
                        repository,
                        tripRepository,
                        attachments,
                        auth,
                        client,
                        transaction,
                        governance,
                        validator,
                        json)
                .tick();
        assertThat(service.get(employee, view.id()).remoteTaskId()).isEqualTo(remoteId);
        verify(client, times(2)).send(original.scope(), view.id(), original.snapshot());
    }

    @Test
    void remoteReceiptIsPolledAcrossReconnectWithoutNewMessage() {
        View view = start(fixture());
        String id = UUID.randomUUID().toString();
        String context = UUID.randomUUID().toString();
        doReturn(new RemoteTask(id, context, "submitted", null))
                .when(client)
                .send(any(), anyString(), any());
        service.tick();
        due(view.id());
        when(client.get(any(), eq(id)))
                .thenThrow(new BusinessException(503, "A2A_UNAVAILABLE", "offline"));
        service.tick();
        assertThat(service.get(employee, view.id()).errorCode()).isEqualTo("A2A_UNAVAILABLE");
        service.resume(employee, view.id());
        doReturn(completed(id, repository.owned(employee, view.id()).snapshot()))
                .when(client)
                .get(any(), eq(id));
        service.tick();
        assertThat(service.get(employee, view.id()).status()).isEqualTo(State.SUCCEEDED);
        verify(client, times(1)).send(any(), anyString(), any());
    }

    @Test
    void queuedCancellationDoesNotContactRemoteAndLateCompletionIsFenced() {
        View queued = start(fixture());
        service.cancel(employee, queued.id());
        service.tick();
        verify(client, never()).send(any(), anyString(), any());
        assertThat(service.get(employee, queued.id()).status()).isEqualTo(State.CANCELLED);
        View running = start(fixture());
        var claim = transaction.execute(tx -> repository.claim(System.currentTimeMillis()));
        service.cancel(employee, running.id());
        repository.accept(
                claim,
                completed(UUID.randomUUID().toString(), claim.snapshot()),
                State.SUCCEEDED,
                System.currentTimeMillis());
        assertThat(service.get(employee, running.id()).status()).isEqualTo(State.CANCEL_REQUESTED);
        service.tick();
        assertThat(service.get(employee, running.id()).status()).isEqualTo(State.CANCELLED);
        assertThat(service.get(employee, running.id()).result()).isNull();
    }

    @Test
    void cancellationRetriesRemoteCancelAndRejectsNonterminalAcknowledgement() {
        View view = start(fixture());
        String remoteId = UUID.randomUUID().toString();
        var submitted = new RemoteTask(remoteId, UUID.randomUUID().toString(), "submitted", null);
        doReturn(submitted).when(client).send(any(), anyString(), any());
        service.tick();
        service.cancel(employee, view.id());
        when(client.get(any(), eq(remoteId))).thenReturn(submitted);
        when(client.cancel(any(), eq(remoteId))).thenReturn(submitted);
        service.tick();
        assertThat(service.get(employee, view.id()).errorCode()).isEqualTo("A2A_PROTOCOL");
    }

    @Test
    void expiredLeaseReclaimsOriginalRunAndFencesOldWorker() {
        View view = start(fixture());
        var old = transaction.execute(tx -> repository.claim(System.currentTimeMillis()));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT first_started_at_ms FROM remote_expense_run WHERE id=?",
                                Long.class,
                                view.id()))
                .isNotNull();
        jdbc.update("UPDATE remote_expense_run SET first_started_at_ms=NULL WHERE id=?", view.id());
        due(view.id());
        service.tick();
        var actual = service.get(employee, view.id());
        assertThat(
                        jdbc.queryForObject(
                                "SELECT first_started_at_ms FROM remote_expense_run WHERE id=?",
                                Long.class,
                                view.id()))
                .isNull();
        repository.fail(old, "OLD_WORKER", false, System.currentTimeMillis());
        assertThat(service.get(employee, view.id())).isEqualTo(actual);
    }

    @Test
    void invalidArtifactAndChangedRemoteTaskCannotPublish() {
        View view = start(fixture());
        doReturn(
                        new RemoteTask(
                                UUID.randomUUID().toString(),
                                UUID.randomUUID().toString(),
                                "completed",
                                new Result("foreign", 0, 0, 0, List.of())))
                .when(client)
                .send(any(), anyString(), any());
        service.tick();
        assertThat(service.get(employee, view.id()).errorCode()).isEqualTo("A2A_RESULT_INVALID");
        assertCode(() -> service.download(employee, view.id()), "A2A_RESULT_NOT_READY");
        View second = start(fixture());
        String remoteId = UUID.randomUUID().toString();
        doReturn(new RemoteTask(remoteId, UUID.randomUUID().toString(), "submitted", null))
                .when(client)
                .send(any(), anyString(), any());
        service.tick();
        due(second.id());
        when(client.get(any(), eq(remoteId)))
                .thenReturn(
                        completed(
                                UUID.randomUUID().toString(),
                                repository.owned(employee, second.id()).snapshot()));
        service.tick();
        assertThat(service.get(employee, second.id()).errorCode()).isEqualTo("A2A_PROTOCOL");
    }

    @Test
    void rolesOwnersAndOrganizationsCannotBypassAuthorization() throws Exception {
        Trip trip = fixture();
        View view = start(trip);
        for (String[] identity :
                List.of(
                        new String[] {"colleague", "demo"},
                        new String[] {"employee_b", "partner"},
                        new String[] {"finance", "demo"})) {
            String token = token(identity[0], identity[1]);
            for (String suffix : List.of("", "/download"))
                assertThat(
                                mvc.perform(
                                                get("/api/remote-expense-runs/"
                                                                + view.id()
                                                                + suffix)
                                                        .header("Authorization", token))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus())
                        .isEqualTo(404);
            for (String operation : List.of("cancel", "resume"))
                assertThat(
                                mvc.perform(
                                                post("/api/remote-expense-runs/"
                                                                + view.id()
                                                                + "/"
                                                                + operation)
                                                        .header("Authorization", token))
                                        .andReturn()
                                        .getResponse()
                                        .getStatus())
                        .isEqualTo(404);
        }
        assertCode(
                () -> service.start(auth.actor(token("manager", "demo")), trip.id, input(trip)),
                "FORBIDDEN");
        assertThat(
                        mvc.perform(get("/api/remote-expense-runs/" + view.id()))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(401);
        String injected =
                "{\"requestId\":\""
                        + UUID.randomUUID()
                        + "\",\"version\":"
                        + trip.version
                        + ",\"organizationId\":\"org-partner\"}";
        assertThat(
                        mvc.perform(
                                        post("/api/trips/" + trip.id + "/remote-expense-runs")
                                                .header("Authorization", token("employee", "demo"))
                                                .contentType("application/json")
                                                .content(injected))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(400);
    }

    @Test
    void capacityRecoveryLimitAndDisabledConfigurationAreExplicit() {
        Trip trip = fixture();
        when(client.configured()).thenReturn(false);
        assertCode(() -> start(trip), "A2A_NOT_CONFIGURED");
        when(client.configured()).thenReturn(true);
        View one = start(trip);
        start(trip);
        start(trip);
        assertCode(() -> start(trip), "A2A_CAPACITY");
        doThrow(new BusinessException(503, "A2A_UNAVAILABLE", "offline"))
                .when(client)
                .send(any(), anyString(), any());
        service.tick();
        service.tick();
        service.tick();
        for (int i = 0; i < 3; i++) {
            service.resume(employee, one.id());
            service.tick();
        }
        assertCode(() -> service.resume(employee, one.id()), "A2A_STATE");
    }

    @Test
    void delegationSnapshotOmitsReceiptNumbersAndFreeText() {
        Trip trip = fixture();
        String receiptNumber = UUID.randomUUID().toString();
        trip.expense =
                new Expense(
                        List.of(
                                new ExpenseLine(
                                        "MEAL",
                                        trip.request.startDate(),
                                        receiptNumber,
                                        1200,
                                        "private description")),
                        1200);
        transaction.executeWithoutResult(tx -> tripRepository.save(trip));
        View view = start(trip);
        String snapshot =
                jdbc.queryForObject(
                        "SELECT snapshot_json FROM remote_expense_run WHERE id=?",
                        String.class,
                        view.id());
        assertThat(snapshot)
                .doesNotContain(receiptNumber, "private description", "fileName", "objectKey");
        assertThat(repository.owned(employee, view.id()).snapshot().lines().getFirst().receiptRef())
                .hasSize(64);
    }

    @Test
    void unconfirmedBookingIsNotPassedAsSuccessfullyBooked() {
        Trip trip = fixture();
        trip.booking = new Booking(null, 1000, "UNKNOWN", BookingMode.TIMEOUT_AFTER_SUCCESS);
        transaction.executeWithoutResult(tx -> tripRepository.save(trip));
        View view = start(trip);
        assertThat(repository.owned(employee, view.id()).snapshot().booked()).isFalse();
    }

    @Test
    void deadlineExhaustionStopsPollingUntilExplicitRecovery() {
        View view = start(fixture());
        jdbc.update("UPDATE remote_expense_run SET deadline_at_ms=1 WHERE id=?", view.id());
        service.tick();
        assertThat(service.get(employee, view.id()).errorCode()).isEqualTo("A2A_WAIT_LIMIT");
        verify(client, never()).send(any(), anyString(), any());
        service.resume(employee, view.id());
        service.tick();
        assertThat(service.get(employee, view.id()).status()).isEqualTo(State.SUCCEEDED);
    }

    @Test
    void supervisorDelegatesAndPersistsChildLinkWithoutNetworkInTransaction() {
        Trip trip = fixture();
        var root =
                coordination.start(
                        employee,
                        trip.id,
                        new CoordinationModels.StartInput(
                                trip.version,
                                UUID.randomUUID().toString(),
                                "帮我核对报销材料",
                                null,
                                null,
                                null,
                                List.of()));
        coordination.tick();
        var node =
                coordination.get(employee, root.id()).nodes().stream()
                        .filter(
                                item ->
                                        item.agent
                                                == CoordinationModels.AgentKind.EXPENSE_ASSISTANT)
                        .findFirst()
                        .orElseThrow();
        assertThat(node.remoteRunId).isNotNull();
        verify(client, never()).send(any(), anyString(), any());
        service.tick();
        coordination.tick();
        coordination.tick();
        assertThat(coordination.get(employee, root.id()).status())
                .isEqualTo(CoordinationModels.State.SUCCEEDED);
    }

    @Test
    void supervisorCancellationPropagatesToRemoteReceipt() {
        Trip trip = fixture();
        var root =
                coordination.start(
                        employee,
                        trip.id,
                        new CoordinationModels.StartInput(
                                trip.version,
                                UUID.randomUUID().toString(),
                                "帮我核对报销材料",
                                null,
                                null,
                                null,
                                List.of()));
        coordination.tick();
        String child =
                coordination.get(employee, root.id()).nodes().stream()
                        .filter(item -> item.remoteRunId != null)
                        .findFirst()
                        .orElseThrow()
                        .remoteRunId;
        coordination.cancel(employee, root.id());
        assertThat(service.get(employee, child).status()).isEqualTo(State.CANCELLED);
    }
}

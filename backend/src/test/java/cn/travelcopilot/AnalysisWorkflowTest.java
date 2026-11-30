package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.AnalysisModels.*;
import cn.travelcopilot.Models.*;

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

/** 真数据库/HTTP 的任务与权限验证。仅容器执行边界替换为测试桩，不代表真实容器隔离已验收。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:analysis;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.analysis.worker-enabled=false"
        })
@AutoConfigureMockMvc
class AnalysisWorkflowTest {
    @Autowired RuntimeGovernance governance;
    @Autowired AnalysisService service;
    @Autowired AnalysisRepository repository;
    @Autowired TripService trips;
    @Autowired TripRepository tripRepository;
    @Autowired TransactionTemplate transaction;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @MockitoBean AnalysisSandbox sandbox;
    Actor employee;
    final List<String> created = new ArrayList<>();

    String token(String name, String org) {
        return "Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token");
    }

    @BeforeEach
    void setup() {
        employee = auth.actor(token("employee", "demo"));
        when(sandbox.configured()).thenReturn(true);
        doAnswer(call -> validReport(call.getArgument(0), call.getArgument(1)))
                .when(sandbox)
                .execute(anyString(), any());
    }

    @AfterEach
    void cleanup() {
        for (String id : created) jdbc.update("DELETE FROM analysis_task WHERE trip_id=?", id);
    }

    Trip fixture() {
        var date = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(10);
        var trip =
                trips.create(
                        employee,
                        new TripInput("杭州", "上海", date, date.plusDays(2), "分析报表集成测试", 200000, ""));
        created.add(trip.id);
        trip.plans =
                List.of(
                        new Plan(
                                UUID.randomUUID().toString(),
                                "经济方案",
                                "测试报价",
                                List.of(),
                                120000,
                                true,
                                List.of()),
                        new Plan(
                                UUID.randomUUID().toString(),
                                "舒适方案",
                                "测试报价",
                                List.of(),
                                220000,
                                false,
                                List.of("超预算")));
        trip.planRevision = trip.version + 1;
        transaction.executeWithoutResult(tx -> tripRepository.save(trip));
        return trip;
    }

    StartInput input(Trip trip, Kind kind) {
        return new StartInput(UUID.randomUUID().toString(), trip.version, kind);
    }

    View start(Trip trip) {
        return service.start(employee, trip.id, input(trip, Kind.BUDGET_COMPARISON));
    }

    static Report validReport(String execution, Snapshot snapshot) {
        var rows = new ArrayList<Row>();
        long spent = 0;
        for (var entry : snapshot.entries()) {
            spent =
                    snapshot.kind() == Kind.EXPENSE_SUMMARY
                            ? spent + entry.amountCents()
                            : entry.amountCents();
            rows.add(new Row(entry.label(), entry.amountCents(), snapshot.budgetCents() - spent));
        }
        return new Report(execution, rows);
    }

    @Test
    void reportDoesNotMutateBusinessAndDownloadsArePrivate() throws Exception {
        Trip trip = fixture();
        var task = start(trip);
        service.tick();
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.SUCCEEDED);
        assertThat(service.report(employee, task.id()).rows())
                .extracting(Row::remainingCents)
                .containsExactly(80000L, -20000L);
        assertThat(trips.get(employee, trip.id).version).isEqualTo(trip.version);
        assertThat(trips.get(employee, trip.id).status).isEqualTo(Status.DRAFT);
        var response =
                mvc.perform(
                                get("/api/analysis-tasks/" + task.id() + "/download")
                                        .header("Authorization", token("employee", "demo")))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment");
        assertThat(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("120000,80000");
        for (String endpoint : List.of("", "/report", "/download")) {
            assertThat(
                            mvc.perform(
                                            get("/api/analysis-tasks/" + task.id() + endpoint)
                                                    .header(
                                                            "Authorization",
                                                            token("colleague", "demo")))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(404);
            assertThat(
                            mvc.perform(
                                            get("/api/analysis-tasks/" + task.id() + endpoint)
                                                    .header(
                                                            "Authorization",
                                                            token("employee_b", "partner")))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(404);
            assertThat(
                            mvc.perform(get("/api/analysis-tasks/" + task.id() + endpoint))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(401);
        }
    }

    @Test
    void disabledSandboxFailsClosedWithoutQueueing() {
        Trip trip = fixture();
        when(sandbox.configured()).thenReturn(false);
        assertCode(() -> start(trip), "SANDBOX_NOT_CONFIGURED");
        assertThat(service.list(employee, trip.id)).isEmpty();
        verify(sandbox, never()).execute(anyString(), any());
    }

    @Test
    void concurrentDuplicateRequestsCreateOneTask() throws Exception {
        Trip trip = fixture();
        var input = input(trip, Kind.BUDGET_COMPARISON);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var requests = new ArrayList<Callable<View>>();
            for (int i = 0; i < 6; i++) requests.add(() -> service.start(employee, trip.id, input));
            Set<String> ids = new HashSet<>();
            for (var future : pool.invokeAll(requests)) ids.add(future.get().id());
            assertThat(ids).hasSize(1);
        }
        assertCode(
                () ->
                        service.start(
                                employee,
                                trip.id,
                                new StartInput(
                                        input.requestId(), trip.version, Kind.EXPENSE_SUMMARY)),
                "IDEMPOTENCY_CONFLICT");
    }

    @Test
    void staleVersionAndForeignTripCannotStart() {
        Trip trip = fixture();
        assertCode(
                () ->
                        service.start(
                                employee,
                                trip.id,
                                new StartInput(
                                        UUID.randomUUID().toString(),
                                        trip.version - 1,
                                        Kind.BUDGET_COMPARISON)),
                "VERSION_CONFLICT");
        assertCode(
                () ->
                        service.start(
                                auth.actor(token("colleague", "demo")),
                                trip.id,
                                input(trip, Kind.BUDGET_COMPARISON)),
                "NOT_FOUND");
        assertCode(
                () ->
                        service.start(
                                auth.actor(token("manager", "demo")),
                                trip.id,
                                input(trip, Kind.BUDGET_COMPARISON)),
                "FORBIDDEN");
    }

    @Test
    void missingExpenseAndCapacityAreRejected() {
        Trip trip = fixture();
        assertCode(
                () -> service.start(employee, trip.id, input(trip, Kind.EXPENSE_SUMMARY)),
                "NO_EXPENSE");
        for (int i = 0; i < 5; i++) start(trip);
        assertCode(() -> start(trip), "ANALYSIS_LIMIT");
    }

    @Test
    void queuedCancelPreventsExecution() {
        var task = start(fixture());
        service.cancel(employee, task.id());
        service.tick();
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.CANCELLED);
        verify(sandbox, never()).execute(anyString(), any());
        assertCode(() -> service.report(employee, task.id()), "REPORT_NOT_READY");
    }

    @Test
    void runningCancelFencesLateOutput() throws Exception {
        var task = start(fixture());
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            entered.countDown();
                            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                            return validReport(call.getArgument(0), call.getArgument(1));
                        })
                .when(sandbox)
                .execute(anyString(), any());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var work = executor.submit(service::tick);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                service.cancel(employee, task.id());
            } finally {
                release.countDown();
            }
            work.get(5, TimeUnit.SECONDS);
        }
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.CANCELLED);
        assertThat(repository.owned(employee, task.id()).reportJson()).isNull();
    }

    @Test
    void retryUsesNewExecutionAndOriginalSnapshot() {
        Trip trip = fixture();
        var task = start(trip);
        doThrow(new BusinessException(504, "SANDBOX_TIMEOUT", "测试超时"))
                .when(sandbox)
                .execute(anyString(), any());
        service.tick();
        String old = repository.owned(employee, task.id()).executionId();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT first_started_at_ms FROM analysis_task WHERE id=?",
                                Long.class,
                                task.id()))
                .isNotNull();
        // 模拟迁移前任务：恢复时不能补造首次执行时间。
        jdbc.update("UPDATE analysis_task SET first_started_at_ms=NULL WHERE id=?", task.id());
        trips.edit(
                employee,
                trip.id,
                trip.version,
                new TripInput(
                        "杭州",
                        "北京",
                        trip.request.startDate(),
                        trip.request.endDate(),
                        "修改后仍保留分析快照",
                        500000,
                        ""));
        service.retry(employee, task.id());
        doAnswer(call -> validReport(call.getArgument(0), call.getArgument(1)))
                .when(sandbox)
                .execute(anyString(), any());
        service.tick();
        assertThat(repository.owned(employee, task.id()).executionId()).isNotEqualTo(old);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT first_started_at_ms FROM analysis_task WHERE id=?",
                                Long.class,
                                task.id()))
                .isNull();
        assertThat(service.report(employee, task.id()).rows().getFirst().remainingCents())
                .isEqualTo(80000);
    }

    @Test
    void retryLimitAndCorruptReportCannotPublish() {
        var task = start(fixture());
        doReturn(new Report("wrong", List.of())).when(sandbox).execute(anyString(), any());
        for (int i = 0; i < 3; i++) {
            if (i > 0) service.retry(employee, task.id());
            service.tick();
        }
        assertThat(service.get(employee, task.id()).errorCode()).isEqualTo("REPORT_INVALID");
        assertCode(() -> service.retry(employee, task.id()), "ANALYSIS_STATE");
        assertCode(() -> service.report(employee, task.id()), "REPORT_NOT_READY");
    }

    @Test
    void expiredLeaseIsRecoverableAndOldResultRejected() {
        var task = start(fixture());
        var claimed = transaction.execute(tx -> repository.claim(System.currentTimeMillis()));
        jdbc.update("UPDATE analysis_task SET lease_until_ms=0 WHERE id=?", task.id());
        service.tick();
        assertThat(service.get(employee, task.id()).errorCode()).isEqualTo("SANDBOX_INTERRUPTED");
        service.retry(employee, task.id());
        service.tick();
        repository.succeed(
                claimed, new Report(claimed.executionId(), List.of()), System.currentTimeMillis());
        assertThat(service.report(employee, task.id()).rows()).hasSize(2);
    }

    @Test
    void expiredDownloadRejectedBeforeCleanupAndContentRemovedAfterwards() {
        var task = start(fixture());
        service.tick();
        jdbc.update("UPDATE analysis_task SET expires_at_ms=1 WHERE id=?", task.id());
        assertCode(() -> service.report(employee, task.id()), "ARTIFACT_EXPIRED");
        service.tick();
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.EXPIRED);
        assertThat(repository.owned(employee, task.id()).reportJson()).isNull();
    }

    @Test
    void expenseCategoriesUseCumulativeBudgetBalance() {
        Trip trip = fixture();
        var day = trip.request.startDate();
        // MySQL测试库跨运行保留单据；票据号必须符合组织内唯一约束。
        String receiptPrefix = UUID.randomUUID().toString();
        trip.expense =
                new Expense(
                        List.of(
                                new ExpenseLine("MEAL", day, receiptPrefix + "-1", 1000, "午餐"),
                                new ExpenseLine("MEAL", day, receiptPrefix + "-2", 2000, "晚餐"),
                                new ExpenseLine("HOTEL", day, receiptPrefix + "-3", 30000, "住宿")),
                        33000);
        transaction.executeWithoutResult(tx -> tripRepository.save(trip));
        var task = service.start(employee, trip.id, input(trip, Kind.EXPENSE_SUMMARY));
        service.tick();
        assertThat(service.report(employee, task.id()).rows())
                .containsExactly(new Row("HOTEL", 30000, 170000), new Row("MEAL", 3000, 167000));
    }

    @Test
    void csvFormulaTextIsEscaped() {
        Trip trip = fixture();
        trip.plans =
                List.of(
                        new Plan(
                                UUID.randomUUID().toString(),
                                " =HYPERLINK(\"bad\")",
                                "测试",
                                List.of(),
                                100,
                                true,
                                List.of()));
        trip.planRevision++;
        transaction.executeWithoutResult(tx -> tripRepository.save(trip));
        var task = start(trip);
        service.tick();
        assertThat(
                        new String(
                                service.csv(employee, task.id()),
                                java.nio.charset.StandardCharsets.UTF_8))
                .contains("\"' =HYPERLINK(\"\"bad\"\")\"");
    }

    @Test
    void httpRejectsScriptInjectionAndUnknownFields() throws Exception {
        Trip trip = fixture();
        String body =
                "{\"requestId\":\""
                        + UUID.randomUUID()
                        + "\",\"version\":"
                        + trip.version
                        + ",\"kind\":\"BUDGET_COMPARISON\",\"script\":\"../secret\"}";
        assertThat(
                        mvc.perform(
                                        post("/api/trips/" + trip.id + "/analysis-tasks")
                                                .header("Authorization", token("employee", "demo"))
                                                .contentType("application/json")
                                                .content(body))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(400);
    }

    @Test
    void corruptedAmountsAreRejectedEvenWithCorrectExecutionId() {
        var task = start(fixture());
        doAnswer(
                        call ->
                                new Report(
                                        call.getArgument(0),
                                        List.of(
                                                new Row("经济方案", 1, 199999),
                                                new Row("舒适方案", 220000, -20000))))
                .when(sandbox)
                .execute(anyString(), any());
        service.tick();
        assertThat(service.get(employee, task.id()).errorCode()).isEqualTo("REPORT_INVALID");
        assertThat(repository.owned(employee, task.id()).reportJson()).isNull();
    }

    @Test
    void concurrentDispatchClaimsQueuedTaskOnlyOnce() throws Exception {
        var task = start(fixture());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(service::tick);
            var second = executor.submit(service::tick);
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
        verify(sandbox, times(1)).execute(anyString(), any());
        assertThat(service.get(employee, task.id()).attempt()).isEqualTo(1);
    }

    @Test
    void queuedTaskCanBeExecutedByReconstructedService() {
        var task = start(fixture());
        var replacement =
                new AnalysisService(
                        repository,
                        tripRepository,
                        sandbox,
                        transaction,
                        governance,
                        new com.fasterxml.jackson.databind.ObjectMapper());
        replacement.tick();
        assertThat(replacement.report(employee, task.id()).rows()).hasSize(2);
    }

    @Test
    void foreignUserCannotCancelOrRetry() throws Exception {
        var task = start(fixture());
        for (String operation : List.of("cancel", "retry")) {
            assertThat(
                            mvc.perform(
                                            post("/api/analysis-tasks/"
                                                            + task.id()
                                                            + "/"
                                                            + operation)
                                                    .header(
                                                            "Authorization",
                                                            token("colleague", "demo")))
                                    .andReturn()
                                    .getResponse()
                                    .getStatus())
                    .isEqualTo(404);
        }
        assertThat(service.get(employee, task.id()).status()).isEqualTo(State.QUEUED);
    }

    private void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo(code));
    }
}

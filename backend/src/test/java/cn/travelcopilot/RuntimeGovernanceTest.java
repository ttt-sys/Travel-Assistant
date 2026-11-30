package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.travelcopilot.ConversationModels.Usage;
import cn.travelcopilot.Models.*;
import cn.travelcopilot.RuntimeModels.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 真实事务竞争验证准入及预算；可在H2和独立MySQL测试库运行，不调用外部模型。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:runtime;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.analysis.worker-enabled=false",
            "travel.a2a.worker-enabled=false"
        })
@AutoConfigureMockMvc
class RuntimeGovernanceTest {
    @Autowired RuntimeGovernance governance;
    @Autowired ModelBudget demoBudget;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired AuthService auth;
    @Autowired TripService trips;
    @Autowired AgentRunService runs;
    @Autowired MockMvc mvc;
    Actor employee, admin;
    Config original;
    final List<String> createdRuns = new ArrayList<>();

    Actor login(String name, String org) {
        return auth.actor("Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token"));
    }

    @BeforeEach
    void setup() {
        admin = login("admin_b", "partner");
        original = governance.current(admin).config();
        Actor source = login("employee_b", "partner");
        String id = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO"
                    + " app_user(id,username,display_name,role,password_hash,organization_id,department_id)"
                    + " SELECT ?,?,'治理测试员工','EMPLOYEE',password_hash,organization_id,department_id"
                    + " FROM app_user WHERE id=?",
                id,
                id,
                source.id());
        employee =
                new Actor(
                        id,
                        id,
                        "治理测试员工",
                        Role.EMPLOYEE,
                        source.organizationId(),
                        source.organizationCode(),
                        source.organizationName(),
                        source.departmentId(),
                        source.departmentName());
    }

    @AfterEach
    void cleanup() {
        for (String id : createdRuns) runs.cancel(employee, id);
        // 测试专用调用记录清除，避免未知预占影响共享MySQL测试库的下一用例。
        jdbc.update("DELETE FROM model_charge WHERE owner_id=?", employee.id());
        governance.update(
                admin, new Update(governance.current(admin).revision(), original, "恢复测试前配置"));
    }

    Trip fixture() {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(7);
        return trips.create(
                employee, new TripInput("杭州", "上海", date, date.plusDays(1), "治理边界验证", 200000, ""));
    }

    Config config(int perUser, long daily) {
        return new Config(
                new Limits(perUser, 1000),
                original.coordination(),
                original.analysis(),
                original.remoteExpense(),
                daily,
                "contract-model",
                100,
                200,
                1024);
    }

    Revision publish(Config config) {
        return governance.update(
                admin, new Update(governance.current(admin).revision(), config, "治理测试"));
    }

    AgentRunModels.StartInput input(Trip trip) {
        return new AgentRunModels.StartInput(trip.version, UUID.randomUUID().toString());
    }

    String start(Trip trip, AgentRunModels.StartInput input) {
        String id = runs.start(employee, trip.id, input).id();
        createdRuns.add(id);
        return id;
    }

    String failureCode(Runnable operation) {
        try {
            operation.run();
            return "SUCCEEDED";
        } catch (BusinessException failure) {
            return failure.code;
        }
    }

    @Test
    void concurrentAdmissionsCannotExceedUserLimitAndReplayDoesNotConsumeSlot() throws Exception {
        Revision config = publish(config(1, 0));
        Trip first = fixture(), second = fixture();
        var firstInput = input(first);
        var secondInput = input(second);
        CountDownLatch ready = new CountDownLatch(2), go = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left =
                    executor.submit(
                            () -> {
                                ready.countDown();
                                go.await();
                                return failureCode(
                                        () -> runs.start(employee, first.id, firstInput));
                            });
            var right =
                    executor.submit(
                            () -> {
                                ready.countDown();
                                go.await();
                                return failureCode(
                                        () -> runs.start(employee, second.id, secondInput));
                            });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("SUCCEEDED", "TASK_CAPACITY");
        }
        var rows =
                jdbc.queryForList(
                        "SELECT id FROM agent_run WHERE owner_id=?", String.class, employee.id());
        createdRuns.addAll(rows);
        assertThat(rows).hasSize(1);
        Trip winner =
                runs.get(employee, rows.getFirst()).tripId().equals(first.id) ? first : second;
        var request = winner == first ? firstInput : secondInput;
        assertThat(runs.start(employee, winner.id, request).id()).isEqualTo(rows.getFirst());
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM runtime_admission WHERE owner_id=?",
                                Long.class,
                                employee.id()))
                .isEqualTo(1);
        assertThat(
                        governance.admissions(admin).stream()
                                .filter(row -> row.runId().equals(rows.getFirst()))
                                .findFirst()
                                .orElseThrow()
                                .configRevision())
                .isEqualTo(config.revision());
    }

    @Test
    void cancellationFreesCapacityAndRetryCannotBypassAdmission() {
        publish(config(1, 0));
        Trip first = fixture(), second = fixture();
        String old = start(first, input(first));
        runs.cancel(employee, old);
        String current = start(second, input(second));
        assertThat(failureCode(() -> runs.retry(employee, old))).isEqualTo("TASK_CAPACITY");
        runs.cancel(employee, current);
        assertThat(runs.retry(employee, old).status()).isEqualTo(AgentRunModels.RunStatus.QUEUED);
    }

    @Test
    void configurationRollbackAppendsVersionAndRejectsStaleWrites() {
        Revision first = publish(config(2, 100));
        Trip trip = fixture();
        String run = start(trip, input(trip));
        Revision second = publish(config(3, 200));
        assertThat(
                        failureCode(
                                () ->
                                        governance.update(
                                                admin,
                                                new Update(
                                                        first.revision(), first.config(), "过期写入"))))
                .isEqualTo("STALE_VERSION");
        Revision restored =
                governance.rollback(
                        admin, new Rollback(second.revision(), first.revision(), "恢复已知配置"));
        assertThat(restored.revision()).isEqualTo(second.revision() + 1);
        assertThat(restored.config()).isEqualTo(first.config());
        assertThat(
                        governance.admissions(admin).stream()
                                .filter(row -> row.runId().equals(run))
                                .findFirst()
                                .orElseThrow()
                                .configRevision())
                .isEqualTo(first.revision());
        assertThat(
                        failureCode(
                                () ->
                                        governance.update(
                                                employee,
                                                new Update(restored.revision(), original, "非法修改"))))
                .isEqualTo("FORBIDDEN");
    }

    @Test
    void governanceEndpointsAndMetadataStayWithinOrganization() throws Exception {
        Trip trip = fixture();
        String run = start(trip, input(trip));
        Actor other = login("admin", "demo");
        assertThat(governance.admissions(other).stream().map(Admission::runId)).doesNotContain(run);
        mvc.perform(get("/api/runtime")).andExpect(status().isUnauthorized());
        String token =
                "Bearer " + auth.login(new Login("employee", "Travel@2026", "demo")).get("token");
        mvc.perform(get("/api/runtime").header("Authorization", token))
                .andExpect(status().isForbidden());
    }

    @Test
    void concurrentBudgetReservationsFailBeforeCallingModelAndUnknownUsageStaysReserved()
            throws Exception {
        Config candidate = config(5, 1000);
        long allowance =
                ModelBudget.cost(
                        ModelBudget.INPUT_TOKEN_ALLOWANCE, candidate.maxOutputTokens(), candidate);
        publish(config(5, allowance));
        ModelBudget live = new ModelBudget(jdbc, governance, transaction, "LIVE", "contract-model");
        CountDownLatch ready = new CountDownLatch(2), go = new CountDownLatch(1);
        List<ModelBudget.Ticket> tickets = new CopyOnWriteArrayList<>();
        Callable<String> reserve =
                () -> {
                    ready.countDown();
                    go.await();
                    return failureCode(
                            () ->
                                    tickets.add(
                                            live.reserve(employee, employee.id(), "BUDGET_TEST")));
                };
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(reserve);
            var second = executor.submit(reserve);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("SUCCEEDED", "MODEL_BUDGET_EXCEEDED");
        }
        assertThat(tickets).hasSize(1);
        live.settle(employee, tickets.getFirst(), null, "AI_TIMEOUT", System.nanoTime());
        var call =
                live.calls(admin).stream()
                        .filter(row -> row.id().equals(tickets.getFirst().id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(call.chargedCents()).isNull();
        assertThat(call.promptTokens()).isNull();
        assertThat(call.reservedCents()).isEqualTo(allowance);
        AtomicBoolean called = new AtomicBoolean();
        assertThat(
                        failureCode(
                                () ->
                                        live.execute(
                                                employee,
                                                employee.id(),
                                                "BLOCKED",
                                                limit -> {
                                                    called.set(true);
                                                    return new Usage(1L, 1L);
                                                },
                                                value -> value)))
                .isEqualTo("MODEL_BUDGET_EXCEEDED");
        assertThat(called).isFalse();
    }

    @Test
    void knownUsageSettlesOnceAndDemoDoesNotInventBillableTokens() {
        publish(config(5, 10000));
        ModelBudget live = new ModelBudget(jdbc, governance, transaction, "LIVE", "contract-model");
        var ticket = live.reserve(employee, employee.id(), "KNOWN_USAGE");
        live.settle(employee, ticket, new Usage(123L, 45L), null, System.nanoTime());
        live.settle(employee, ticket, new Usage(9999L, 9999L), null, System.nanoTime());
        var call =
                live.calls(admin).stream()
                        .filter(row -> row.id().equals(ticket.id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(call.promptTokens()).isEqualTo(123);
        assertThat(call.completionTokens()).isEqualTo(45);
        assertThat(call.chargedCents()).isEqualTo(1);
        demoBudget.execute(employee, employee.id(), "DEMO_TEST", limit -> "demo", value -> null);
        var demo =
                demoBudget.calls(admin).stream()
                        .filter(row -> row.operation().equals("DEMO_TEST"))
                        .findFirst()
                        .orElseThrow();
        assertThat(demo.chargedCents()).isZero();
        assertThat(demo.promptTokens()).isZero();
    }

    @Test
    void modelNameMismatchAndZeroBudgetBlockLiveExecution() {
        publish(config(5, 0));
        var mismatched = new ModelBudget(jdbc, governance, transaction, "LIVE", "different-model");
        assertThat(failureCode(() -> mismatched.reserve(employee, employee.id(), "TEST")))
                .isEqualTo("MODEL_PRICING_REQUIRED");
        var live = new ModelBudget(jdbc, governance, transaction, "LIVE", "contract-model");
        assertThat(failureCode(() -> live.reserve(employee, employee.id(), "TEST")))
                .isEqualTo("MODEL_BUDGET_EXCEEDED");
    }

    @Test
    void successfulResponseWithoutUsageKeepsUnknownCost() {
        publish(config(5, 10000));
        var live = new ModelBudget(jdbc, governance, transaction, "LIVE", "contract-model");
        live.execute(
                employee,
                employee.id(),
                "MISSING_USAGE",
                limit -> new Usage(null, null),
                value -> value);
        var record =
                live.calls(admin).stream()
                        .filter(row -> row.operation().equals("MISSING_USAGE"))
                        .findFirst()
                        .orElseThrow();
        assertThat(record.status()).isEqualTo("SUCCEEDED");
        assertThat(record.chargedCents()).isNull();
        assertThat(record.promptTokens()).isNull();
        assertThat(record.completionTokens()).isNull();
        assertThat(record.reservedCents()).isPositive();
    }
}

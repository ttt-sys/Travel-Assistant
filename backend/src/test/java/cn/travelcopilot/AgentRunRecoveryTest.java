package cn.travelcopilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.AgentToolRegistry.ToolCall;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 使用真实数据库和事务，故障只注入工具及回执边界；并发由门闩协调，不依赖随机等待。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:agent-recovery;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false"
        })
class AgentRunRecoveryTest {
    @Autowired RuntimeGovernance governance;
    @Autowired ExecutionHooks hooks;
    @Autowired ToolResultStore resultStore;
    @Autowired CapabilityGovernance capabilities;
    @Autowired AgentRunRepository repository;
    @Autowired TripService trips;
    @Autowired AuthService auth;
    @Autowired AgentToolRegistry tools;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    private final List<AgentRunService> services = new ArrayList<>();
    private Actor actor;

    @BeforeEach
    void loginEmployee() {
        String token =
                auth.login(new Login("employee", "Travel@2026", "demo")).get("token").toString();
        actor = auth.actor("Bearer " + token);
    }

    @AfterEach
    void closeToolExecutors() {
        services.forEach(AgentRunService::close);
    }

    @Test
    void cancellationFencesLateToolResultAndRetryUsesNewLease() throws Exception {
        var boundary = spy(tools);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blockOnce = new AtomicBoolean(true);
        blockFirstTool(boundary, blockOnce, entered, release);
        var service = service(boundary, repository, 8, 18, 5000);
        RunView run = start(service);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var execution = executor.submit(service::tick);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                RunView cancelled = service.cancel(actor, run.id());
                assertThat(cancelled.status()).isEqualTo(RunStatus.CANCELLED);
            } finally {
                release.countDown();
            }
            execution.get(5, TimeUnit.SECONDS);
        }
        RunView cancelled = service.get(actor, run.id());
        assertThat(cancelled.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(cancelled.completedSteps()).isZero();
        assertThat(cancelled.steps()).hasSize(1);
        assertThat(cancelled.steps().getFirst().status()).isEqualTo("FAILED");
        RunView recovered = advance(service, service.retry(actor, run.id()));
        assertThat(recovered.completedSteps()).isEqualTo(5);
        assertThat(recovered.steps()).hasSize(6);
        assertThat(recovered.steps().getFirst()).isEqualTo(cancelled.steps().getFirst());
        assertThat(trips.get(actor, run.tripId()).plans).isEmpty();
        service.cancel(actor, run.id());
    }

    @Test
    void expiredLeaseIsReclaimedAndOldWorkerCannotOverwriteRecoveredStep() throws Exception {
        var boundary = spy(tools);
        var firstService = service(boundary, repository, 8, 18, 5000);
        RunView run = start(firstService);
        firstService.tick();
        RunStep committed = firstService.get(actor, run.id()).steps().getFirst();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        blockFirstTool(boundary, new AtomicBoolean(true), entered, release);
        var recoveryService = service(tools, repository, 8, 18, 5000);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var interruptedWorker = executor.submit(firstService::tick);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                // 模拟工作进程失联后的租约到期，不改成功检查点或伪造工具返回值。
                assertThat(
                                jdbc.update(
                                        "UPDATE agent_run SET lease_until_ms=0 WHERE id=?",
                                        run.id()))
                        .isEqualTo(1);
                recoveryService.tick();
                RunView recoveredStep = recoveryService.get(actor, run.id());
                assertThat(recoveredStep.completedSteps()).isEqualTo(2);
                assertThat(recoveredStep.steps().getFirst()).isEqualTo(committed);
                assertThat(recoveredStep.steps().get(1).status()).isEqualTo("FAILED");
                assertThat(recoveredStep.steps().get(2).status()).isEqualTo("SUCCEEDED");
            } finally {
                release.countDown();
            }
            interruptedWorker.get(5, TimeUnit.SECONDS);
        }
        RunView waiting = advance(recoveryService, recoveryService.get(actor, run.id()));
        assertThat(waiting.completedSteps()).isEqualTo(5);
        assertThat(waiting.steps()).hasSize(6);
        assertThat(waiting.steps().getFirst()).isEqualTo(committed);
        assertThat(recoveryService.events(actor, run.id(), 0))
                .extracting(RunEvent::type)
                .contains("RECOVERED");
        recoveryService.cancel(actor, run.id());
    }

    @Test
    void failedQueryRetryPreservesPreviouslyCommittedResults() {
        var boundary = spy(tools);
        var service = service(boundary, repository, 8, 18, 5000);
        RunView run = start(service);
        service.tick();
        RunStep committed = service.get(actor, run.id()).steps().getFirst();
        var failOnce = new AtomicBoolean(true);
        doAnswer(
                        invocation -> {
                            if (failOnce.getAndSet(false))
                                throw new BusinessException(503, "TEST_SUPPLIER_BUSY", "测试供应商繁忙");
                            return tools.execute(
                                    invocation.getArgument(0),
                                    invocation.getArgument(1),
                                    invocation.getArgument(2),
                                    invocation.getArgument(3),
                                    invocation.getArgument(4),
                                    invocation.getArgument(5));
                        })
                .when(boundary)
                .execute(
                        any(Actor.class),
                        anyString(),
                        any(TripInput.class),
                        any(ToolCall.class),
                        anyMap(),
                        anyString());
        service.tick();
        RunView failed = service.get(actor, run.id());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("TEST_SUPPLIER_BUSY");
        assertThat(failed.completedSteps()).isEqualTo(1);
        RunView waiting = advance(service, service.retry(actor, run.id()));
        assertThat(waiting.completedSteps()).isEqualTo(5);
        assertThat(waiting.steps().getFirst()).isEqualTo(committed);
        assertThat(waiting.steps()).hasSize(6);
        assertThat(waiting.decisionCount()).isGreaterThan(failed.decisionCount());
        service.cancel(actor, run.id());
    }

    @Test
    void maximumStepsStopsExecutionBeforeAdditionalToolCall() {
        var service = service(tools, repository, 2, 18, 5000);
        RunView run = start(service);
        service.tick();
        service.tick();
        service.tick();
        RunView failed = service.get(actor, run.id());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("TASK_STEP_LIMIT");
        assertThat(failed.completedSteps()).isEqualTo(2);
        assertThat(failed.steps()).hasSize(2);
        assertThat(trips.get(actor, run.tripId()).plans).isEmpty();
    }

    @Test
    void decisionBudgetSurvivesRetryInsteadOfResetting() {
        var service = service(tools, repository, 8, 2, 5000);
        RunView run = start(service);
        service.tick();
        service.tick();
        service.tick();
        RunView failed = service.get(actor, run.id());
        assertThat(failed.errorCode()).isEqualTo("TASK_DECISION_LIMIT");
        assertThat(failed.decisionCount()).isEqualTo(2);
        service.retry(actor, run.id());
        service.tick();
        RunView retried = service.get(actor, run.id());
        assertThat(retried.status()).isEqualTo(RunStatus.FAILED);
        assertThat(retried.errorCode()).isEqualTo("TASK_DECISION_LIMIT");
        assertThat(retried.decisionCount()).isEqualTo(2);
        assertThat(retried.steps()).isEqualTo(failed.steps());
    }

    @Test
    void toolTimeoutFailsTaskAndCancelsTheUnderlyingFuture() throws Exception {
        var boundary = spy(tools);
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        doAnswer(
                        invocation -> {
                            entered.countDown();
                            try {
                                new CountDownLatch(1).await();
                                throw new AssertionError("未释放的门闩不应自行返回");
                            } catch (InterruptedException ex) {
                                interrupted.countDown();
                                Thread.currentThread().interrupt();
                                throw ex;
                            }
                        })
                .when(boundary)
                .execute(
                        any(Actor.class),
                        anyString(),
                        any(TripInput.class),
                        any(ToolCall.class),
                        anyMap(),
                        anyString());
        var service = service(boundary, repository, 8, 18, 100);
        RunView run = start(service);
        service.tick();
        assertThat(entered.getCount()).isZero();
        assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
        RunView failed = service.get(actor, run.id());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("TOOL_TIMEOUT");
        assertThat(failed.completedSteps()).isZero();
        assertThat(failed.steps().getFirst().status()).isEqualTo("FAILED");
    }

    @Test
    void expiredAttemptFailsWithoutRunningMoreTools() {
        var service = service(tools, repository, 8, 18, 5000);
        RunView run = start(service);
        service.tick();
        transaction.executeWithoutResult(
                status -> {
                    Checkpoint checkpoint = repository.get(actor, run.id(), true);
                    checkpoint.deadlineAt = Instant.EPOCH;
                    repository.save(checkpoint, null, 0);
                });
        service.tick();
        RunView failed = service.get(actor, run.id());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("TASK_TIMEOUT");
        assertThat(failed.completedSteps()).isEqualTo(1);
        assertThat(failed.steps()).hasSize(1);
    }

    @Test
    void receiptFailureRollsBackPlansEventsAndReceiptTogether() {
        // 只替换故障注入边界，避免 spy Spring 异常转换代理；仍共享真实连接池和事务。
        var boundary = spy(new AgentRunRepository(jdbc, json));
        doAnswer(
                        invocation -> {
                            repository.recordEffect(
                                    invocation.getArgument(0), invocation.getArgument(1));
                            throw new BusinessException(503, "TEST_RECEIPT_WRITE", "测试回执故障");
                        })
                .when(boundary)
                .recordEffect(any(Checkpoint.class), anyInt());
        var failingService = service(tools, boundary, 8, 18, 5000);
        RunView waiting = advance(failingService, start(failingService));
        Trip before = trips.get(actor, waiting.tripId());
        assertThatThrownBy(() -> failingService.confirm(actor, waiting.id()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        exception -> assertThat(exception.code).isEqualTo("TEST_RECEIPT_WRITE"));
        Trip unchanged = trips.get(actor, waiting.tripId());
        assertThat(unchanged.version).isEqualTo(before.version);
        assertThat(unchanged.events).isEqualTo(before.events);
        assertThat(unchanged.plans).isEmpty();
        assertThat(failingService.get(actor, waiting.id())).isEqualTo(waiting);
        assertThat(repository.effectVersion(repository.get(actor, waiting.id(), false))).isNull();
        var recoveredService = service(tools, repository, 8, 18, 5000);
        assertThat(recoveredService.confirm(actor, waiting.id()).status())
                .isEqualTo(RunStatus.SUCCEEDED);
        recoveredService.confirm(actor, waiting.id());
        assertThat(trips.get(actor, waiting.tripId()).version).isEqualTo(before.version + 1);
        assertThat(repository.effectVersion(repository.get(actor, waiting.id(), false)))
                .isEqualTo(before.version + 1);
    }

    private AgentRunService service(
            AgentToolRegistry registry,
            AgentRunRepository taskRepository,
            int maxSteps,
            int maxDecisions,
            long stepTimeoutMillis) {
        var service =
                new AgentRunService(
                        taskRepository,
                        trips,
                        auth,
                        registry,
                        transaction,
                        governance,
                        hooks,
                        resultStore,
                        capabilities,
                        "DEMO",
                        maxSteps,
                        maxDecisions,
                        60000,
                        stepTimeoutMillis);
        services.add(service);
        return service;
    }

    private RunView start(AgentRunService service) {
        LocalDate departureDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(3);
        Trip trip =
                trips.create(
                        actor,
                        new TripInput(
                                "杭州",
                                "上海",
                                departureDate,
                                departureDate.plusDays(2),
                                "客户项目验收与交付沟通",
                                300000,
                                ""));
        return service.start(
                actor, trip.id, new StartInput(trip.version, UUID.randomUUID().toString()));
    }

    private RunView advance(AgentRunService service, RunView run) {
        for (int step = 0; step < 30; step++) {
            service.tick();
            RunView current = service.get(actor, run.id());
            if (current.status() == RunStatus.WAITING_USER) return current;
            assertThat(current.status())
                    .withFailMessage("任务提前结束：%s", current)
                    .isNotIn(RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.SUCCEEDED);
        }
        throw new AssertionError("任务未进入 WAITING_USER: " + service.get(actor, run.id()));
    }

    private void blockFirstTool(
            AgentToolRegistry boundary,
            AtomicBoolean blockOnce,
            CountDownLatch entered,
            CountDownLatch release) {
        doAnswer(
                        invocation -> {
                            if (blockOnce.getAndSet(false)) {
                                entered.countDown();
                                if (!release.await(5, TimeUnit.SECONDS))
                                    throw new AssertionError("测试未释放工具");
                            }
                            return tools.execute(
                                    invocation.getArgument(0),
                                    invocation.getArgument(1),
                                    invocation.getArgument(2),
                                    invocation.getArgument(3),
                                    invocation.getArgument(4),
                                    invocation.getArgument(5));
                        })
                .when(boundary)
                .execute(
                        any(Actor.class),
                        anyString(),
                        any(TripInput.class),
                        any(ToolCall.class),
                        anyMap(),
                        anyString());
    }
}

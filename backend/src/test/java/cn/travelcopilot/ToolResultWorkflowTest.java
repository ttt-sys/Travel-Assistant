package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.UUID;

/** 真实任务状态机验证对象外置、失败恢复、事务外I/O和下载权限。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:tool-result;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.context.redis-enabled=false",
            "travel.tool-results.mode=LOCAL",
            "travel.tool-results.inline-limit-bytes=256",
            "travel.tool-results.directory=./target/test-tool-results"
        })
@AutoConfigureMockMvc
class ToolResultWorkflowTest {
    @Autowired RuntimeGovernance governance;
    @Autowired AgentRunService tasks;
    @Autowired AgentRunRepository repository;
    @Autowired TripService trips;
    @Autowired AuthService auth;
    @Autowired AgentToolRegistry tools;
    @Autowired ExecutionHooks hooks;
    @Autowired ToolResultStore store;
    @Autowired CapabilityGovernance capabilities;
    @Autowired TransactionTemplate transaction;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @TempDir Path directory;
    Actor employee;

    @BeforeEach
    void setup() {
        employee = auth.actor(token("employee", "demo"));
    }

    private String token(String user, String org) {
        return "Bearer " + auth.login(new Login(user, "Travel@2026", org)).get("token");
    }

    private RunView start(AgentRunService service) {
        LocalDate date = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(3);
        var trip =
                trips.create(
                        employee,
                        new TripInput("杭州", "上海", date, date.plusDays(2), "客户项目验收", 300000, ""));
        return service.start(
                employee, trip.id, new StartInput(trip.version, UUID.randomUUID().toString()));
    }

    private RunView advance(AgentRunService service, RunView run) {
        for (int step = 0; step < 15; step++) {
            service.tick();
            var current = service.get(employee, run.id());
            if (current.status() == RunStatus.WAITING_USER) return current;
            assertThat(current.status()).isIn(RunStatus.QUEUED, RunStatus.RUNNING);
        }
        throw new AssertionError("Task did not finish");
    }

    @Test
    void checkpointStoresOnlyReferencesAndOwnerCanReadResults() throws Exception {
        var run = advance(tasks, start(tasks));
        var checkpoint = repository.get(employee, run.id(), false);
        assertThat(checkpoint.results.get("calculate_budget").has("$toolResult")).isTrue();
        assertThat(tasks.result(employee, run.id(), "calculate_budget").has("plans")).isTrue();
        String snapshot =
                jdbc.queryForObject(
                        "SELECT result_json FROM agent_step WHERE run_id=? AND"
                                + " tool_name='calculate_budget' AND status='SUCCEEDED'",
                        String.class,
                        run.id());
        assertThat(snapshot).contains("$toolResult").doesNotContain("offers");
        assertThat(json.writeValueAsString(run)).doesNotContain("$toolResult", "sha256");
        String path = "/api/agent-runs/" + run.id() + "/results/calculate_budget";
        var response =
                mvc.perform(get(path).header("Authorization", token("employee", "demo")))
                        .andReturn()
                        .getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(mvc.perform(get(path)).andReturn().getResponse().getStatus()).isEqualTo(401);
        assertThat(
                        mvc.perform(get(path).header("Authorization", token("colleague", "demo")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(404);
        assertThat(
                        mvc.perform(
                                        get(path)
                                                .header(
                                                        "Authorization",
                                                        token("employee_b", "partner")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(404);
        assertThat(
                        mvc.perform(get(path).header("Authorization", token("manager", "demo")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(403);
        assertThat(tasks.confirm(employee, run.id()).status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void objectWriteFailureDoesNotCommitSuccessAndRecoveryReusesCompletedSteps() {
        var realObjects = new LocalToolResultObjects(directory);
        var failWrites = new java.util.concurrent.atomic.AtomicBoolean(true);
        ToolResultObjects boundary =
                new ToolResultObjects() {
                    public void put(String key, byte[] bytes) {
                        assertThat(
                                        org.springframework.transaction.support
                                                .TransactionSynchronizationManager
                                                .isActualTransactionActive())
                                .isFalse();
                        if (failWrites.get())
                            throw new BusinessException(
                                    503, "TOOL_RESULT_STORAGE", "test unavailable");
                        realObjects.put(key, bytes);
                    }

                    public byte[] read(String key) {
                        assertThat(
                                        org.springframework.transaction.support
                                                .TransactionSynchronizationManager
                                                .isActualTransactionActive())
                                .isFalse();
                        return realObjects.read(key);
                    }
                };
        var customStore = new ToolResultStore(json, "LOCAL", 256, boundary, null);
        var service =
                new AgentRunService(
                        repository,
                        trips,
                        auth,
                        tools,
                        transaction,
                        governance,
                        hooks,
                        customStore,
                        capabilities,
                        "DEMO",
                        8,
                        18,
                        60000,
                        5000);
        try {
            var run = start(service);
            for (int step = 0;
                    step < 10 && service.get(employee, run.id()).status() != RunStatus.FAILED;
                    step++) service.tick();
            var failed = service.get(employee, run.id());
            assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
            assertThat(failed.errorCode()).isEqualTo("TOOL_RESULT_STORAGE");
            var completed = repository.get(employee, run.id(), false).results;
            failWrites.set(false);
            service.retry(employee, run.id());
            var waiting = advance(service, run);
            var recovered = repository.get(employee, run.id(), false).results;
            assertThat(recovered.entrySet()).containsAll(completed.entrySet());
            assertThat(waiting.completedSteps()).isEqualTo(5);
            assertThat(trips.get(employee, run.tripId()).plans).isEmpty();
            service.cancel(employee, run.id());
        } finally {
            service.close();
        }
    }

    @Test
    void corruptObjectFailsTaskWithoutRerunningSuccessfulTool() throws Exception {
        var run = start(tasks);
        Checkpoint checkpoint = null;
        for (int step = 0; step < 6; step++) {
            tasks.tick();
            checkpoint = repository.get(employee, run.id(), false);
            if (checkpoint.results.values().stream().anyMatch(value -> value.has("$toolResult")))
                break;
        }
        var reference =
                checkpoint.results.values().stream()
                        .filter(value -> value.has("$toolResult"))
                        .findFirst()
                        .orElseThrow();
        Path object =
                Path.of("./target/test-tool-results")
                        .resolve(reference.path("$toolResult").path("key").asText());
        byte[] original = java.nio.file.Files.readAllBytes(object);
        int completed = checkpoint.results.size();
        java.nio.file.Files.writeString(object, "{\"broken\":true}");
        tasks.tick();
        var failed = tasks.get(employee, run.id());
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(failed.errorCode()).isEqualTo("TOOL_RESULT_CORRUPT");
        assertThat(failed.completedSteps()).isEqualTo(completed);
        java.nio.file.Files.write(object, original);
        tasks.retry(employee, run.id());
        assertThat(advance(tasks, run).completedSteps()).isEqualTo(5);
        tasks.cancel(employee, run.id());
    }
}

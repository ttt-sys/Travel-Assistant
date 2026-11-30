package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.travelcopilot.Models.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;

/** 工作台真实SQL分页、权限范围、统计口径及HTTP追踪回归；事务回滚避免污染持久测试库。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:workspace;MODE=MySQL;DB_CLOSE_DELAY=-1}",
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
@Transactional
class WorkspaceWorkflowTest {
    @Autowired TripService trips;
    @Autowired TripRepository repository;
    @Autowired WorkspaceRepository workspace;
    @Autowired AgentRunService runs;
    @Autowired AuthService auth;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    Actor employee;
    String employeeToken;

    String token(String name, String org) {
        return "Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token");
    }

    Actor actor(String name) {
        return auth.actor(token(name, "demo"));
    }

    @BeforeEach
    void setup() {
        employeeToken = token("employee", "demo");
        employee = auth.actor(employeeToken);
    }

    Trip fixture(Actor owner, String purpose) {
        LocalDate start = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(10);
        return trips.create(
                owner, new TripInput("杭州", "上海", start, start.plusDays(1), purpose, 200000, ""));
    }

    String planning(Trip trip) {
        return runs.start(
                        employee,
                        trip.id,
                        new AgentRunModels.StartInput(trip.version, UUID.randomUUID().toString()))
                .id();
    }

    @Test
    void searchFiltersBeforePaginationAndEscapesWildcards() {
        String marker = "分页" + UUID.randomUUID();
        for (int index = 0; index < 51; index++) fixture(employee, marker + "-" + index);
        var first = repository.search(employee, 0, "ALL", marker);
        var second = repository.search(employee, 1, "ALL", marker);
        assertThat(first.total()).isEqualTo(51);
        assertThat(first.items()).hasSize(50);
        assertThat(second.items()).hasSize(1);
        assertThat(first.items().stream().map(trip -> trip.id))
                .doesNotContain(second.items().getFirst().id);
        assertThat(repository.search(employee, 0, "ALL", marker + "-50").items()).hasSize(1);
        fixture(employee, marker + "%_!");
        assertThat(repository.search(employee, 0, "ALL", marker + "%_!").total()).isEqualTo(1);
    }

    @Test
    void searchMaintainsEmployeeDepartmentOrganizationAndAdminBoundaries() {
        String marker = "范围" + UUID.randomUUID();
        Trip own = fixture(employee, marker);
        Trip colleague = fixture(actor("colleague"), marker);
        Actor partner = auth.actor(token("employee_b", "partner"));
        fixture(partner, marker);
        assertThat(repository.search(employee, 0, "ALL", marker).items())
                .extracting(trip -> trip.id)
                .containsExactly(own.id);
        assertThat(repository.search(actor("finance"), 0, "ALL", marker).items()).hasSize(2);
        Actor manager = actor("manager");
        assertThat(repository.search(manager, 0, "ALL", marker).items())
                .allMatch(trip -> trip.departmentId.equals(manager.departmentId()));
        assertThat(
                        repository.search(manager, 0, "ALL", marker).items().stream()
                                .map(trip -> trip.id))
                .contains(own.id);
        assertThatThrownBy(() -> repository.search(actor("admin"), 0, "ALL", marker))
                .isInstanceOfSatisfying(
                        BusinessException.class, ex -> assertThat(ex.status).isEqualTo(403));
        jdbc.update("UPDATE travel_application SET status='SUBMITTED' WHERE id=?", own.id);
        assertThat(repository.search(manager, 0, "PENDING", marker).items())
                .extracting(trip -> trip.id)
                .containsExactly(own.id);
        assertThat(repository.search(employee, 0, "PENDING", marker).items()).isEmpty();
        jdbc.update(
                "UPDATE travel_application SET status='EXPENSE_SUBMITTED' WHERE id=?",
                colleague.id);
        assertThat(repository.search(actor("finance"), 0, "PENDING", marker).items())
                .extracting(trip -> trip.id)
                .containsExactly(colleague.id);
    }

    @Test
    void taskPaginationAndCountsDoNotDependOnCurrentPage() {
        Trip trip = fixture(employee, "任务分页");
        String firstId = planning(trip);
        // 不需要制造26份行程输入；索引读取的关系列保持有效，JSON快照复制自已创建的真实任务。
        for (int index = 0; index < 25; index++) {
            jdbc.update(
                    "INSERT INTO"
                        + " agent_run(id,organization_id,owner_id,trip_id,trip_version,request_id,status,lease_until_ms,updated_at_ms,snapshot_json)"
                        + " SELECT ?,organization_id,owner_id,trip_id,?,?,?,0,?,snapshot_json FROM"
                        + " agent_run WHERE id=?",
                    UUID.randomUUID().toString(),
                    index + 1,
                    UUID.randomUUID().toString(),
                    index == 0 ? "FAILED" : "SUCCEEDED",
                    (long) index,
                    firstId);
        }
        var records = workspace.tasks(employee, 0, "ALL", trip.id).records();
        var next = workspace.tasks(employee, 1, "ALL", trip.id).records();
        assertThat(records.total()).isEqualTo(26);
        assertThat(records.items()).hasSize(25);
        assertThat(next.items()).hasSize(1);
        assertThat(records.items()).doesNotContain(next.items().getFirst());
        var failed = workspace.tasks(employee, 0, "FAILED", trip.id);
        assertThat(failed.records().items()).hasSize(1);
        assertThat(failed.counts())
                .isEqualTo(workspace.tasks(employee, 1, "ALL", trip.id).counts());
        assertThat(workspace.tasks(employee, 0, "ACTIVE", firstId).records().items()).hasSize(1);
    }

    @Test
    void taskIndexDoesNotExposeOtherOwnersOrOrganizations() {
        Trip trip = fixture(employee, "私有任务");
        String id = planning(trip);
        assertThat(workspace.tasks(employee, 0, "ALL", id).records().items()).hasSize(1);
        for (Actor other :
                List.of(
                        actor("colleague"),
                        actor("manager"),
                        actor("finance"),
                        auth.actor(token("employee_b", "partner")))) {
            assertThat(workspace.tasks(other, 0, "ALL", id).records().items()).isEmpty();
        }
        assertThatThrownBy(() -> workspace.tasks(actor("admin"), 0, "ALL", id))
                .isInstanceOfSatisfying(
                        BusinessException.class, ex -> assertThat(ex.status).isEqualTo(403));
    }

    @Test
    void invalidFiltersAndUnauthenticatedRequestsFailWithTraceHeader() throws Exception {
        mvc.perform(get("/api/workspace/tasks"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("X-Trace-Id"));
        mvc.perform(
                        get("/api/workspace/tasks")
                                .header("Authorization", employeeToken)
                                .param("state", "' OR 1=1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FILTER"));
        mvc.perform(
                        get("/api/workspace/trips")
                                .header("Authorization", employeeToken)
                                .param("page", "-1"))
                .andExpect(status().isBadRequest());
        mvc.perform(
                        get("/api/workspace/trips")
                                .header("Authorization", employeeToken)
                                .param("query", "x".repeat(101)))
                .andExpect(status().isBadRequest());
        String trace =
                mvc.perform(
                                get("/api/workspace/tasks")
                                        .header("Authorization", employeeToken)
                                        .header("X-Trace-Id", "untrusted"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getHeader("X-Trace-Id");
        assertThat(trace).matches("[a-f0-9-]{36}").isNotEqualTo("untrusted");
    }
}

package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.Models.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.*;

/** 真实数据库中的能力授权、交通Skill、检查点恢复与接口隔离。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:capability;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.ai.mode=DEMO",
            "travel.context.redis-enabled=false",
            "travel.tool-results.mode=LOCAL",
            "travel.tool-results.directory=./target/test-tool-results"
        })
@AutoConfigureMockMvc
class CapabilityWorkflowTest {
    @Autowired AuthService auth;
    @Autowired CapabilityGovernance governance;
    @Autowired CapabilityService capabilities;
    @Autowired AgentRunService tasks;
    @Autowired AgentRunRepository repository;
    @Autowired TripService trips;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    Actor employee, admin, other;

    String token(String username, String org) {
        return "Bearer " + auth.login(new Login(username, "Travel@2026", org)).get("token");
    }

    @BeforeEach
    void setup() {
        employee = auth.actor(token("employee", "demo"));
        admin = auth.actor(token("admin", "demo"));
        other = auth.actor(token("employee_b", "partner"));
        jdbc.update("UPDATE capability_setting SET enabled=TRUE");
    }

    @AfterEach
    void restore() {
        jdbc.update("UPDATE capability_setting SET enabled=TRUE");
    }

    Trip trip() {
        LocalDate date = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(7);
        return trips.create(
                employee,
                new TripInput("杭州", "上海", date, date.plusDays(2), "能力治理集成验收", 500000, ""));
    }

    CapabilityGovernance.Setting change(String id, boolean enabled) {
        var setting =
                governance.settings(admin).stream()
                        .filter(item -> item.id().equals(id))
                        .findFirst()
                        .orElseThrow();
        return governance.update(
                admin, id, new CapabilityGovernance.SettingInput(enabled, setting.revision()));
    }

    RunView finish(RunView run) {
        for (int attempt = 0; attempt < 12; attempt++) {
            tasks.tick();
            run = tasks.get(employee, run.id());
            if (run.status() == RunStatus.WAITING_USER) return run;
            assertThat(run.status()).isIn(RunStatus.RUNNING, RunStatus.QUEUED);
        }
        throw new AssertionError("No candidate result");
    }

    @Test
    void flightSkillCreatesEconomyCandidatesAndRequiresConfirmation() {
        Trip trip = trip();
        var run =
                finish(
                        tasks.start(
                                employee,
                                trip.id,
                                new StartInput(
                                        trip.version, UUID.randomUUID().toString(), "flight")));
        assertThat(run.completedSteps()).isEqualTo(5);
        assertThat(run.plans())
                .allSatisfy(
                        plan ->
                                assertThat(
                                                plan.offers().stream()
                                                        .filter(
                                                                offer ->
                                                                        offer.kind()
                                                                                .equals(
                                                                                        "TRANSPORT")))
                                        .allSatisfy(
                                                offer -> assertThat(offer.name()).contains("经济舱")));
        var checkpoint = repository.get(employee, run.id(), false);
        assertThat(checkpoint.skills)
                .extracting(skill -> skill.manifest().id())
                .containsExactly("flight", "hotel");
        assertThat(checkpoint.skills)
                .allSatisfy(skill -> assertThat(skill.instructions()).isNotBlank());
        assertThat(trips.get(employee, trip.id).plans).isEmpty();
        tasks.confirm(employee, run.id());
        var saved = trips.get(employee, trip.id);
        assertThat(saved.plans).anyMatch(Plan::compliant);
        assertThat(saved.status).isEqualTo(Status.DRAFT);
    }

    @Test
    void sameVersionAndRequestCannotSwitchTransportSkill() {
        var trip = trip();
        String request = UUID.randomUUID().toString();
        var run = tasks.start(employee, trip.id, new StartInput(trip.version, request, "rail"));
        assertThat(
                        tasks.start(
                                        employee,
                                        trip.id,
                                        new StartInput(trip.version, request, "rail"))
                                .id())
                .isEqualTo(run.id());
        assertThatThrownBy(
                        () ->
                                tasks.start(
                                        employee,
                                        trip.id,
                                        new StartInput(trip.version, request, "flight")))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("IDEMPOTENCY_CONFLICT"));
        assertThatThrownBy(
                        () ->
                                tasks.start(
                                        employee,
                                        trip.id,
                                        new StartInput(
                                                trip.version,
                                                UUID.randomUUID().toString(),
                                                "flight")))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("SKILL_CONFLICT"));
        tasks.cancel(employee, run.id());
    }

    @Test
    void disabledSkillFailsExecutionWithoutLosingCompletedStepsAndCanResume() {
        var trip = trip();
        var run =
                tasks.start(
                        employee,
                        trip.id,
                        new StartInput(trip.version, UUID.randomUUID().toString()));
        tasks.tick();
        tasks.tick();
        var completed = tasks.get(employee, run.id()).steps();
        change("skill.rail", false);
        tasks.tick();
        assertThat(tasks.get(employee, run.id()).errorCode()).isEqualTo("CAPABILITY_DISABLED");
        assertThat(tasks.get(employee, run.id()).completedSteps()).isEqualTo(2);
        change("skill.rail", true);
        tasks.retry(employee, run.id());
        run = finish(run);
        assertThat(run.steps().subList(0, 2)).isEqualTo(completed);
        tasks.cancel(employee, run.id());
    }

    @Test
    void disablingHotelBlocksNewOvernightTaskAndPendingConfirmation() {
        var trip = trip();
        var run =
                finish(
                        tasks.start(
                                employee,
                                trip.id,
                                new StartInput(trip.version, UUID.randomUUID().toString())));
        change("skill.hotel", false);
        assertThatThrownBy(() -> tasks.confirm(employee, run.id()))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("CAPABILITY_DISABLED"));
        var another = trip();
        assertThatThrownBy(
                        () ->
                                tasks.start(
                                        employee,
                                        another.id,
                                        new StartInput(
                                                another.version, UUID.randomUUID().toString())))
                .isInstanceOf(BusinessException.class);
        assertThat(trips.get(employee, trip.id).plans).isEmpty();
        tasks.cancel(employee, run.id());
    }

    @Test
    void onlyAdminCanToggleOwnOrganizationAndStaleVersionsFail() {
        var initial = governance.settings(admin).getFirst();
        assertThatThrownBy(
                        () ->
                                governance.update(
                                        employee,
                                        initial.id(),
                                        new CapabilityGovernance.SettingInput(
                                                false, initial.revision())))
                .isInstanceOf(BusinessException.class);
        governance.update(
                admin,
                initial.id(),
                new CapabilityGovernance.SettingInput(false, initial.revision()));
        assertThat(governance.settings(other)).allMatch(CapabilityGovernance.Setting::enabled);
        assertThatThrownBy(
                        () ->
                                governance.update(
                                        admin,
                                        initial.id(),
                                        new CapabilityGovernance.SettingInput(
                                                true, initial.revision())))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("STALE_VERSION"));
    }

    @Test
    void capabilityRevisionDetectsDisableThenEnableDuringCall() {
        var observed = governance.authorize(employee, List.of("skill.map"));
        change("skill.map", false);
        change("skill.map", true);
        assertThatThrownBy(() -> governance.recheck(employee, observed))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("CAPABILITY_CHANGED"));
    }

    @Test
    void mapUsesAuthorizedTripAndDoesNotSaveBusinessData() {
        var trip = trip();
        var input = new CapabilityService.CallInput(trip.version, "map.route", null);
        var result = capabilities.execute(employee, trip.id, "map", input);
        assertThat(result.path("straightLineKilometers").asLong()).isBetween(150L, 200L);
        assertThat(trips.get(employee, trip.id).version).isEqualTo(trip.version);
        assertThatThrownBy(() -> capabilities.execute(other, trip.id, "map", input))
                .isInstanceOfSatisfying(
                        BusinessException.class, error -> assertThat(error.status).isEqualTo(404));
        assertThatThrownBy(() -> capabilities.execute(admin, trip.id, "map", input))
                .isInstanceOfSatisfying(
                        BusinessException.class, error -> assertThat(error.status).isEqualTo(403));
        assertThat(governance.calls(employee))
                .anyMatch(
                        log ->
                                log.tripId() != null
                                        && log.tripId().equals(trip.id)
                                        && log.status().equals("SUCCEEDED"));
        assertThat(governance.calls(other)).noneMatch(log -> trip.id.equals(log.tripId()));
    }

    @Test
    void skillWhitelistPreventsCrossNamespaceAndUnknownTools() {
        var trip = trip();
        assertThatThrownBy(
                        () ->
                                capabilities.execute(
                                        employee,
                                        trip.id,
                                        "map",
                                        new CapabilityService.CallInput(
                                                trip.version, "policy.search", "酒店")))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("TOOL_NOT_ALLOWED"));
        assertThatThrownBy(() -> capabilities.probe(employee, "../policy"))
                .isInstanceOf(BusinessException.class);
        change("skill.map", false);
        assertThatThrownBy(
                        () ->
                                capabilities.execute(
                                        employee,
                                        trip.id,
                                        "map",
                                        new CapabilityService.CallInput(
                                                trip.version, "map.route", null)))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        error -> assertThat(error.code).isEqualTo("CAPABILITY_DISABLED"));
    }

    @Test
    void contextLoadsOnlySelectedManifestAndRejectsPathTraversal() {
        var loaded = capabilities.load(employee, "flight");
        assertThat(loaded.manifest().id()).isEqualTo("flight");
        assertThat(loaded.instructions()).contains("经济舱");
        assertThatThrownBy(() -> capabilities.load(employee, "../application.yml"))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void httpRequiresIdentityAndRejectsForgedScope() throws Exception {
        assertThat(mvc.perform(get("/api/capabilities")).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        assertThat(
                        mvc.perform(
                                        put("/api/capabilities/skill.map")
                                                .header("Authorization", token("employee", "demo"))
                                                .contentType("application/json")
                                                .content("{\"enabled\":false,\"revision\":0}"))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(403);
        assertThat(
                        mvc.perform(
                                        put("/api/capabilities/skill.map")
                                                .header("Authorization", token("admin", "demo"))
                                                .contentType("application/json")
                                                .content(
                                                        "{\"enabled\":false,\"revision\":0,\"organizationId\":\"other\"}"))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(400);
    }
}

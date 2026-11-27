package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.CoordinationModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 真实持久化与业务服务协作，禁用定时器以可控步骤验证失败传播和人工写入边界。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:coordination;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false"
        })
@AutoConfigureMockMvc
class CoordinationWorkflowTest {
    @Autowired CoordinationService service;
    @Autowired CoordinationRepository repository;
    @Autowired CoordinationRouter router;
    @Autowired AgentRunService planner;
    @Autowired TripService trips;
    @Autowired AuthService auth;
    @Autowired TransactionTemplate transaction;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    Actor employee;
    String employeeToken;

    @BeforeEach
    void setup() {
        employeeToken = token("employee", "demo");
        employee = auth.actor(employeeToken);
    }

    @ParameterizedTest
    @CsvSource({
        "查状态,L1,STATUS",
        "帮我看看进度,L2,STATUS",
        "帮我规划行程,L2,PLAN",
        "帮我核对审批材料,L2,APPROVAL",
        "整理报销凭证,L2,EXPENSE",
        "规划方案并核对差标,L3,PLAN",
        "改成上午出发便宜一点,L3,REPLAN",
        "帮我自动审批通过,L3,CLARIFY",
        "明天天气怎么样,L3,CLARIFY",
        "改成明天出发,L3,CLARIFY",
        "换酒店,L3,CLARIFY"
    })
    void routesAreExplicitAndDemoClassificationNeverApproves(
            String message, String tier, Intent intent) {
        Route route = router.classify(input(0, message));
        assertThat(route.tier()).isEqualTo(tier);
        assertThat(route.intent()).isEqualTo(intent);
    }

    @Test
    void statusReadsDoNotCreatePlannerTasksOrModifyTrip() {
        Trip trip = create();
        View run = start(trip, "查状态");
        assertThat(run.status()).isEqualTo(State.SUCCEEDED);
        assertThat(run.nodes()).hasSize(1);
        assertThat(planner.list(employee, trip.id)).isEmpty();
        assertThat(trips.get(employee, trip.id).version).isEqualTo(trip.version);
    }

    @Test
    void planningHasDurableDependenciesAndConfirmationWritesExactlyOnce() {
        Trip trip = create();
        View run = finish(start(trip, "规划方案并核对差标"));
        assertThat(run.status()).isEqualTo(State.WAITING_USER);
        assertThat(run.nodes()).hasSize(3);
        assertThat(run.nodes().get(1).parentId).isEqualTo(run.nodes().getFirst().id);
        assertThat(run.nodes().get(2).dependsOn).containsExactly(run.nodes().get(1).id);
        assertThat(run.nodes().get(2).output.summary()).contains("经理");
        assertThat(run.plans()).hasSizeGreaterThan(2);
        assertThat(trips.get(employee, trip.id).plans).isEmpty();
        View saved = service.confirm(employee, run.id(), run.revision());
        assertThat(saved.status()).isEqualTo(State.SUCCEEDED);
        Trip updated = trips.get(employee, trip.id);
        assertThat(updated.status).isEqualTo(Status.DRAFT);
        assertThat(updated.selectedPlanId).isNull();
        service.confirm(employee, run.id(), run.revision());
        assertThat(trips.get(employee, trip.id).version).isEqualTo(updated.version);
        assertThat(saved.nodes()).allMatch(node -> node.modelCalls == 0 && node.costCents == 0);
    }

    @Test
    void replanWaitsForChangeConfirmationAndKeepsOriginalApproval() {
        Trip original = trips.plan(employee, create().id, 0);
        original =
                trips.select(
                        employee,
                        original.id,
                        new Selection(original.version, original.plans.getFirst().id()));
        original = trips.submit(employee, original.id, original.version);
        Trip submitted = original;
        View proposed = start(original, "改成上午出发便宜一点");
        assertThat(proposed.status()).isEqualTo(State.WAITING_CONFIRMATION);
        assertThat(proposed.workTripId()).isEqualTo(original.id);
        assertThat(proposed.proposedRequest().departurePeriod()).isEqualTo(DeparturePeriod.MORNING);
        View accepted = service.confirm(employee, proposed.id(), proposed.revision());
        assertThat(accepted.workTripId()).isNotEqualTo(original.id);
        assertThat(trips.get(employee, original.id).status).isEqualTo(Status.SUBMITTED);
        assertThat(trips.get(employee, original.id).version).isEqualTo(submitted.version);
        View ready = finish(accepted);
        assertThat(ready.plans())
                .allMatch(plan -> plan.offers().getFirst().detail().contains("08:00"));
        service.confirm(employee, ready.id(), ready.revision());
        Trip replacement = trips.get(employee, ready.workTripId());
        assertThat(replacement.status).isEqualTo(Status.DRAFT);
        assertThat(replacement.approvedPlan).isNull();
    }

    @Test
    void unavailableHotelIsExcludedWithoutRewritingFinishedQueries() {
        Trip trip = create();
        View first = finish(start(trip, "规划行程"));
        service.confirm(employee, first.id(), first.revision());
        trip = trips.get(employee, trip.id);
        String hotelId =
                trip.plans.getFirst().offers().stream()
                        .filter(offer -> offer.kind().equals("HOTEL"))
                        .findFirst()
                        .orElseThrow()
                        .id();
        StartInput input =
                new StartInput(
                        trip.version,
                        UUID.randomUUID().toString(),
                        "酒店库存不足，重新规划",
                        first.id(),
                        null,
                        null,
                        List.of(hotelId));
        View second = service.start(employee, trip.id, input);
        assertThat(second.parentRunId()).isEqualTo(first.id());
        assertThat(second.generation()).isEqualTo(1);
        second = finish(service.confirm(employee, second.id(), second.revision()));
        assertThat(second.plans())
                .isNotEmpty()
                .allMatch(
                        plan ->
                                plan.offers().stream()
                                        .noneMatch(offer -> hotelId.equals(offer.id())));
        service.confirm(employee, second.id(), second.revision());
        assertThat(trips.get(employee, second.workTripId()).plans)
                .allMatch(
                        plan ->
                                plan.offers().stream()
                                        .noneMatch(offer -> hotelId.equals(offer.id())));
        assertThat(service.get(employee, first.id()).status()).isEqualTo(State.SUCCEEDED);
    }

    @Test
    void advisorsCannotWriteApprovalAndExpenseMissingFieldsAreVisible() {
        Trip trip = trips.plan(employee, create().id, 0);
        Actor manager = auth.actor(token("manager", "demo"));
        View approval = service.start(manager, trip.id, input(trip.version, "核对审批材料"));
        service.tick();
        service.tick();
        assertThat(service.get(manager, approval.id()).nodes().get(1).output.summary())
                .contains("经理");
        assertThat(trips.get(employee, trip.id).status).isEqualTo(Status.DRAFT);
        Actor finance = auth.actor(token("finance", "demo"));
        View expense = service.start(finance, trip.id, input(trip.version, "整理报销凭证"));
        service.tick();
        service.tick();
        assertThat(service.get(finance, expense.id()).nodes().get(1).output.findings())
                .extracting(Finding::code)
                .contains("BOOKING_REQUIRED", "EXPENSE_ITEMS_REQUIRED");
        assertBusiness(403, () -> service.confirm(manager, approval.id(), approval.revision()));
        assertBusiness(403, () -> service.start(finance, trip.id, input(trip.version, "核对审批材料")));
    }

    @Test
    void httpAuthenticationIsolationAndForgedFieldsAreRejected() throws Exception {
        Trip trip = create();
        View run = start(trip, "查状态");
        assertThat(
                        mvc.perform(get("/api/coordination-runs/" + run.id()))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(401);
        assertThat(
                        mvc.perform(
                                        get("/api/coordination-runs/" + run.id())
                                                .header(
                                                        "Authorization",
                                                        token("employee_b", "partner")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(404);
        assertThat(
                        mvc.perform(
                                        get("/api/coordination-runs/" + run.id())
                                                .header("Authorization", token("manager", "demo")))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(404);
        var body = json.valueToTree(input(trip.version, "规划行程"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) body).put("approved", true);
        assertThat(
                        mvc.perform(
                                        post("/api/trips/" + trip.id + "/coordination-runs")
                                                .header("Authorization", employeeToken)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .content(json.writeValueAsBytes(body)))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(400);
    }

    @Test
    void idempotentConcurrentStartAndPayloadConflict() throws Exception {
        Trip trip = create();
        StartInput input = input(trip.version, "查状态");
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<View> action =
                    () -> {
                        assertThat(gate.await(5, TimeUnit.SECONDS)).isTrue();
                        return service.start(employee, trip.id, input);
                    };
            var first = executor.submit(action);
            var second = executor.submit(action);
            gate.countDown();
            assertThat(first.get(15, TimeUnit.SECONDS).id())
                    .isEqualTo(second.get(15, TimeUnit.SECONDS).id());
        }
        assertBusiness(
                409,
                () ->
                        service.start(
                                employee,
                                trip.id,
                                new StartInput(
                                        trip.version,
                                        input.requestId(),
                                        "规划行程",
                                        null,
                                        null,
                                        null,
                                        null)));
    }

    @Test
    void cancelledRootCannotCommitLateChildResults() {
        Trip trip = create();
        View run = start(trip, "规划行程");
        service.tick();
        run = service.get(employee, run.id());
        String childId = run.nodes().get(1).plannerRunId;
        service.cancel(employee, run.id());
        for (int i = 0; i < 8; i++) planner.tick();
        service.tick();
        assertThat(planner.get(employee, childId).status())
                .isEqualTo(AgentRunModels.RunStatus.CANCELLED);
        assertThat(trips.get(employee, trip.id).plans).isEmpty();
        View cancelled = run;
        assertBusiness(409, () -> service.confirm(employee, cancelled.id(), cancelled.revision()));
    }

    @Test
    void childFailurePropagatesAndSkipsDependentApproval() {
        Trip trip = create();
        View run = start(trip, "规划行程");
        service.tick();
        run = service.get(employee, run.id());
        planner.cancel(employee, run.nodes().get(1).plannerRunId);
        service.tick();
        View failed = service.get(employee, run.id());
        assertThat(failed.status()).isEqualTo(State.FAILED);
        assertThat(failed.errorCode()).isEqualTo("CHILD_FAILED");
        assertThat(failed.nodes().get(2).attempts).isZero();
    }

    @Test
    void deadlineAndStaleTripFailWithoutWritingCandidates() {
        Trip trip = create();
        View run = start(trip, "规划行程");
        transaction.executeWithoutResult(
                tx -> {
                    Run stored = repository.get(employee, run.id(), true);
                    stored.nodes.getFirst().startedAtMs = 0L;
                    repository.save(stored, 1);
                });
        service.tick();
        assertThat(service.get(employee, run.id()).errorCode()).isEqualTo("COORDINATION_TIMEOUT");
        View stale = start(trip, "改成上午出发");
        trips.edit(employee, trip.id, trip.version, trip.request);
        assertBusiness(409, () -> service.confirm(employee, stale.id(), stale.revision()));
    }

    @Test
    void dependencyCheckpointsSurviveRepositoryReloadWithoutRepeatingChild() {
        Trip trip = create();
        View run = start(trip, "规划行程");
        service.tick();
        String childId = service.get(employee, run.id()).nodes().get(1).plannerRunId;
        for (int i = 0; i < 8; i++) planner.tick();
        service.tick();
        View restored = service.get(employee, run.id());
        assertThat(restored.nodes().get(1).status).isEqualTo(State.SUCCEEDED);
        service.tick();
        service.tick();
        View finished = service.get(employee, run.id());
        assertThat(finished.nodes().get(1).plannerRunId).isEqualTo(childId);
        assertThat(planner.list(employee, trip.id)).hasSize(1);
        assertThat(finished.nodes().get(1).attempts).isEqualTo(1);
    }

    @Test
    void missingAlternativesFailExplicitlyAndUnknownOfferCannotBeInjected() {
        Trip trip = trips.plan(employee, create().id, 0);
        assertBusiness(
                422,
                () ->
                        service.start(
                                employee,
                                trip.id,
                                new StartInput(
                                        trip.version,
                                        UUID.randomUUID().toString(),
                                        "换酒店",
                                        null,
                                        null,
                                        null,
                                        List.of("forged"))));
    }

    @Test
    void localReplanPreservesQueryCheckpointAndAppendsDependentReview() {
        Trip trip = create();
        View first = finish(start(trip, "规划行程"));
        Node planning = first.nodes().get(1);
        var checkpoint = planner.get(employee, planning.plannerRunId);
        View replacement =
                service.reviseCandidates(
                        employee,
                        first.id(),
                        new ReplanInput(first.revision(), List.of("hotel-0"), "模拟库存不足，排除第一家酒店"));
        assertThat(replacement.nodes()).hasSize(4);
        assertThat(replacement.plans())
                .allMatch(
                        plan ->
                                plan.offers().stream()
                                        .noneMatch(offer -> offer.id().equals("hotel-0")));
        replacement = finish(replacement);
        assertThat(planner.get(employee, planning.plannerRunId).steps())
                .isEqualTo(checkpoint.steps());
        assertThat(replacement.planChanges()).hasSize(1);
        assertThat(replacement.nodes().get(1).attempts).isEqualTo(1);
        assertThat(replacement.nodes().getLast().dependsOn).containsExactly(planning.id);
        service.confirm(employee, replacement.id(), replacement.revision());
        assertThat(trips.get(employee, trip.id).plans).hasSize(6);
        View finalRun = replacement;
        assertBusiness(
                409,
                () ->
                        service.reviseCandidates(
                                employee,
                                finalRun.id(),
                                new ReplanInput(
                                        finalRun.revision(), List.of("hotel-1"), "不能修改已保存候选")));
    }

    @Test
    void removingEveryAlternativeRollsBackPlanRevision() {
        View first = finish(start(create(), "规划行程"));
        assertBusiness(
                422,
                () ->
                        service.reviseCandidates(
                                employee,
                                first.id(),
                                new ReplanInput(
                                        first.revision(),
                                        List.of("hotel-0", "hotel-1", "hotel-2"),
                                        "所有酒店无库存")));
        View after = service.get(employee, first.id());
        assertThat(after.revision()).isEqualTo(first.revision());
        assertThat(after.plans()).hasSize(9);
        assertThat(after.planChanges()).isEmpty();
    }

    @Test
    void anotherEntrySavingDifferentCandidatesCannotMasqueradeAsSubsetConfirmation() {
        View run = finish(start(create(), "规划行程"));
        String childId = run.nodes().get(1).plannerRunId;
        View revised =
                finish(
                        service.reviseCandidates(
                                employee,
                                run.id(),
                                new ReplanInput(run.revision(), List.of("hotel-2"), "酒店无房")));
        planner.confirm(employee, childId);
        assertBusiness(409, () -> service.confirm(employee, revised.id(), revised.revision()));
        assertThat(service.get(employee, revised.id()).status()).isEqualTo(State.WAITING_USER);
    }

    private Trip create() {
        LocalDate day = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(10);
        return trips.create(
                employee, new TripInput("杭州", "上海", day, day.plusDays(2), "第六阶段协作验收", 200000, ""));
    }

    private View start(Trip trip, String message) {
        return service.start(employee, trip.id, input(trip.version, message));
    }

    private StartInput input(int version, String message) {
        return new StartInput(
                version, UUID.randomUUID().toString(), message, null, null, null, null);
    }

    private View finish(View initial) {
        View run = initial;
        for (int i = 0;
                i < 25 && (run.status() == State.QUEUED || run.status() == State.RUNNING);
                i++) {
            service.tick();
            planner.tick();
            run = service.get(employee, run.id());
        }
        assertThat(run.status()).withFailMessage(run.message()).isEqualTo(State.WAITING_USER);
        return run;
    }

    private String token(String name, String org) {
        return "Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token");
    }

    private void assertBusiness(int status, Runnable operation) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        BusinessException.class, ex -> assertThat(ex.status).isEqualTo(status));
    }
}

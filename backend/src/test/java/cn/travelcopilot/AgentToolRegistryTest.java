package cn.travelcopilot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import cn.travelcopilot.AgentToolRegistry.ToolCall;
import cn.travelcopilot.ConversationModels.DeparturePeriod;
import cn.travelcopilot.ConversationModels.PricePreference;
import cn.travelcopilot.Models.Actor;
import cn.travelcopilot.Models.Plan;
import cn.travelcopilot.Models.Role;
import cn.travelcopilot.Models.Trip;
import cn.travelcopilot.Models.TripInput;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 验证受控工具的参数、金额和检查点契约；资源读取边界使用内存替身，不调用外部供应商。 */
class AgentToolRegistryTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Actor employee =
            new Actor(
                    "employee",
                    "employee",
                    "测试员工",
                    Role.EMPLOYEE,
                    "org",
                    "demo",
                    "测试组织",
                    "dept",
                    "测试部门");

    @Test
    void combinesThreeTransportAndThreeHotelQuotesIntoNineDistinctPlans() {
        TripInput request = request(2, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Map<String, JsonNode> results = finish(registry, request);
        List<Plan> plans = registry.plans(results);

        assertThat(results.keySet())
                .containsExactly(
                        "get_application",
                        "read_policy",
                        "search_transport",
                        "search_hotels",
                        "calculate_budget");
        assertThat(plans).hasSize(9);
        assertThat(plans.stream().map(Plan::id).distinct()).hasSize(9);
        assertThat(plans.getFirst().totalCents()).isEqualTo(81600);
        assertThat(plans.getLast().totalCents()).isEqualTo(107600);
        assertThat(plans).allMatch(Plan::compliant);
        assertThat(registry.nextCall(request, results)).isNull();
    }

    @Test
    void sameDayTripSkipsHotelQueryAndHasOnlyTransportOffers() {
        TripInput request = request(0, 100000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Map<String, JsonNode> results = finish(registry, request);
        assertThat(results).doesNotContainKey("search_hotels");
        assertThat(registry.plans(results))
                .hasSize(3)
                .allSatisfy(
                        plan -> {
                            assertThat(plan.offers())
                                    .hasSize(2)
                                    .allMatch(offer -> offer.kind().equals("TRANSPORT"));
                        });
    }

    @Test
    void morningAndLowestConstraintsUseQueryResultsAndKeepOnlyCheapestCombination() {
        TripInput request = request(2, 100000, DeparturePeriod.MORNING, PricePreference.LOWEST);
        AgentToolRegistry registry = registry(request);
        List<Plan> plans = registry.plans(finish(registry, request));
        assertThat(plans).hasSize(1);
        assertThat(plans.getFirst().totalCents()).isEqualTo(81600);
        assertThat(plans.getFirst().offers().getFirst().detail()).contains("08:00");
        assertThat(plans.getFirst().reason()).contains("未计算酒店距离");
    }

    @Test
    void afternoonConstraintAppliesToEveryOutgoingQuote() {
        TripInput request = request(1, 200000, DeparturePeriod.AFTERNOON, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        assertThat(registry.plans(finish(registry, request)))
                .allSatisfy(
                        plan ->
                                assertThat(plan.offers().getFirst().detail())
                                        .containsAnyOf("13:00", "14:30", "16:00"));
    }

    @Test
    void overBudgetPlansRemainVisibleButAreNotCompliant() {
        TripInput request = request(2, 80000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        assertThat(registry.plans(finish(registry, request)))
                .hasSize(9)
                .allSatisfy(
                        plan -> {
                            assertThat(plan.compliant()).isFalse();
                            assertThat(plan.violations()).containsExactly("方案总额超过申请预算");
                        });
    }

    @Test
    void registryOnlyExposesReadOnlyToolsWithClosedSchemas() {
        AgentToolRegistry registry =
                registry(request(1, 200000, DeparturePeriod.ANY, PricePreference.BALANCED));
        assertThat(registry.definitions())
                .extracting(AgentToolRegistry.ToolDefinition::name)
                .containsExactly(
                        "get_application",
                        "read_policy",
                        "search_transport",
                        "search_hotels",
                        "calculate_budget");
        assertThat(registry.definitions())
                .allSatisfy(
                        definition -> {
                            assertThat(
                                            definition
                                                    .inputSchema()
                                                    .path("additionalProperties")
                                                    .asBoolean())
                                    .isFalse();
                            assertThat(definition.inputSchema().path("required").size())
                                    .isEqualTo(definition.inputSchema().path("properties").size());
                        });
    }

    @Test
    void unknownWriteToolAndForgedIdentityArgumentsAreRejected() {
        TripInput request = request(1, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                request,
                                new ToolCall("approve_application", json.createObjectNode()),
                                Map.of()),
                "TOOL_NOT_ALLOWED");
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                request,
                                new ToolCall(
                                        "get_application",
                                        json.createObjectNode().put("ownerId", "other")),
                                Map.of()),
                "TOOL_ARGUMENTS");
    }

    @Test
    void missingWrongTypeAndChangedRouteArgumentsAreRejected() {
        TripInput request = request(1, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Map<String, JsonNode> results = throughPolicy(registry, request);
        ToolCall valid = registry.nextCall(request, results);
        ObjectNode changedRoute = valid.arguments().deepCopy();
        changedRoute.put("destination", "北京");
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                request,
                                new ToolCall(valid.name(), changedRoute),
                                results),
                "TOOL_ARGUMENTS");
        ObjectNode wrongType = valid.arguments().deepCopy();
        wrongType.put("departureDate", 20261201);
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                request,
                                new ToolCall(valid.name(), wrongType),
                                results),
                "TOOL_ARGUMENTS");
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                request,
                                new ToolCall(valid.name(), json.createObjectNode()),
                                results),
                "TOOL_ARGUMENTS");
    }

    @Test
    void resumedSelectorUsesCheckpointsAndDoesNotRepeatFinishedTools() {
        TripInput request = request(2, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Map<String, JsonNode> results = throughPolicy(registry, request);
        ToolCall transport = registry.nextCall(request, results);
        results.put(
                transport.name(),
                registry.execute(employee, "trip", request, transport, results).data());
        assertThat(registry.nextCall(request, results).name()).isEqualTo("search_hotels");
        assertThat(results).hasSize(3);
    }

    @Test
    void corruptedQuoteOrPolicyCheckpointCannotChangeBudget() {
        TripInput request = request(2, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Map<String, JsonNode> results = finish(registry, request);
        ((ObjectNode)
                        results.get("search_transport")
                                .path("options")
                                .path(0)
                                .path("offers")
                                .path(0))
                .put("totalCents", 1);
        assertCode(() -> registry.nextCall(request, results), "TOOL_RESULT_INVALID");
        Map<String, JsonNode> badPolicy = throughPolicy(registry, request);
        ((ObjectNode) badPolicy.get("read_policy")).put("hotelLimitCents", 999999);
        assertCode(() -> registry.nextCall(request, badPolicy), "TOOL_RESULT_INVALID");
    }

    @Test
    void unauthorizedResourceAndChangedRequestFailBeforeQueries() {
        TripInput request = request(2, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        Actor other =
                new Actor(
                        "other",
                        "other",
                        "其他员工",
                        Role.EMPLOYEE,
                        "org",
                        "demo",
                        "测试组织",
                        "dept",
                        "测试部门");
        assertCode(
                () ->
                        registry.execute(
                                other,
                                "trip",
                                request,
                                registry.nextCall(request, Map.of()),
                                Map.of()),
                "NOT_FOUND");
        TripInput changed = request(2, 100000, DeparturePeriod.ANY, PricePreference.BALANCED);
        assertCode(
                () ->
                        registry.execute(
                                employee,
                                "trip",
                                changed,
                                registry.nextCall(changed, Map.of()),
                                Map.of()),
                "STALE_VERSION");
    }

    @Test
    void applicationSummaryDoesNotExposeFreeTextOrIdentity() {
        TripInput request = request(2, 200000, DeparturePeriod.ANY, PricePreference.BALANCED);
        AgentToolRegistry registry = registry(request);
        var result =
                registry.execute(
                        employee, "trip", request, registry.nextCall(request, Map.of()), Map.of());
        assertThat(result.data().has("purpose")).isFalse();
        assertThat(result.data().has("meetingLocation")).isFalse();
        assertThat(result.data().has("ownerId")).isFalse();
        assertThat(result.summary()).doesNotContain(request.purpose(), request.meetingLocation());
    }

    private Map<String, JsonNode> throughPolicy(AgentToolRegistry registry, TripInput request) {
        Map<String, JsonNode> results = new LinkedHashMap<>();
        for (int index = 0; index < 2; index++) {
            ToolCall call = registry.nextCall(request, results);
            results.put(
                    call.name(), registry.execute(employee, "trip", request, call, results).data());
        }
        return results;
    }

    private Map<String, JsonNode> finish(AgentToolRegistry registry, TripInput request) {
        Map<String, JsonNode> results = new LinkedHashMap<>();
        for (int step = 0; step < 6; step++) {
            ToolCall call = registry.nextCall(request, results);
            if (call == null) return results;
            results.put(
                    call.name(), registry.execute(employee, "trip", request, call, results).data());
        }
        throw new AssertionError("Tool loop did not finish within the expected limit");
    }

    private AgentToolRegistry registry(TripInput request) {
        Trip trip = new Trip();
        trip.id = "trip";
        trip.ownerId = employee.id();
        trip.organizationId = employee.organizationId();
        trip.request = request;
        TripService readBoundary =
                new TripService(null, null, null, null, null) {
                    @Override
                    public Trip get(Actor actor, String id) {
                        BusinessException.require(
                                actor.id().equals(trip.ownerId)
                                        && actor.organizationId().equals(trip.organizationId)
                                        && id.equals(trip.id),
                                404,
                                "NOT_FOUND",
                                "申请不存在");
                        return trip;
                    }
                };
        return new AgentToolRegistry(json, readBoundary);
    }

    private TripInput request(
            int nights,
            long budgetCents,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference) {
        LocalDate start = LocalDate.of(2026, 12, 1);
        return new TripInput(
                "杭州",
                "上海",
                start,
                start.plusDays(nights),
                "客户项目验收",
                budgetCents,
                "尽量经济",
                "会议中心 A 厅",
                departurePeriod,
                pricePreference);
    }

    private void assertCode(Runnable operation, String code) {
        assertThatThrownBy(operation::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        exception -> assertThat(exception.code).isEqualTo(code));
    }
}

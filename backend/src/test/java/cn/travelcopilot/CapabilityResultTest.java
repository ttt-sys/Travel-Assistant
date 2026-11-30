package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import cn.travelcopilot.KnowledgeModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;

import java.time.LocalDate;
import java.util.List;

/** 外部检索结果须重新绑定可信引用，并在返回前检查权限快照和制度版本。 */
class CapabilityResultTest {
    private final ObjectMapper json = new ObjectMapper();
    private final CapabilityGovernance governance = mock(CapabilityGovernance.class);
    private final TripService trips = mock(TripService.class);
    private final KnowledgeRepository knowledge = mock(KnowledgeRepository.class);
    private final McpToolClient mcp = mock(McpToolClient.class);
    private final Actor employee =
            new Actor(
                    "employee", "employee", "员工", Role.EMPLOYEE, "org", "demo", "演示", "dept", "部门");
    private CapabilityService service;
    private Trip trip;
    private List<Source> corpus;

    @BeforeEach
    void setup() throws Exception {
        trip = new Trip();
        trip.id = "trip";
        trip.version = 1;
        trip.request =
                new TripInput(
                        "杭州",
                        "上海",
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 1, 3),
                        "客户项目验收",
                        500000,
                        "");
        when(trips.get(employee, trip.id)).thenReturn(trip);
        when(governance.begin(eq(employee), eq(trip.id), anyString(), anyString()))
                .thenReturn("call");
        when(governance.authorize(eq(employee), anyList()))
                .thenReturn(List.of(new CapabilityGovernance.Setting("mcp.policy", true, 0)));
        corpus =
                List.of(
                        new Source(
                                new Document("doc", "可信制度", null, 1, 1, 1),
                                new Version(
                                        1,
                                        "policy.md",
                                        "trusted-hash",
                                        LocalDate.of(2026, 1, 1),
                                        LocalDate.of(2028, 1, 1),
                                        new Rules(null, null, null),
                                        1,
                                        0),
                                List.of(new Chunk("doc", 1, 1, "酒店报销应提交住宿凭证", new double[0]))));
        when(knowledge.active(employee, trip.request.startDate())).thenReturn(corpus);
        service =
                new CapabilityService(
                        new SkillCatalog(json), governance, trips, knowledge, mcp, json);
    }

    @Test
    void validatesReferencesAgainstTrustedCorpusAndDoesNotAcceptReturnedText() throws Exception {
        when(mcp.call(eq("policy"), eq("search"), any()))
                .thenReturn(
                        json.readTree(
                                "{\"mode\":\"DEMO\",\"matches\":[{\"id\":\"doc:1:1\",\"score\":0.8}]}"));
        var result = search();
        assertThat(result.path("citations").get(0).path("quote").asText()).isEqualTo("酒店报销应提交住宿凭证");
        for (String invalid :
                List.of(
                        "{\"id\":\"foreign:1:1\",\"score\":0.8}",
                        "{\"id\":\"doc:1:1\",\"score\":2}",
                        "{\"id\":\"doc:1:1\",\"score\":0.8,\"quote\":\"伪造内容\"}")) {
            when(mcp.call(eq("policy"), eq("search"), any()))
                    .thenReturn(json.readTree("{\"mode\":\"DEMO\",\"matches\":[" + invalid + "]}"));
            rejects(this::search, "MCP_RESULT_INVALID");
        }
    }

    @Test
    void rejectsPolicyWithdrawnWhileExternalCallWasInFlight() throws Exception {
        when(knowledge.active(employee, trip.request.startDate())).thenReturn(corpus, List.of());
        when(mcp.call(eq("policy"), eq("search"), any()))
                .thenReturn(
                        json.readTree(
                                "{\"mode\":\"DEMO\",\"matches\":[{\"id\":\"doc:1:1\",\"score\":0.8}]}"));
        rejects(this::search, "POLICY_STALE");
        verify(governance).finish(eq(employee), eq("call"), eq("POLICY_STALE"), anyLong());
    }

    @Test
    void capabilityRevokedInFlightCannotReturnSuccess() throws Exception {
        when(mcp.call(eq("policy"), eq("search"), any()))
                .thenReturn(json.readTree("{\"mode\":\"DEMO\",\"matches\":[]}"));
        doThrow(new BusinessException(409, "CAPABILITY_CHANGED", "配置已变化"))
                .when(governance)
                .recheck(eq(employee), anyList());
        rejects(this::search, "CAPABILITY_CHANGED");
        verify(governance, never()).finish(eq(employee), eq("call"), isNull(), anyLong());
    }

    @Test
    void rejectsWeatherForAnotherCity() throws Exception {
        when(mcp.call(eq("weather"), eq("forecast"), any()))
                .thenReturn(
                        json.readTree(
                                "{\"mode\":\"DEMO\",\"city\":\"北京\",\"date\":\"2027-01-01\",\"condition\":\"晴\",\"minCelsius\":10,\"maxCelsius\":20}"));
        rejects(
                () ->
                        service.execute(
                                employee,
                                trip.id,
                                "map",
                                new CapabilityService.CallInput(1, "weather.forecast", null)),
                "MCP_RESULT_INVALID");
    }

    private com.fasterxml.jackson.databind.JsonNode search() {
        return service.execute(
                employee,
                trip.id,
                "hotel",
                new CapabilityService.CallInput(1, "policy.search", "住宿凭证"));
    }

    private void rejects(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo(code));
    }
}

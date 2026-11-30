package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.KnowledgeModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.*;

import jakarta.validation.constraints.*;

import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Supplier;

/** Skill业务适配：本人申请和可见制度先授权，外部数据只做辅助，不能写审批、订单或费用。 */
@Service
public class CapabilityService {
    private static final Map<String, List<Double>> CITY_CENTERS =
            Map.of(
                    "杭州",
                    List.of(30.2741, 120.1551),
                    "上海",
                    List.of(31.2304, 121.4737),
                    "北京",
                    List.of(39.9042, 116.4074),
                    "广州",
                    List.of(23.1291, 113.2644),
                    "深圳",
                    List.of(22.5431, 114.0579),
                    "成都",
                    List.of(30.5728, 104.0668),
                    "南京",
                    List.of(32.0603, 118.7969));
    private final SkillCatalog catalog;
    private final CapabilityGovernance governance;
    private final TripService trips;
    private final KnowledgeRepository knowledge;
    private final McpToolClient mcp;
    private final ObjectMapper json;

    public CapabilityService(
            SkillCatalog catalog,
            CapabilityGovernance governance,
            TripService trips,
            KnowledgeRepository knowledge,
            McpToolClient mcp,
            ObjectMapper json) {
        this.catalog = catalog;
        this.governance = governance;
        this.trips = trips;
        this.knowledge = knowledge;
        this.mcp = mcp;
        this.json = json;
    }

    /** 已认证身份的清单与配置；调用记录仍按本人或组织管理员范围裁剪。 */
    public Overview overview(Actor actor) {
        return new Overview(
                catalog.manifests(), governance.settings(actor), governance.calls(actor));
    }

    /** 按需取一个Skill的指令与工具，不把其他Skill正文加入当前上下文。 */
    public SkillCatalog.LoadedSkill load(Actor actor, String id) {
        TripService.role(actor, Role.EMPLOYEE);
        var manifest = catalog.manifest(id);
        governance.authorize(actor, List.of("skill." + id));
        return new SkillCatalog.LoadedSkill(manifest, governance.instructions(actor, id));
    }

    /** 显式探测当前组织启用的两个MCP服务，不允许用户自定义端点或命令。 */
    public JsonNode probe(Actor actor, String namespace) {
        require(
                actor.role() == Role.ADMIN || actor.role() == Role.EMPLOYEE,
                403,
                "FORBIDDEN",
                "当前角色不能探测工具服务");
        require(
                Set.of("weather", "policy").contains(namespace),
                422,
                "TOOL_NOT_ALLOWED",
                "未知MCP服务");
        return invoke(
                actor,
                null,
                "mcp." + namespace,
                "discover",
                List.of("mcp." + namespace),
                () -> mcp.discover(namespace));
    }

    /** 执行只读辅助工具；版本/身份从申请校验，外部调用不持有数据库事务。 */
    public JsonNode execute(Actor actor, String tripId, String skillId, CallInput input) {
        TripService.role(actor, Role.EMPLOYEE);
        Trip trip = trips.get(actor, tripId);
        require(
                input != null && input.version() != null && input.tool() != null,
                400,
                "INVALID_INPUT",
                "请选择工具和申请版本");
        TripService.checkVersion(trip, input.version());
        var skill = load(actor, skillId);
        require(
                skill.manifest().tools().contains(input.tool())
                        && Set.of("map.route", "weather.forecast", "policy.search")
                                .contains(input.tool()),
                422,
                "TOOL_NOT_ALLOWED",
                "工具不在此Skill的只读调用清单内");
        List<String> ids = new ArrayList<>(List.of("skill." + skillId));
        if (input.tool().startsWith("weather.")) ids.add("mcp.weather");
        if (input.tool().startsWith("policy.")) ids.add("mcp.policy");
        return invoke(
                actor,
                tripId,
                "skill." + skillId,
                input.tool(),
                ids,
                () -> {
                    JsonNode result =
                            switch (input.tool()) {
                                case "map.route" -> route(trip);
                                case "weather.forecast" -> weather(trip);
                                case "policy.search" -> searchPolicy(actor, trip, input.question());
                                default ->
                                        throw new IllegalStateException("Unregistered capability");
                            };
                    TripService.checkVersion(trips.get(actor, tripId), input.version());
                    return result;
                });
    }

    private JsonNode invoke(
            Actor actor,
            String tripId,
            String capabilityId,
            String operation,
            List<String> ids,
            Supplier<JsonNode> action) {
        String callId = governance.begin(actor, tripId, capabilityId, operation);
        long started = System.nanoTime();
        JsonNode result;
        try {
            var settings = governance.authorize(actor, ids);
            result = action.get();
            governance.recheck(actor, settings);
        } catch (BusinessException failure) {
            governance.finish(actor, callId, failure.code, started);
            throw failure;
        } catch (RuntimeException failure) {
            governance.finish(actor, callId, "INTERNAL_ERROR", started);
            throw failure;
        }
        // 审计写入失败须向上传播，不再尝试用第二次状态更新覆盖原始失败。
        governance.finish(actor, callId, null, started);
        return result;
    }

    private JsonNode route(Trip trip) {
        var from = CITY_CENTERS.get(trip.request.origin());
        var to = CITY_CENTERS.get(trip.request.destination());
        require(from != null && to != null, 422, "ROUTE_UNSUPPORTED", "暂不支持该城市的示意坐标");
        double latitude = Math.toRadians(to.get(0) - from.get(0));
        double longitude = Math.toRadians(to.get(1) - from.get(1));
        // Haversine大圆距离，地球平均半径6371km；不表示道路距离或实际行车时长。
        double a =
                Math.pow(Math.sin(latitude / 2), 2)
                        + Math.cos(Math.toRadians(from.get(0)))
                                * Math.cos(Math.toRadians(to.get(0)))
                                * Math.pow(Math.sin(longitude / 2), 2);
        long kilometers = Math.round(6371 * 2 * Math.asin(Math.sqrt(Math.min(1, a))));
        return json.createObjectNode()
                .put("mode", "DEMO")
                .put("origin", trip.request.origin())
                .put("destination", trip.request.destination())
                .put("straightLineKilometers", kilometers)
                .put("notice", "城市中心直线距离示意，不是导航路线或酒店距离");
    }

    private JsonNode weather(Trip trip) {
        var arguments =
                json.createObjectNode()
                        .put("city", trip.request.destination())
                        .put("date", trip.request.startDate().toString());
        JsonNode result = mcp.call("weather", "forecast", arguments);
        require(
                result.size() == 6
                        && "DEMO".equals(result.path("mode").asText())
                        && trip.request.destination().equals(result.path("city").asText())
                        && trip.request.startDate().toString().equals(result.path("date").asText())
                        && result.path("condition").isTextual()
                        && result.path("condition").asText().length() <= 60
                        && result.path("minCelsius").isInt()
                        && result.path("maxCelsius").isInt()
                        && result.path("minCelsius").asInt() >= -80
                        && result.path("maxCelsius").asInt() <= 60
                        && result.path("minCelsius").asInt() <= result.path("maxCelsius").asInt(),
                502,
                "MCP_RESULT_INVALID",
                "天气结果与本次申请不符");
        return result;
    }

    private JsonNode searchPolicy(Actor actor, Trip trip, String question) {
        require(
                question != null && question.strip().length() >= 2 && question.length() <= 500,
                400,
                "INVALID_INPUT",
                "制度问题须为2–500字");
        List<Source> sources = knowledge.active(actor, trip.request.startDate());
        String fingerprint = fingerprint(sources);
        var candidates = new LinkedHashMap<String, Citation>();
        var arguments = json.createObjectNode().put("question", question);
        var chunks = arguments.putArray("chunks");
        for (Source source : sources)
            for (Chunk chunk : source.chunks()) {
                String key = chunk.documentId() + ":" + chunk.version() + ":" + chunk.paragraph();
                require(
                        chunk.text().length() <= 1600 && chunks.size() < 100,
                        422,
                        "MCP_CORPUS_LIMIT",
                        "可见制度片段超过本次MCP检索限额");
                chunks.addObject().put("id", key).put("text", chunk.text());
                candidates.put(
                        key,
                        new Citation(
                                chunk.documentId(),
                                source.document().title(),
                                chunk.version(),
                                chunk.paragraph(),
                                chunk.text(),
                                0));
            }
        JsonNode result = mcp.call("policy", "search", arguments);
        require(
                result.size() == 2
                        && "DEMO".equals(result.path("mode").asText())
                        && result.path("matches").isArray()
                        && result.path("matches").size() <= 5,
                502,
                "MCP_RESULT_INVALID",
                "制度检索结果结构不合法");
        var citations = new ArrayList<Citation>();
        var seen = new HashSet<String>();
        for (JsonNode match : result.path("matches")) {
            String key = match.path("id").asText();
            double score = match.path("score").asDouble(-1);
            require(
                    match.size() == 2
                            && candidates.containsKey(key)
                            && seen.add(key)
                            && match.path("score").isNumber()
                            && Double.isFinite(score)
                            && score > 0
                            && score <= 1,
                    502,
                    "MCP_RESULT_INVALID",
                    "制度检索引用超出授权范围");
            Citation candidate = candidates.get(key);
            citations.add(
                    new Citation(
                            candidate.documentId(),
                            candidate.title(),
                            candidate.version(),
                            candidate.paragraph(),
                            candidate.quote(),
                            score));
        }
        require(
                fingerprint.equals(fingerprint(knowledge.active(actor, trip.request.startDate()))),
                409,
                "POLICY_STALE",
                "检索期间制度发生变化，请重新查询");
        var response =
                json.createObjectNode()
                        .put("mode", "DEMO")
                        .put("status", citations.isEmpty() ? "NO_EVIDENCE" : "FOUND")
                        .put("notice", "仅返回可见原文；制度冲突和金额约束仍由提交时的确定性规则校验");
        response.set("citations", json.valueToTree(citations));
        return response;
    }

    private String fingerprint(List<Source> sources) {
        return sources.stream()
                .map(
                        source ->
                                source.document().id()
                                        + ":"
                                        + source.document().revision()
                                        + ":"
                                        + source.version().contentHash())
                .sorted()
                .collect(java.util.stream.Collectors.joining("|"));
    }

    public record CallInput(
            @NotNull @Min(0) Integer version,
            @NotBlank @Size(max = 60) String tool,
            @Size(max = 500) String question) {}

    public record Overview(
            List<SkillCatalog.Manifest> skills,
            List<CapabilityGovernance.Setting> settings,
            List<CapabilityGovernance.CallLog> calls) {}
}

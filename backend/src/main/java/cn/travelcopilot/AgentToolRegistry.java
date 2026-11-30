package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.DeparturePeriod;
import cn.travelcopilot.ConversationModels.PricePreference;
import cn.travelcopilot.Models.Actor;
import cn.travelcopilot.Models.Offer;
import cn.travelcopilot.Models.Plan;
import cn.travelcopilot.Models.Role;
import cn.travelcopilot.Models.Trip;
import cn.travelcopilot.Models.TripInput;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 受控只读工具入口和 DEMO 选择器。选择器消费已提交的工具结果，断点恢复不重跑已完成查询。
 *
 * <p>所有报价均为本地模拟数据，不代表真实库存；本类不调用模型、不执行审批或预订。任务引擎负责 时间和步骤预算、持久化以及写操作的人工确认，工具不能通过参数覆盖可信申请或身份。
 */
@Component
public class AgentToolRegistry {
    private static final List<String> TOOL_NAMES =
            List.of(
                    "get_application",
                    "read_policy",
                    "search_transport",
                    "search_hotels",
                    "calculate_budget");
    private static final Set<String> NEARBY_CITIES = Set.of("杭州", "上海", "南京");

    /** 与现行演示差标一致，人民币分/晚。 */
    private static final long HOTEL_LIMIT_CENTS = 40000;

    private final ObjectMapper json;
    private final TripService trips;

    public AgentToolRegistry(ObjectMapper json, TripService trips) {
        this.json = json;
        this.trips = trips;
    }

    /** 返回 5 个只读工具的 JSON Schema；每次创建独立节点，调用方不能修改注册表。 */
    public List<ToolDefinition> definitions() {
        return List.of(
                new ToolDefinition("get_application", "读取任务绑定的本人申请摘要", schema()),
                new ToolDefinition("read_policy", "读取当前演示差标，金额单位为人民币分", schema()),
                new ToolDefinition(
                        "search_transport",
                        "查询本地模拟往返交通报价",
                        schema(
                                "origin",
                                "destination",
                                "departureDate",
                                "returnDate",
                                "departurePeriod")),
                new ToolDefinition(
                        "search_hotels",
                        "查询本地模拟酒店报价",
                        schema("destination", "checkIn", "checkOut")),
                new ToolDefinition("calculate_budget", "组合查询结果并校验总预算与酒店差标", schema("currency")));
    }

    /**
     * 根据持久化结果选择下一个工具；当预算计算已完成时返回 null。
     *
     * <p>这是确定性演示策略而非模型决策。当申请为零晚住宿时跳过酒店查询。检查点中的结构损坏会 明确失败，不将损坏结果当作已经完成。
     */
    public ToolCall nextCall(TripInput request, Map<String, JsonNode> results) {
        return nextCall(request, results, "rail");
    }

    /** 交通Skill由服务端任务快照固定，不能由工具参数覆盖。 */
    public ToolCall nextCall(
            TripInput request, Map<String, JsonNode> results, String transportSkill) {
        if (!results.containsKey("get_application")) return call("get_application", request);
        ApplicationSummary application = application(results, request);
        if (!results.containsKey("read_policy")) return call("read_policy", request);
        policy(results);
        if (!results.containsKey("search_transport")) return call("search_transport", request);
        transport(results, request, transportSkill);
        if (application.nights() > 0 && !results.containsKey("search_hotels")) {
            return call("search_hotels", request);
        }
        if (application.nights() > 0) hotels(results, request);
        if (!results.containsKey("calculate_budget")) return call("calculate_budget", request);
        plans(results);
        return null;
    }

    /**
     * 执行一个注册工具，返回可持久化结果和可展示摘要；不修改调用者的检查点。
     *
     * <p>身份仅取自 actor，资源仅取自任务绑定的 tripId。工具参数必须与可信申请派生的参数完全一致； 额外身份、金额、命令或 URL
     * 字段均拒绝。每次调用复查本人资源和申请快照，过期申请返回 409。
     */
    public ToolResult execute(
            Actor actor,
            String tripId,
            TripInput request,
            ToolCall call,
            Map<String, JsonNode> results) {
        return execute(actor, tripId, request, call, results, "rail");
    }

    /** 按任务选定的交通Skill执行；同一白名单协议支持高铁或经济舱模拟报价。 */
    public ToolResult execute(
            Actor actor,
            String tripId,
            TripInput request,
            ToolCall call,
            Map<String, JsonNode> results,
            String transportSkill) {
        require(
                Set.of("rail", "flight").contains(transportSkill),
                422,
                "TOOL_NOT_ALLOWED",
                "交通Skill不合法");
        require(
                call != null && call.name() != null && TOOL_NAMES.contains(call.name()),
                422,
                "TOOL_NOT_ALLOWED",
                "工具不在允许列表中");
        require(
                call.arguments() != null
                        && call.arguments().isObject()
                        && call.arguments().equals(arguments(call.name(), request)),
                422,
                "TOOL_ARGUMENTS",
                "工具参数与当前任务允许的参数不一致");
        TripService.role(actor, Role.EMPLOYEE);
        Trip current = trips.get(actor, tripId);
        require(current.ownerId.equals(actor.id()), 404, "NOT_FOUND", "申请不存在");
        require(
                Objects.equals(current.request, request),
                409,
                "STALE_VERSION",
                "申请内容已变更，请重新创建规划任务");
        if (!"get_application".equals(call.name())) application(results, request);
        return switch (call.name()) {
            case "get_application" -> result(summary(request), "已读取当前申请的路线、日期与预算");
            case "read_policy" ->
                    result(
                            new Policy("CNY", HOTEL_LIMIT_CENTS, "SECOND_CLASS"),
                            "已读取基础演示差标；保存、选择和提交时按组织现行制度复核");
            case "search_transport" ->
                    result(
                            new TransportQuotes(transportOptions(request, transportSkill)),
                            "已查到 3 组模拟往返"
                                    + ("flight".equals(transportSkill) ? "经济舱机票" : "高铁")
                                    + "报价");
            case "search_hotels" -> searchHotels(request);
            case "calculate_budget" -> calculateBudget(request, results, transportSkill);
            default -> throw new IllegalStateException("Unregistered tool");
        };
    }

    /** 返回预算工具生成的候选快照；缺失或损坏时失败，不返回默认空方案。 */
    public List<Plan> plans(Map<String, JsonNode> results) {
        BudgetResult budget = decode(results, "calculate_budget", BudgetResult.class);
        require(
                budget.plans() != null && !budget.plans().isEmpty() && budget.plans().size() <= 9,
                502,
                "TOOL_RESULT_INVALID",
                "预算计算结果不完整");
        for (Plan plan : budget.plans()) validatePlan(plan);
        require(
                budget.plans().stream().map(Plan::id).distinct().count() == budget.plans().size(),
                502,
                "TOOL_RESULT_INVALID",
                "预算计算结果包含重复方案");
        return List.copyOf(budget.plans());
    }

    private ToolResult searchHotels(TripInput request) {
        require(nights(request) > 0, 422, "TOOL_ARGUMENTS", "当天往返不需要查询住宿");
        return result(new HotelQuotes(hotelOptions(request)), "已查到 3 组模拟酒店报价");
    }

    private ToolResult calculateBudget(
            TripInput request, Map<String, JsonNode> results, String transportSkill) {
        Policy policy = policy(results);
        List<TransportOption> transport = transport(results, request, transportSkill);
        List<Offer> hotels = nights(request) == 0 ? List.of() : hotels(results, request);
        List<Plan> plans = new ArrayList<>();
        for (TransportOption option : transport) {
            if (hotels.isEmpty()) plans.add(combine(request, policy, option, null));
            else for (Offer hotel : hotels) plans.add(combine(request, policy, option, hotel));
        }
        plans.sort(Comparator.comparingLong(Plan::totalCents).thenComparing(Plan::id));
        if (request.pricePreference() == PricePreference.LOWEST) {
            long minimum = plans.getFirst().totalCents();
            plans = plans.stream().filter(plan -> plan.totalCents() == minimum).toList();
        }
        long compliantCount = plans.stream().filter(Plan::compliant).count();
        return result(
                new BudgetResult(List.copyOf(plans)),
                "已组合 " + plans.size() + " 个候选方案，其中 " + compliantCount + " 个符合预算与差标");
    }

    private Plan combine(TripInput request, Policy policy, TransportOption option, Offer hotel) {
        List<Offer> offers = new ArrayList<>(option.offers());
        if (hotel != null) offers.add(hotel);
        long totalCents = offers.stream().mapToLong(Offer::totalCents).reduce(0L, Math::addExact);
        List<String> violations = new ArrayList<>();
        if (totalCents > request.budgetCents()) violations.add("方案总额超过申请预算");
        if (hotel != null && hotel.unitCents() > policy.hotelLimitCents())
            violations.add("酒店每晚价格超过差标");
        String hotelId = hotel == null ? "day-return" : hotel.id();
        String title = option.label() + " · " + (hotel == null ? "当天往返" : hotel.name());
        String reason = "由实际执行的模拟交通与酒店查询结果组合，按总价排序；票房库存为演示数据。";
        if (request.meetingLocation() != null && !request.meetingLocation().isBlank()) {
            reason += "会议地点已保留在申请中，本次未计算酒店距离。";
        }
        return new Plan(
                "agent-" + option.id() + "-" + hotelId,
                title,
                reason,
                List.copyOf(offers),
                totalCents,
                violations.isEmpty(),
                List.copyOf(violations));
    }

    private List<TransportOption> transportOptions(TripInput request, String transportSkill) {
        boolean nearby =
                NEARBY_CITIES.containsAll(List.of(request.origin(), request.destination()));
        long baseCents = nearby ? 12000 : 58000;
        String[] departureTimes =
                switch (departurePeriod(request)) {
                    case MORNING -> new String[] {"08:00", "09:30", "11:00"};
                    case AFTERNOON -> new String[] {"13:00", "14:30", "16:00"};
                    case ANY -> new String[] {"08:00", "11:00", "14:00"};
                };
        List<TransportOption> options = new ArrayList<>();
        for (int index = 0; index < departureTimes.length; index++) {
            long priceCents = baseCents + index * 1500L;
            boolean flight = "flight".equals(transportSkill);
            if (flight) priceCents = Math.addExact(priceCents, 45000);
            String quoteId = transportSkill + "-" + index;
            List<Offer> offers =
                    List.of(
                            new Offer(
                                    quoteId + "-out",
                                    "TRANSPORT",
                                    flight ? "模拟机票去程 · 经济舱" : "模拟高铁去程 · 二等座",
                                    request.startDate()
                                            + " "
                                            + departureTimes[index]
                                            + " · "
                                            + request.origin()
                                            + " → "
                                            + request.destination(),
                                    priceCents,
                                    1,
                                    priceCents),
                            new Offer(
                                    quoteId + "-back",
                                    "TRANSPORT",
                                    flight ? "模拟机票返程 · 经济舱" : "模拟高铁返程 · 二等座",
                                    request.endDate()
                                            + " 19:00 · "
                                            + request.destination()
                                            + " → "
                                            + request.origin(),
                                    priceCents,
                                    1,
                                    priceCents));
            options.add(new TransportOption(quoteId, departureTimes[index] + " 出发", offers));
        }
        return List.copyOf(options);
    }

    private List<Offer> hotelOptions(TripInput request) {
        String[] names = {"城市商旅酒店 · 标准房", "城市商务酒店 · 大床房", "会展商务酒店 · 大床房"};
        List<Offer> hotels = new ArrayList<>();
        for (int index = 0; index < names.length; index++) {
            long priceCents = 28800 + index * 5000L;
            hotels.add(
                    new Offer(
                            "hotel-" + index,
                            "HOTEL",
                            names[index],
                            "模拟报价 · "
                                    + request.destination()
                                    + " · "
                                    + request.startDate()
                                    + " 入住 / "
                                    + request.endDate()
                                    + " 离店",
                            priceCents,
                            nights(request),
                            Math.multiplyExact(priceCents, nights(request))));
        }
        return List.copyOf(hotels);
    }

    private ApplicationSummary application(Map<String, JsonNode> results, TripInput request) {
        ApplicationSummary application =
                decode(results, "get_application", ApplicationSummary.class);
        require(application.equals(summary(request)), 502, "TOOL_RESULT_INVALID", "申请查询检查点与任务不一致");
        return application;
    }

    private Policy policy(Map<String, JsonNode> results) {
        Policy policy = decode(results, "read_policy", Policy.class);
        require(
                policy.equals(new Policy("CNY", HOTEL_LIMIT_CENTS, "SECOND_CLASS")),
                502,
                "TOOL_RESULT_INVALID",
                "差标查询结果不受支持");
        return policy;
    }

    private List<TransportOption> transport(
            Map<String, JsonNode> results, TripInput request, String transportSkill) {
        TransportQuotes quotes = decode(results, "search_transport", TransportQuotes.class);
        // 本地模拟报价是确定性的；恢复时核对完整报价，防止损坏的检查点变成可信金额。
        require(
                transportOptions(request, transportSkill).equals(quotes.options()),
                502,
                "TOOL_RESULT_INVALID",
                "交通报价检查点无效");
        return quotes.options();
    }

    private List<Offer> hotels(Map<String, JsonNode> results, TripInput request) {
        HotelQuotes quotes = decode(results, "search_hotels", HotelQuotes.class);
        require(
                hotelOptions(request).equals(quotes.offers()),
                502,
                "TOOL_RESULT_INVALID",
                "酒店报价检查点无效");
        return quotes.offers();
    }

    private void validatePlan(Plan plan) {
        require(
                plan != null
                        && plan.id() != null
                        && plan.id().length() <= 80
                        && plan.title() != null
                        && plan.reason() != null
                        && plan.violations() != null
                        && plan.offers() != null
                        && plan.offers().size() >= 2
                        && plan.offers().size() <= 3,
                502,
                "TOOL_RESULT_INVALID",
                "方案快照结构无效");
        long totalCents = 0;
        for (Offer offer : plan.offers()) {
            require(
                    offer != null
                            && offer.unitCents() > 0
                            && offer.unitCents() <= 10000000
                            && offer.quantity() > 0
                            && offer.quantity() <= 14
                            && offer.totalCents() == offer.unitCents() * offer.quantity(),
                    502,
                    "TOOL_RESULT_INVALID",
                    "方案金额或数量无效");
            totalCents += offer.totalCents();
        }
        require(
                plan.totalCents() == totalCents && plan.compliant() == plan.violations().isEmpty(),
                502,
                "TOOL_RESULT_INVALID",
                "方案汇总金额或校验状态不一致");
    }

    private <T> T decode(Map<String, JsonNode> results, String name, Class<T> type) {
        JsonNode result = results.get(name);
        require(result != null && result.isObject(), 502, "TOOL_RESULT_INVALID", "工具检查点缺失或结构无效");
        try {
            return json.treeToValue(result, type);
        } catch (Exception ex) {
            throw new BusinessException(502, "TOOL_RESULT_INVALID", "工具检查点解析失败", ex);
        }
    }

    private ApplicationSummary summary(TripInput request) {
        return new ApplicationSummary(
                request.origin(),
                request.destination(),
                request.startDate(),
                request.endDate(),
                request.budgetCents(),
                departurePeriod(request),
                request.pricePreference() == null
                        ? PricePreference.BALANCED
                        : request.pricePreference(),
                nights(request));
    }

    private int nights(TripInput request) {
        long nights = ChronoUnit.DAYS.between(request.startDate(), request.endDate());
        require(nights >= 0 && nights <= 14, 422, "TOOL_ARGUMENTS", "住宿天数必须为 0 至 14 晚");
        return (int) nights;
    }

    private DeparturePeriod departurePeriod(TripInput request) {
        return request.departurePeriod() == null ? DeparturePeriod.ANY : request.departurePeriod();
    }

    private ToolCall call(String name, TripInput request) {
        return new ToolCall(name, arguments(name, request));
    }

    private ObjectNode arguments(String name, TripInput request) {
        ObjectNode arguments = json.createObjectNode();
        if ("search_transport".equals(name)) {
            arguments
                    .put("origin", request.origin())
                    .put("destination", request.destination())
                    .put("departureDate", request.startDate().toString())
                    .put("returnDate", request.endDate().toString())
                    .put("departurePeriod", departurePeriod(request).name());
        } else if ("search_hotels".equals(name)) {
            arguments
                    .put("destination", request.destination())
                    .put("checkIn", request.startDate().toString())
                    .put("checkOut", request.endDate().toString());
        } else if ("calculate_budget".equals(name)) arguments.put("currency", "CNY");
        return arguments;
    }

    private ObjectNode schema(String... fields) {
        ObjectNode schema =
                json.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode properties = schema.putObject("properties");
        var required = schema.putArray("required");
        for (String field : fields) {
            ObjectNode property = properties.putObject(field).put("type", "string");
            if (field.endsWith("Date") || field.equals("checkIn") || field.equals("checkOut")) {
                property.put("format", "date");
            } else if (field.equals("departurePeriod"))
                property.putArray("enum").add("ANY").add("MORNING").add("AFTERNOON");
            else if (field.equals("currency")) property.putArray("enum").add("CNY");
            else property.put("minLength", 1).put("maxLength", 20);
            required.add(field);
        }
        return schema;
    }

    private ToolResult result(Object value, String summary) {
        return new ToolResult(json.valueToTree(value), summary);
    }

    /** 仅包含工具名称和业务参数；不允许携带可覆盖权限的上下文字段。 */
    public record ToolCall(String name, JsonNode arguments) {}

    /** data 供任务检查点保存；summary 是面向用户的固定摘要，不包含原始提示词或身份凭据。 */
    public record ToolResult(JsonNode data, String summary) {}

    /** JSON Schema 仅声明允许的工具参数，执行时仍进行权威校验。 */
    public record ToolDefinition(String name, String description, JsonNode inputSchema) {}

    private record ApplicationSummary(
            String origin,
            String destination,
            LocalDate startDate,
            LocalDate endDate,
            long budgetCents,
            DeparturePeriod departurePeriod,
            PricePreference pricePreference,
            int nights) {}

    private record Policy(String currency, long hotelLimitCents, String seatClass) {}

    private record TransportOption(String id, String label, List<Offer> offers) {}

    private record TransportQuotes(List<TransportOption> options) {}

    private record HotelQuotes(List<Offer> offers) {}

    private record BudgetResult(List<Plan> plans) {}
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.validation.Validator;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 提取结果的可信边界：先限定字段与类型，再生成缺项/冲突清单，不凭模型自报“完整”放行。 */
@Component
public class DraftPolicy {
    static final Map<String, String> LABELS =
            Collections.unmodifiableMap(
                    new LinkedHashMap<>(
                            Map.of(
                                    "origin",
                                    "出发城市",
                                    "destination",
                                    "目的城市",
                                    "startDate",
                                    "出发日期",
                                    "endDate",
                                    "返程日期",
                                    "purpose",
                                    "出差事由",
                                    "budgetCents",
                                    "预算",
                                    "preferences",
                                    "其他偏好",
                                    "meetingLocation",
                                    "会议地点",
                                    "departurePeriod",
                                    "出发时段",
                                    "pricePreference",
                                    "价格偏好")));
    private final ObjectMapper json;
    private final Validator validator;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public DraftPolicy(ObjectMapper json, Validator validator) {
        this(json, validator, Clock.system(ZoneId.of("Asia/Shanghai")));
    }

    DraftPolicy(ObjectMapper json, Validator validator, Clock clock) {
        this.json = json;
        this.validator = validator;
        this.clock = clock;
    }

    /** 返回业务日期，供演示解析及真实模型统一解释相对日期；测试可注入固定时钟。 */
    public LocalDate today() {
        return LocalDate.now(clock);
    }

    /** patch 缺失字段保留原值，显式 null 清空。未知字段、强制类型转换、超长文本一律拒绝。 */
    public Draft merge(Draft previous, ObjectNode patch) {
        ObjectNode merged = json.valueToTree(previous);
        patch.fields()
                .forEachRemaining(
                        entry -> {
                            String field = entry.getKey();
                            var value = entry.getValue();
                            require(LABELS.containsKey(field), 502, "AI_INVALID", "模型返回了未允许的草稿字段");
                            require(
                                    value.isNull()
                                            || ("budgetCents".equals(field)
                                                    ? value.isIntegralNumber()
                                                            && value.canConvertToLong()
                                                    : value.isTextual()),
                                    502,
                                    "AI_INVALID",
                                    "模型草稿字段类型不正确");
                            merged.set(field, value);
                        });
        try {
            Draft draft = json.treeToValue(merged, Draft.class);
            require(validator.validate(draft).isEmpty(), 502, "AI_INVALID", "模型草稿字段长度不正确");
            return draft;
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new BusinessException(502, "AI_INVALID", "模型草稿日期或枚举格式不正确", ex);
        }
    }

    /** 缺项及可纠正业务冲突保留到草稿，作为下一轮追问；不会创建任何申请。 */
    public List<Issue> issues(Draft draft) {
        List<Issue> issues = new ArrayList<>();
        city(issues, "origin", draft.origin());
        city(issues, "destination", draft.destination());
        if (draft.origin() != null && draft.origin().equals(draft.destination()))
            issues.add(new Issue("destination", "目的城市不能与出发城市相同，请重新指定。"));
        if (draft.startDate() == null) issues.add(new Issue("startDate", "哪天出发？请提供明确日期。"));
        else if (draft.startDate().isBefore(today())
                || draft.startDate().isAfter(today().plusDays(365)))
            issues.add(new Issue("startDate", "出发日期须在今天至未来一年内。"));
        if (draft.endDate() == null) issues.add(new Issue("endDate", "哪天返程？也可以告诉我总共出差几天。"));
        if (draft.startDate() != null && draft.endDate() != null) {
            long days = ChronoUnit.DAYS.between(draft.startDate(), draft.endDate());
            if (days < 0 || days > 14)
                issues.add(new Issue("endDate", "返程不能早于出发，行程跨度最多14天，请调整日期。"));
        }
        if (draft.purpose() == null || draft.purpose().strip().length() < 4)
            issues.add(new Issue("purpose", "这次出差办什么事？请用至少4个字说明。"));
        if (draft.budgetCents() == null) issues.add(new Issue("budgetCents", "本次总预算是多少元？"));
        else if (draft.budgetCents() < 100 || draft.budgetCents() > 10000000)
            issues.add(new Issue("budgetCents", "预算应为1至100000元，请调整金额。"));
        return List.copyOf(issues);
    }

    /** 输出用于确认的正式请求；缺项或冲突返回422，身份仍由 TripService 赋值。 */
    public Models.TripInput confirmedInput(Draft draft) {
        require(issues(draft).isEmpty(), 422, "DRAFT_INCOMPLETE", "请先补齐并修正草稿，再确认生成申请");
        return new Models.TripInput(
                draft.origin(),
                draft.destination(),
                draft.startDate(),
                draft.endDate(),
                draft.purpose().strip(),
                draft.budgetCents(),
                draft.preferences(),
                draft.meetingLocation(),
                draft.departurePeriod(),
                draft.pricePreference());
    }

    public List<Change> changes(Draft before, Draft after) {
        ObjectNode oldValues = json.valueToTree(before), newValues = json.valueToTree(after);
        List<Change> changes = new ArrayList<>();
        for (String field :
                List.of(
                        "origin",
                        "destination",
                        "startDate",
                        "endDate",
                        "purpose",
                        "budgetCents",
                        "meetingLocation",
                        "departurePeriod",
                        "pricePreference",
                        "preferences")) {
            if (!Objects.equals(oldValues.get(field), newValues.get(field)))
                changes.add(
                        new Change(
                                field,
                                LABELS.get(field),
                                text(oldValues.get(field)),
                                text(newValues.get(field))));
        }
        return List.copyOf(changes);
    }

    private String text(com.fasterxml.jackson.databind.JsonNode value) {
        return value == null || value.isNull() ? "未填写" : value.asText();
    }

    private void city(List<Issue> issues, String field, String value) {
        if (value == null || value.isBlank())
            issues.add(new Issue(field, "请补充" + LABELS.get(field) + "。"));
        else if (!ItineraryPlanner.CITIES.contains(value))
            issues.add(
                    new Issue(field, "当前供应商仅支持杭州、上海、北京、广州、深圳、成都、南京，请调整" + LABELS.get(field) + "。"));
    }
}

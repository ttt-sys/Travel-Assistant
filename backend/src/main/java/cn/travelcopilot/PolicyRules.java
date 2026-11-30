package cn.travelcopilot;

import cn.travelcopilot.KnowledgeModels.*;
import cn.travelcopilot.Models.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** 确定性差标校验，与检索回答解耦；空知识库沿用基础 400 元/晚和二等座演示规则。 */
@Service
public class PolicyRules {
    private final KnowledgeRepository repository;
    private final TransactionTemplate transaction;

    public PolicyRules(KnowledgeRepository repository, TransactionTemplate transaction) {
        this.repository = repository;
        this.transaction = transaction;
    }

    /** 重新生成合规标记，不信任旧候选中可能已经过期的差标判断。 */
    public Plan apply(Actor actor, Trip trip, Plan plan) {
        Evaluation evaluation = evaluate(actor, trip, plan);
        return new Plan(
                plan.id(),
                plan.title(),
                plan.reason(),
                plan.offers(),
                plan.totalCents(),
                evaluation.compliant(),
                evaluation.violations());
    }

    /** 与申请提交共用事务；不合规时拒绝提交，合规时冻结完整引用快照。 */
    public void freeze(Actor actor, Trip trip, Plan plan) {
        Evaluation evaluation = evaluate(actor, trip, plan);
        BusinessException.require(
                evaluation.compliant(),
                422,
                "POLICY_VIOLATION",
                String.join("；", evaluation.violations()));
        repository.saveEvaluation(trip, evaluation);
    }

    public Evaluation saved(Trip trip) {
        return repository.savedEvaluation(trip);
    }

    /** 按申请所属部门和出发日期核验。管理者查看申请时不借用管理者部门扩大制度范围。 */
    public Evaluation evaluate(Actor actor, Trip trip, Plan plan) {
        return transaction.execute(
                tx -> {
                    repository.lock(trip.organizationId);
                    Actor subject =
                            new Actor(
                                    trip.ownerId,
                                    actor.username(),
                                    trip.ownerName,
                                    Role.EMPLOYEE,
                                    trip.organizationId,
                                    actor.organizationCode(),
                                    actor.organizationName(),
                                    trip.departmentId,
                                    actor.departmentName());
                    List<Source> sources = repository.active(subject, trip.request.startDate());
                    List<String> violations =
                            new ArrayList<>(conflicts(sources, Set.of("酒店", "预算", "高铁")));
                    long hotelLimit =
                            values(sources, "酒店").stream()
                                    .mapToLong(Long::parseLong)
                                    .min()
                                    .orElse(40000);
                    long budgetLimit =
                            values(sources, "预算").stream()
                                    .mapToLong(Long::parseLong)
                                    .min()
                                    .orElse(10000000);
                    String railClass =
                            values(sources, "高铁").stream().findFirst().orElse("SECOND_CLASS");
                    if (plan.totalCents() > trip.request.budgetCents())
                        violations.add("方案总额超过申请预算");
                    if (trip.request.budgetCents() > budgetLimit)
                        violations.add("申请预算超过制度上限 " + KnowledgeService.money(budgetLimit) + " 元");
                    for (Offer offer : plan.offers()) {
                        if ("HOTEL".equals(offer.kind()) && offer.unitCents() > hotelLimit)
                            violations.add(
                                    "酒店每晚超过制度限额 " + KnowledgeService.money(hotelLimit) + " 元");
                        if ("TRANSPORT".equals(offer.kind())
                                && !(offer.id().startsWith("flight-")
                                        && offer.name().endsWith(" · 经济舱"))
                                && (!offer.name().contains("二等座")
                                        && !("FIRST_CLASS".equals(railClass)
                                                && offer.name().contains("一等座"))))
                            violations.add("交通席别超出制度允许范围或无法识别");
                    }
                    List<Citation> citations = new ArrayList<>();
                    for (Source source : sources) {
                        Rules rules = source.version().rules();
                        if (rules.hotelLimitCents() == null
                                && rules.maxTripBudgetCents() == null
                                && rules.railClass() == null) continue;
                        for (Chunk chunk : source.chunks()) {
                            if ((rules.hotelLimitCents() != null
                                            && KnowledgeIndex.terms(chunk.text()).contains("酒店")
                                            && chunk.text()
                                                    .contains(
                                                            KnowledgeService.money(
                                                                            rules.hotelLimitCents())
                                                                    + "元"))
                                    || (rules.maxTripBudgetCents() != null
                                            && chunk.text().contains("预算")
                                            && chunk.text()
                                                    .contains(
                                                            KnowledgeService.money(
                                                                            rules
                                                                                    .maxTripBudgetCents())
                                                                    + "元"))
                                    || (rules.railClass() != null
                                            && chunk.text()
                                                    .contains(
                                                            "SECOND_CLASS".equals(rules.railClass())
                                                                    ? "二等座"
                                                                    : "一等座")))
                                citations.add(
                                        new Citation(
                                                source.document().id(),
                                                source.document().title(),
                                                source.version().version(),
                                                chunk.paragraph(),
                                                chunk.text(),
                                                1));
                        }
                    }
                    return new Evaluation(
                            violations.isEmpty(),
                            violations.stream().distinct().toList(),
                            List.copyOf(citations));
                });
    }

    /** 仅给查询涉及的结构化规则报告冲突；不声称理解任意自然语言条款冲突。 */
    static List<String> conflicts(List<Source> sources, Set<String> queryTerms) {
        List<String> conflicts = new ArrayList<>();
        for (String topic : List.of("酒店", "预算", "高铁"))
            if ((queryTerms.contains(topic)
                            || (topic.equals("高铁")
                                    && (queryTerms.contains("席别") || queryTerms.contains("等座"))))
                    && values(sources, topic).size() > 1) conflicts.add(topic + "规则不一致，禁止自动裁决");
        return conflicts;
    }

    private static Set<String> values(List<Source> sources, String topic) {
        Set<String> values = new TreeSet<>();
        for (Source source : sources) {
            Rules rules = source.version().rules();
            Object value =
                    switch (topic) {
                        case "酒店" -> rules.hotelLimitCents();
                        case "预算" -> rules.maxTripBudgetCents();
                        default -> rules.railClass();
                    };
            if (value != null) values.add(value.toString());
        }
        return values;
    }
}

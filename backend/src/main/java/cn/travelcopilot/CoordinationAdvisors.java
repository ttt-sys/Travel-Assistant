package cn.travelcopilot;

import cn.travelcopilot.CoordinationModels.*;
import cn.travelcopilot.Models.*;

import org.springframework.stereotype.Service;

import java.util.*;

/** 两个只读专门角色。依赖中没有审批、报销提交、预订或支付写入口。 */
@Service
public class CoordinationAdvisors {
    private final PolicyRules policies;
    private final AttachmentService attachments;

    public CoordinationAdvisors(PolicyRules policies, AttachmentService attachments) {
        this.policies = policies;
        this.attachments = attachments;
    }

    /** 展示候选时复用当前组织硬规则，避免旧的基础差标标记与核对结果矛盾。 */
    public List<Plan> checkCandidates(Actor actor, Trip trip, List<Plan> candidates) {
        return candidates.stream().map(plan -> policies.apply(actor, trip, plan)).toList();
    }

    /** 返回方案问题与制度引用；已提交申请使用冻结依据，建议永远不能替代经理审核。 */
    public Advice approval(Actor actor, Trip trip, List<Plan> candidates) {
        List<Finding> findings = new ArrayList<>();
        Map<String, KnowledgeModels.Citation> citations = new LinkedHashMap<>();
        if (candidates.isEmpty()) findings.add(new Finding("NO_PLANS", "尚无方案，请先规划并选择行程"));
        for (Plan plan : candidates) {
            var evaluation =
                    trip.approvedPlan == null
                            ? policies.evaluate(actor, trip, plan)
                            : policies.saved(trip);
            if (evaluation == null) {
                findings.add(new Finding("LEGACY_POLICY", "历史申请没有制度快照，请人工核对"));
                continue;
            }
            for (String violation : evaluation.violations())
                findings.add(new Finding("POLICY_VIOLATION", plan.title() + "：" + violation));
            for (var citation : evaluation.sources())
                citations.put(
                        citation.documentId()
                                + ":"
                                + citation.version()
                                + ":"
                                + citation.paragraph(),
                        citation);
        }
        return new Advice(
                "已核对 " + candidates.size() + " 个方案。仅供审批参考，须由经理在正式入口审核。",
                List.copyOf(findings),
                List.copyOf(citations.values()),
                List.of(),
                null);
    }

    /** 仅对数据库已有费用和附件元数据做核对；没有 OCR，不推测票据金额或真实性。 */
    public Advice expense(Actor actor, Trip trip) {
        var receipts = attachments.list(actor, trip.id);
        Set<String> receiptNumbers = new LinkedHashSet<>();
        for (var receipt : receipts) receiptNumbers.add(receipt.receiptNo());
        List<Finding> findings = new ArrayList<>();
        if (trip.booking == null) findings.add(new Finding("BOOKING_REQUIRED", "尚无预订结果，不能提交报销"));
        if (trip.expense == null || trip.expense.items().isEmpty()) {
            findings.add(new Finding("EXPENSE_ITEMS_REQUIRED", "尚未保存费用明细，请人工填写类别、日期、金额和票据编号"));
        } else {
            Set<String> used = new HashSet<>();
            for (ExpenseLine item : trip.expense.items()) {
                if (!receiptNumbers.contains(item.receiptNo()))
                    findings.add(
                            new Finding("RECEIPT_REQUIRED", "缺少票据 " + item.receiptNo() + " 的凭证"));
                if (!used.add(item.receiptNo()))
                    findings.add(new Finding("DUPLICATE_RECEIPT", "存在重复票据编号"));
            }
            for (String receipt : receiptNumbers)
                if (!used.contains(receipt))
                    findings.add(new Finding("UNUSED_RECEIPT", "票据 " + receipt + " 尚未关联费用"));
        }
        return new Advice(
                "已整理 " + receipts.size() + " 份凭证。金额和票据真实性须人工核对，最终由财务审核。",
                List.copyOf(findings),
                List.of(),
                List.copyOf(receiptNumbers),
                trip.expense == null ? null : trip.expense.totalCents());
    }
}

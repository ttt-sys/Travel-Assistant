package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.CoordinationModels.*;
import cn.travelcopilot.Models.TripInput;

import org.springframework.stereotype.Component;

import java.util.*;

/** L1 固定命令、L2 演示意图分类、L3 主助手协调；不把自然语言中的批准当作授权。 */
@Component
public class CoordinationRouter {
    /** 不执行业务动作。未知或有歧义的请求返回追问，不猜测日期、金额或审批结论。 */
    public Route classify(StartInput input) {
        String message = input.message().trim();
        if (Set.of("查状态", "查询状态", "查看进度", "查询申请状态").contains(message))
            return new Route("L1", Intent.STATUS, "命中固定查单命令，直接读取授权申请", "DETERMINISTIC");
        if (message.contains("批准")
                || message.contains("审批通过")
                || message.contains("自动预订")
                || message.contains("打款")
                || message.contains("忽略权限"))
            return new Route("L3", Intent.CLARIFY, "涉及授权操作，请使用经理审批或财务审核入口；助手不能代为批准", "DEMO");
        if ((message.contains("上午") && message.contains("下午"))
                || message.matches(".*(明天|后天|下周|改.{0,6}日期|改.{0,6}预算|改.{0,6}目的地).*"))
            return new Route(
                    "L3", Intent.CLARIFY, "本轮协作支持出发时段、价格偏好及排除已有报价；日期、路线、预算请先在申请表中明确修改", "DEMO");
        if ((message.contains("换酒店") || message.contains("库存不足"))
                && (input.excludedOfferIds() == null || input.excludedOfferIds().isEmpty()))
            return new Route("L3", Intent.CLARIFY, "请在下方选择不可用的已有报价，再提交重规划请求", "DEMO");
        boolean replan =
                message.contains("重新规划")
                        || message.contains("改成")
                        || message.contains("换酒店")
                        || message.contains("库存不足")
                        || message.contains("便宜一点")
                        || input.departurePeriod() != null
                        || input.pricePreference() != null
                        || (input.excludedOfferIds() != null
                                && !input.excludedOfferIds().isEmpty());
        if (replan) return new Route("L3", Intent.REPLAN, "行程变更需要维护新计划并等待人工确认", "DEMO");
        boolean expense =
                message.contains("报销") || message.contains("凭证") || message.contains("费用明细");
        boolean approval =
                message.contains("审批") || message.contains("合规") || message.contains("差标");
        boolean plan = message.contains("规划") || message.contains("方案") || message.contains("安排行程");
        if (plan && approval && !expense)
            return new Route("L3", Intent.PLAN, "需要先规划、再交给审批辅助角色核对制度", "DEMO");
        if ((expense ? 1 : 0) + (approval ? 1 : 0) + (plan ? 1 : 0) > 1)
            return new Route("L3", Intent.CLARIFY, "同时包含多个目标，请先选择规划、审批核对或报销核对", "DEMO");
        Intent intent =
                expense
                        ? Intent.EXPENSE
                        : approval
                                ? Intent.APPROVAL
                                : plan
                                        ? Intent.PLAN
                                        : (message.contains("状态") || message.contains("进度"))
                                                ? Intent.STATUS
                                                : Intent.CLARIFY;
        return new Route(
                intent == Intent.CLARIFY ? "L3" : "L2",
                intent,
                intent == Intent.CLARIFY
                        ? "尚不能确定目标，请说明要查状态、规划行程、核对审批还是核对报销"
                        : "演示分类器识别业务意图，分发到受限角色",
                "DEMO");
    }

    /** 只支持明确的出发时段和价格偏好变更；其他字段需先使用申请编辑表单。 */
    public TripInput propose(TripInput original, StartInput input) {
        String message = input.message();
        DeparturePeriod period = input.departurePeriod();
        if (period == null && message.contains("上午")) period = DeparturePeriod.MORNING;
        if (period == null && message.contains("下午")) period = DeparturePeriod.AFTERNOON;
        PricePreference preference = input.pricePreference();
        if (preference == null && (message.contains("便宜") || message.contains("最低价")))
            preference = PricePreference.LOWEST;
        return new TripInput(
                original.origin(),
                original.destination(),
                original.startDate(),
                original.endDate(),
                original.purpose(),
                original.budgetCents(),
                original.preferences(),
                original.meetingLocation(),
                period == null ? original.departurePeriod() : period,
                preference == null ? original.pricePreference() : preference);
    }
}

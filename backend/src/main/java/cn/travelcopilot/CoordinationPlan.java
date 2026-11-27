package cn.travelcopilot;

import cn.travelcopilot.CoordinationModels.*;

import java.util.*;

/** 固定能力白名单生成有依赖的执行计划；文档和用户文本不能增加任意工具节点。 */
final class CoordinationPlan {
    private CoordinationPlan() {}

    static List<Node> create(Intent intent) {
        Node root =
                node(
                        AgentKind.SUPERVISOR,
                        "主助手 · 协调与汇总",
                        null,
                        List.of("route", "delegate", "summarize"));
        List<Node> nodes = new ArrayList<>(List.of(root));
        if (intent == Intent.PLAN || intent == Intent.REPLAN) {
            Node planner =
                    node(
                            AgentKind.PLANNER,
                            "规划助手 · 查询与组合候选",
                            root.id,
                            List.of(
                                    "get_application",
                                    "read_policy",
                                    "search_transport",
                                    "search_hotels",
                                    "calculate_budget"));
            planner.maxToolSteps = 8;
            nodes.add(planner);
            Node approval =
                    node(
                            AgentKind.APPROVAL_ASSISTANT,
                            "审批助手 · 核对方案和制度",
                            root.id,
                            List.of("read_application", "evaluate_policy"));
            approval.dependsOn = List.of(planner.id);
            nodes.add(approval);
        } else if (intent == Intent.APPROVAL) {
            nodes.add(
                    node(
                            AgentKind.APPROVAL_ASSISTANT,
                            "审批助手 · 核对方案和制度",
                            root.id,
                            List.of("read_application", "evaluate_policy")));
        } else if (intent == Intent.EXPENSE) {
            nodes.add(
                    node(
                            AgentKind.EXPENSE_ASSISTANT,
                            "报销助手 · 整理费用与凭证",
                            root.id,
                            List.of("read_expense", "list_receipts")));
        }
        root.maxToolSteps = nodes.size() + 1;
        return nodes;
    }

    private static Node node(AgentKind agent, String title, String parentId, List<String> tools) {
        Node node = new Node();
        node.agent = agent;
        node.title = title;
        node.parentId = parentId;
        node.tools = tools;
        node.maxToolSteps = tools.size();
        return node;
    }

    static void finish(Node node, Advice output, long nowMillis) {
        node.status = State.SUCCEEDED;
        node.output = output;
        node.finishedAtMs = nowMillis;
    }

    static Advice summary(String message) {
        return new Advice(message, List.of(), List.of(), List.of(), null);
    }
}

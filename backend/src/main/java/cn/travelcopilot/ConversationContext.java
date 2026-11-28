package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.*;

import java.util.*;

/** 有界上下文。保留完整用户/助手轮次，当前草稿始终作为权威事实单独提供。 */
public final class ConversationContext {
    private ConversationContext() {}

    public record Window(
            List<Turn> turns,
            int originalChars,
            int retainedChars,
            int omittedTurns,
            String summary) {}

    /** 历史最多6000字符和十轮；不截断轮次，不将历史里的授权或数字重新推断成事实。 */
    public static Window build(Conversation conversation) {
        List<Turn> retained = new ArrayList<>();
        int chars = 0;
        List<Turn> history = conversation.turns();
        for (int index = history.size() - 1; index >= 0 && retained.size() < 10; index--) {
            Turn turn = history.get(index);
            int size = turn.userContent().length() + turn.reply().length();
            if (chars + size > 6000) break;
            retained.addFirst(turn);
            chars += size;
        }
        int original =
                history.stream()
                        .mapToInt(turn -> turn.userContent().length() + turn.reply().length())
                        .sum();
        int omitted = history.size() - retained.size();
        String summary =
                omitted == 0
                        ? ""
                        : "已压缩前"
                                + omitted
                                + "轮。历史修改的最终结果以当前结构化草稿为准；未知或已清空字段仍未知。历史未明确写入草稿的要求需再次询问，不推断批准或订单状态。";
        return new Window(List.copyOf(retained), original, chars, omitted, summary);
    }
}

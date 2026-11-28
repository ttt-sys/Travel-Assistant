package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.Conversation;
import cn.travelcopilot.Models.Actor;

import java.time.Clock;
import java.util.LinkedHashMap;

/** 最多128条、30秒TTL的不可变上下文窗口缓存；调用者必须先读取并鉴权最新会话。 */
public final class ContextCache {
    private record Key(String organizationId, String ownerId, String id, int version) {}

    private record Entry(ConversationContext.Window window, long expiresAtMs) {}

    private final LinkedHashMap<Key, Entry> entries = new LinkedHashMap<>();
    private final Clock clock;

    public ContextCache(Clock clock) {
        this.clock = clock;
    }

    /** 按组织、用户和会话版本隔离；不缓存身份、记忆、价格、库存或写操作结果。 */
    public synchronized ConversationContext.Window get(Actor actor, Conversation conversation) {
        long now = clock.millis();
        entries.entrySet().removeIf(entry -> entry.getValue().expiresAtMs() <= now);
        Key key =
                new Key(
                        actor.organizationId(),
                        actor.id(),
                        conversation.id(),
                        conversation.version());
        Entry found = entries.get(key);
        if (found != null) return found.window();
        var window = ConversationContext.build(conversation);
        if (entries.size() >= 128) entries.remove(entries.keySet().iterator().next());
        entries.put(key, new Entry(window, now + 30000));
        return window;
    }
}

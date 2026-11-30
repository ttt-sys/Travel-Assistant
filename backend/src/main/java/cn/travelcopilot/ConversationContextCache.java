package cn.travelcopilot;

import cn.travelcopilot.ConversationModels.Conversation;
import cn.travelcopilot.Models.Actor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** 可选Redis上下文缓存；先由调用方读取并鉴权当前会话，缓存不承担权限判断。 Redis不可用时退回128条本地缓存，并熔断5秒；不会缓存权限、偏好或业务副作用。 */
@Component
public class ConversationContextCache {
    private static final Logger LOG = LoggerFactory.getLogger(ConversationContextCache.class);
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final int MAX_VALUE_CHARS = 64_000;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Clock clock;
    private final ContextCache local;
    private final AtomicLong retryAtMillis = new AtomicLong();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder fallbacks = new LongAdder();

    @org.springframework.beans.factory.annotation.Autowired
    public ConversationContextCache(
            StringRedisTemplate redis,
            ObjectMapper json,
            @Value("${travel.context.redis-enabled:false}") boolean enabled) {
        this(redis, json, enabled, Clock.systemUTC());
    }

    ConversationContextCache(
            StringRedisTemplate redis, ObjectMapper json, boolean enabled, Clock clock) {
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
        this.clock = clock;
        this.local = new ContextCache(clock);
    }

    /** 返回完整轮次窗口；Redis读写/序列化失败均有界降级，不把缓存错误写成业务成功。 */
    public ConversationContext.Window get(Actor actor, Conversation conversation) {
        if (!enabled || clock.millis() < retryAtMillis.get()) return local.get(actor, conversation);
        String key = cacheKey(actor, conversation);
        try {
            String stored = redis.opsForValue().get(key);
            if (stored != null) {
                if (stored.length() > MAX_VALUE_CHARS)
                    throw new IllegalArgumentException("Oversized context cache");
                ConversationContext.Window window =
                        json.readValue(stored, ConversationContext.Window.class);
                validate(window, conversation);
                hits.increment();
                return window;
            }
            misses.increment();
            var window = local.get(actor, conversation);
            String encoded = json.writeValueAsString(window);
            if (encoded.length() <= MAX_VALUE_CHARS) redis.opsForValue().set(key, encoded, TTL);
            return window;
        } catch (org.springframework.dao.DataAccessException
                | JsonProcessingException
                | IllegalArgumentException failure) {
            fallbacks.increment();
            long now = clock.millis();
            long previous = retryAtMillis.getAndUpdate(value -> Math.max(value, now + 5000));
            // 不记录异常正文，避免Redis URL中的密码及缓存原文进入日志。
            if (previous <= now)
                LOG.warn(
                        "Context cache unavailable or invalid; using bounded local cache for 5"
                                + " seconds");
            return local.get(actor, conversation);
        }
    }

    private void validate(ConversationContext.Window window, Conversation conversation) {
        var history = conversation.turns();
        if (window == null
                || window.turns() == null
                || window.turns().stream()
                        .anyMatch(
                                turn ->
                                        turn == null
                                                || turn.userContent() == null
                                                || turn.reply() == null)
                || window.turns().size() > 10
                || window.turns().size() > history.size())
            throw new IllegalArgumentException("Invalid window");
        int omitted = history.size() - window.turns().size();
        int originalChars =
                history.stream()
                        .mapToInt(turn -> turn.userContent().length() + turn.reply().length())
                        .sum();
        int retainedChars =
                window.turns().stream()
                        .mapToInt(turn -> turn.userContent().length() + turn.reply().length())
                        .sum();
        if (!history.subList(omitted, history.size()).equals(window.turns())
                || retainedChars > 6000
                || retainedChars != window.retainedChars()
                || originalChars != window.originalChars()
                || omitted != window.omittedTurns()
                || !ConversationContext.summary(omitted).equals(window.summary()))
            throw new IllegalArgumentException("Context does not match authorized conversation");
    }

    /** 摘要键不包含原文；版本和权限身份发生变化后不复用旧项，旧键最多保留30秒。 */
    static String cacheKey(Actor actor, Conversation conversation) {
        return "travel:context:v1:"
                + digest(
                        actor.organizationId()
                                + "\n"
                                + actor.id()
                                + "\n"
                                + conversation.id()
                                + "\n"
                                + conversation.version());
    }

    private static String digest(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    /** 进程内诊断计数，不含身份或原文；仅供测试/运维代码，不暴露跨组织HTTP指标。 */
    CacheStats stats() {
        return new CacheStats(hits.sum(), misses.sum(), fallbacks.sum());
    }

    record CacheStats(long redisHits, long redisMisses, long fallbacks) {}
}

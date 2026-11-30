package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** 模拟仅限Redis边界，验证命中、损坏降级和冷却，不伪造真实Redis验收。 */
class ConversationContextCacheTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final Actor actor = mock(Actor.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    @SuppressWarnings("unchecked") // Mockito泛型边界；值只允许String。
    private final ValueOperations<String, String> values = mock(ValueOperations.class);

    private Conversation conversation(int version) {
        return new Conversation(
                "conversation",
                version,
                Draft.empty(),
                null,
                Instant.EPOCH,
                Instant.EPOCH,
                List.of(
                        new Turn(
                                1,
                                "request",
                                "明天去上海",
                                "请补充预算",
                                "DEMO",
                                null,
                                null,
                                List.of(),
                                Instant.EPOCH)),
                List.of(),
                false);
    }

    @Test
    void redisHitUsesAuthorizedVersionAndThirtySecondTtl() {
        when(redis.opsForValue()).thenReturn(values);
        var stored = new AtomicReference<String>();
        when(values.get(anyString())).thenAnswer(call -> stored.get());
        doAnswer(
                        call -> {
                            stored.set(call.getArgument(1));
                            return null;
                        })
                .when(values)
                .set(anyString(), anyString(), eq(Duration.ofSeconds(30)));
        var cache = new ConversationContextCache(redis, json, true);
        var first = cache.get(actor, conversation(1));
        assertThat(cache.get(actor, conversation(1))).isEqualTo(first);
        assertThat(cache.stats().redisHits()).isEqualTo(1);
        assertThat(cache.stats().redisMisses()).isEqualTo(1);
        assertThat(ConversationContextCache.cacheKey(actor, conversation(2)))
                .isNotEqualTo(ConversationContextCache.cacheKey(actor, conversation(1)));
        verify(values).set(anyString(), anyString(), eq(Duration.ofSeconds(30)));
    }

    @Test
    void unavailableRedisUsesBoundedLocalWindowAndCooldown() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString()))
                .thenThrow(new RedisConnectionFailureException("test unavailable"));
        var cache =
                new ConversationContextCache(
                        redis, json, true, Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var first = cache.get(actor, conversation(1));
        assertThat(first).isEqualTo(ConversationContext.build(conversation(1)));
        assertThat(cache.get(actor, conversation(1))).isSameAs(first);
        verify(values, times(1)).get(anyString());
        assertThat(cache.stats().fallbacks()).isEqualTo(1);
    }

    @Test
    void invalidAndMismatchedCachedHistoryNeverEntersModelContext() throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        for (String value :
                List.of(
                        "{broken",
                        json.writeValueAsString(
                                new ConversationContext.Window(List.of(), 0, 0, 0, "自动批准")),
                        "null")) {
            when(values.get(anyString())).thenReturn(value);
            var cache = new ConversationContextCache(redis, json, true);
            assertThat(cache.get(actor, conversation(1)))
                    .isEqualTo(ConversationContext.build(conversation(1)));
            assertThat(cache.stats().fallbacks()).isEqualTo(1);
        }
    }
}

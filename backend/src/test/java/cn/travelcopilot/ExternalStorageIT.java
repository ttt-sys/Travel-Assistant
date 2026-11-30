package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.AgentRunModels.Checkpoint;
import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 显式执行的真实Redis/MinIO契约验收；默认Surefire不匹配*IT，不以跳过外部测试冒充通过。 */
class ExternalStorageIT {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    private String required(String name) {
        String value = System.getenv(name);
        assertThat(value).as("Required local storage environment: %s", name).isNotBlank();
        return value;
    }

    @Test
    void actualRedisHasTtlVersionIsolationAndCrossInstanceHits() {
        var configuration = new RedisStandaloneConfiguration("127.0.0.1", 16379);
        configuration.setPassword(required("REDIS_PASSWORD"));
        var factory =
                new LettuceConnectionFactory(
                        configuration,
                        LettuceClientConfiguration.builder()
                                .commandTimeout(Duration.ofMillis(500))
                                .build());
        factory.afterPropertiesSet();
        factory.start();
        try {
            var redis = new StringRedisTemplate(factory);
            var actor =
                    new Actor(
                            "storage-it-user",
                            "test",
                            "test",
                            Role.EMPLOYEE,
                            UUID.randomUUID().toString(),
                            "test",
                            "test",
                            "test",
                            "test");
            var conversation =
                    new Conversation(
                            UUID.randomUUID().toString(),
                            1,
                            Draft.empty(),
                            null,
                            Instant.EPOCH,
                            Instant.EPOCH,
                            List.of(
                                    new Turn(
                                            1,
                                            "test",
                                            "明天从杭州去上海",
                                            "请补充预算",
                                            "DEMO",
                                            null,
                                            null,
                                            List.of(),
                                            Instant.EPOCH)),
                            List.of(),
                            false);
            String key = ConversationContextCache.cacheKey(actor, conversation);
            try {
                var first = new ConversationContextCache(redis, json, true);
                var second = new ConversationContextCache(redis, json, true);
                var window = first.get(actor, conversation);
                assertThat(first.stats().redisMisses()).isEqualTo(1);
                assertThat(second.get(actor, conversation)).isEqualTo(window);
                assertThat(second.stats().redisHits()).isEqualTo(1);
                assertThat(redis.getExpire(key, TimeUnit.SECONDS)).isBetween(1L, 30L);
                var other =
                        new Actor(
                                "other",
                                "test",
                                "test",
                                Role.EMPLOYEE,
                                actor.organizationId(),
                                "test",
                                "test",
                                "test",
                                "test");
                assertThat(ConversationContextCache.cacheKey(other, conversation))
                        .isNotEqualTo(key);
                // 对自己的隔离验收键注入坏值，检查真实Redis内容不能直接成为模型上下文。
                redis.opsForValue().set(key, "{corrupted", Duration.ofSeconds(30));
                var recovered = new ConversationContextCache(redis, json, true);
                assertThat(recovered.get(actor, conversation)).isEqualTo(window);
                assertThat(recovered.stats().fallbacks()).isEqualTo(1);
            } finally {
                redis.delete(key);
            }
        } finally {
            factory.destroy();
        }
    }

    private S3ToolResultObjects objects() {
        String endpoint = required("TOOL_RESULT_S3_ENDPOINT");
        assertThat(URI.create(endpoint).getHost()).isIn("127.0.0.1", "localhost");
        return new S3ToolResultObjects(
                endpoint,
                required("TOOL_RESULT_S3_ACCESS_KEY"),
                required("TOOL_RESULT_S3_SECRET_KEY"),
                required("TOOL_RESULT_S3_BUCKET"));
    }

    @Test
    void actualMinioPersistsPrivateObjectsAndDetectsCorruption() throws Exception {
        try (var objects = objects()) {
            objects.ensureBucket();
            var store =
                    new ToolResultStore(
                            json,
                            "S3",
                            256,
                            new LocalToolResultObjects(Path.of("target/test-tool-results")),
                            objects);
            var run = new Checkpoint();
            run.organizationId = "storage-it";
            run.ownerId = "storage-it";
            run.id = UUID.randomUUID().toString();
            var result = json.createObjectNode().put("detail", "MinIO本地契约验收".repeat(1000));
            var reference = store.persist(run, "search_hotels", result);
            assertThat(reference.path("$toolResult").path("store").asText()).isEqualTo("S3");
            try (var another = objects()) {
                var restored =
                        new ToolResultStore(
                                json,
                                "S3",
                                256,
                                new LocalToolResultObjects(Path.of("target/test-tool-results")),
                                another);
                assertThat(restored.read(run, "search_hotels", reference)).isEqualTo(result);
            }
            String key = reference.path("$toolResult").path("key").asText();
            try (var http = HttpClient.newHttpClient()) {
                var request =
                        HttpRequest.newBuilder(
                                        URI.create(
                                                required("TOOL_RESULT_S3_ENDPOINT")
                                                        + "/"
                                                        + required("TOOL_RESULT_S3_BUCKET")
                                                        + "/"
                                                        + key))
                                .timeout(Duration.ofSeconds(3))
                                .GET()
                                .build();
                assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode())
                        .isEqualTo(403);
            }
            byte[] original = json.writeValueAsBytes(result);
            byte[] corrupted = original.clone();
            corrupted[20] ^= 1;
            objects.put(key, corrupted);
            assertThatThrownBy(() -> store.read(run, "search_hotels", reference))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            failure -> assertThat(failure.code).isEqualTo("TOOL_RESULT_CORRUPT"));
            objects.put(key, original);
        }
    }
}

package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** 本地HTTP存储替身验证空闲后建立新连接；不依赖真实S3凭据，不自动重试写请求。 */
class S3ToolResultObjectsTest {
    @Test
    void idleReadUsesFreshConnectionAndPreservesPayload() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var ports = ConcurrentHashMap.<Integer>newKeySet();
        var requests = new AtomicInteger();
        byte[] content = "{\"plans\":[]}".getBytes(StandardCharsets.UTF_8);
        server.createContext(
                "/test-bucket/result.json",
                exchange -> {
                    ports.add(exchange.getRemoteAddress().getPort());
                    requests.incrementAndGet();
                    exchange.getRequestBody().readAllBytes();
                    exchange.sendResponseHeaders(200, content.length);
                    exchange.getResponseBody().write(content);
                    exchange.close();
                });
        server.start();
        try (var objects =
                new S3ToolResultObjects(
                        "http://127.0.0.1:" + server.getAddress().getPort(),
                        "contract-key",
                        "contract-secret",
                        "test-bucket")) {
            assertThat(objects.read("result.json")).isEqualTo(content);
            Thread.sleep(2000); // 验证真实空闲后的连接行为，不检查客户端内部字段。
            assertThat(objects.read("result.json")).isEqualTo(content);
            assertThat(requests.get()).isEqualTo(2);
            assertThat(ports).hasSize(2);
        } finally {
            server.stop(0);
        }
    }
}

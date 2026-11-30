package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.Models.TripInput;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** 使用本地 HTTP 替身验证真实模型适配器契约，不声称完成外部模型联调。 */
class PlannerContractTest {
    final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());

    TripInput input() {
        return new TripInput(
                "杭州",
                "上海",
                LocalDate.now().plusDays(3),
                LocalDate.now().plusDays(5),
                "客户验收会议",
                200000,
                "经济优先");
    }

    final java.util.concurrent.atomic.AtomicReference<String> request =
            new java.util.concurrent.atomic.AtomicReference<>();

    @Test
    void liveResponseCannotChangeServerPrice() throws Exception {
        String content =
                "{\"recommendations\":[{\"id\":\"plan-1\",\"reason\":\"住宿更舒适\",\"totalCents\":1},{\"id\":\"plan-0\",\"reason\":\"预算更充足\"}]}";
        HttpServer server = server(content);
        try {
            var result = planner(server).planWithUsage(input(), 512, "已发布的排序指令").plans();
            var payload = json.readTree(request.get());
            assertThat(payload.path("messages").get(0).path("content").asText())
                    .isEqualTo("已发布的排序指令");
            assertThat(payload.path("max_tokens").asInt()).isEqualTo(512);
            assertThat(result.getFirst().id()).isEqualTo("plan-1");
            assertThat(result.getFirst().totalCents()).isEqualTo(101600);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void inventedCandidateIsRejected() throws Exception {
        HttpServer server =
                server(
                        "{\"recommendations\":[{\"id\":\"invented\",\"reason\":\"test\"},{\"id\":\"plan-0\",\"reason\":\"test\"}]}");
        try {
            assertThatThrownBy(() -> planner(server).plan(input()))
                    .isInstanceOf(BusinessException.class)
                    .hasMessage("模型选择了不存在的方案");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void missingLiveConfigDoesNotFallBackToDemo() {
        var planner = new ItineraryPlanner(json, "LIVE", "https://example.invalid/v1", "", "");
        assertThatThrownBy(() -> planner.plan(input()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("AI_API_KEY");
    }

    private ItineraryPlanner planner(HttpServer server) {
        return new ItineraryPlanner(
                json,
                "LIVE",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                "test-key",
                "test-model");
    }

    private HttpServer server(String content) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    request.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    byte[] response =
                            json.writeValueAsString(
                                            Map.of(
                                                    "choices",
                                                    List.of(
                                                            Map.of(
                                                                    "message",
                                                                    Map.of("content", content)))))
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(response);
                    }
                });
        server.start();
        return server;
    }
}

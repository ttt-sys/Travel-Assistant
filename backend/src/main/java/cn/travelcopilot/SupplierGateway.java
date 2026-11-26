package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.FulfillmentModels.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 有界 HTTP 边界；连接失败、坏响应均视为未知，不能据此重建订单。 */
@Component
public class SupplierGateway {
    private final ObjectMapper mapper;
    private final URI base;
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public SupplierGateway(
            ObjectMapper mapper,
            @Value("${travel.supplier.url:http://127.0.0.1:8097}") String url) {
        this.mapper = mapper;
        this.base = URI.create(url);
        require(
                "http".equals(base.getScheme())
                        && Set.of("127.0.0.1", "localhost").contains(base.getHost()),
                500,
                "SUPPLIER_CONFIG",
                "模拟供应商必须为本机 HTTP 地址");
    }

    /** 供应商独立计算价格与库存；调用方必须与审批快照逐项比较。 */
    public List<Quote> quotes(Task task) {
        JsonNode response =
                call(
                        "/quotes",
                        Map.of(
                                "organizationId",
                                task.organizationId,
                                "request",
                                task.request,
                                "offers",
                                task.plan.offers(),
                                "mode",
                                task.mode,
                                "legacy",
                                task.plan.id().startsWith("plan-")));
        JsonNode values = response.path("quotes");
        require(
                values.isArray() && values.size() == task.plan.offers().size(),
                502,
                "SUPPLIER_INVALID",
                "供应商报价数量错误");
        List<Quote> quotes = new ArrayList<>();
        for (int index = 0; index < values.size(); index++) {
            JsonNode value = values.get(index);
            Quote quote =
                    new Quote(
                            value.path("quoteId").asText(),
                            value.path("offerId").asText(),
                            value.path("kind").asText(),
                            value.path("amountCents").asLong(-1),
                            value.path("expiresAtMs").asLong(),
                            value.path("available").asInt(-1));
            var offer = task.plan.offers().get(index);
            require(
                    quote.quoteId().matches("[a-f0-9-]{36}")
                            && offer.id().equals(quote.offerId())
                            && offer.kind().equals(quote.kind())
                            && quote.amountCents() > 0
                            && quote.amountCents() <= 10000000
                            && quote.available() >= 0,
                    502,
                    "SUPPLIER_INVALID",
                    "供应商报价内容错误");
            quotes.add(quote);
        }
        return List.copyOf(quotes);
    }

    /** 下单、查单与取消使用相同组织和业务键，取消重试只在人工显式授权后携带恢复标记。 */
    public Order order(Task task, Item item, String operation) {
        JsonNode value =
                call(
                        "/orders/" + operation,
                        Map.of(
                                "organizationId",
                                task.organizationId,
                                "key",
                                item.key,
                                "quoteId",
                                item.quote.quoteId(),
                                "operatorRetry",
                                task.operatorRetry));
        Order order =
                new Order(
                        value.path("key").asText(),
                        value.path("status").asText(),
                        value.path("orderNo").isTextual() ? value.path("orderNo").asText() : null,
                        value.path("amountCents").asLong(-1));
        require(
                item.key.equals(order.key())
                        && Set.of(
                                        "CONFIRMED",
                                        "REJECTED",
                                        "NOT_FOUND",
                                        "CANCELLED",
                                        "CANCEL_REJECTED")
                                .contains(order.status()),
                502,
                "SUPPLIER_INVALID",
                "供应商订单响应错误");
        if (!"NOT_FOUND".equals(order.status()))
            require(
                    order.amountCents() == item.quote.amountCents(),
                    502,
                    "SUPPLIER_INVALID",
                    "供应商订单金额不一致");
        if (Set.of("CONFIRMED", "CANCELLED", "CANCEL_REJECTED").contains(order.status()))
            require(
                    order.orderNo() != null && order.orderNo().matches("SIM-[a-f0-9-]{36}"),
                    502,
                    "SUPPLIER_INVALID",
                    "供应商订单号错误");
        return order;
    }

    private JsonNode call(String path, Object input) {
        try {
            var request =
                    HttpRequest.newBuilder(base.resolve(path))
                            .timeout(Duration.ofSeconds(4))
                            .header("Content-Type", "application/json")
                            .POST(
                                    HttpRequest.BodyPublishers.ofString(
                                            mapper.writeValueAsString(input)))
                            .build();
            var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            HttpResponse<String> response;
            try {
                response = future.get(5, TimeUnit.SECONDS);
            } finally {
                if (!future.isDone()) future.cancel(true);
            }
            require(
                    response.statusCode() == 200 && response.body().length() <= 32768,
                    503,
                    "SUPPLIER_UNKNOWN",
                    "供应商暂未返回可确认的结果");
            return mapper.readTree(response.body());
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "SUPPLIER_UNKNOWN", "供应商请求中断，等待查单");
        } catch (Exception ex) {
            throw new BusinessException(503, "SUPPLIER_UNKNOWN", "供应商连接或响应异常，等待查单");
        }
    }
}

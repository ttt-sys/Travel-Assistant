package cn.travelcopilot;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 单次只推进一个外部动作；租约过期后其他实例按原订单键查询恢复。 */
@Component
@ConditionalOnProperty(
        name = "travel.fulfillment.worker-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class FulfillmentWorker {
    private final FulfillmentService service;

    public FulfillmentWorker(FulfillmentService service) {
        this.service = service;
    }

    @Scheduled(fixedDelay = 400, initialDelay = 2000)
    public void advance() {
        service.tick();
    }
}

package cn.travelcopilot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;

/** 根任务行锁保护多实例推进；节点结果落库，进程重启后继续未完成依赖。 */
@Component
@EnableScheduling
@ConditionalOnProperty(
        name = "travel.coordination.worker-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class CoordinationWorker {
    private static final Logger LOG = LoggerFactory.getLogger(CoordinationWorker.class);
    private final CoordinationService service;

    public CoordinationWorker(CoordinationService service) {
        this.service = service;
    }

    @Scheduled(fixedDelay = 500, initialDelay = 1800)
    public void dispatch() {
        try {
            service.tick();
        } catch (RuntimeException ex) {
            LOG.error("Coordination dispatch failed; persisted tasks retained", ex);
        }
    }
}

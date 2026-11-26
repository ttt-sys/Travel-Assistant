package cn.travelcopilot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 数据库轮询工作器。每轮最多一个工具；多实例通过持久化租约互斥，退出时未完成租约可回收。 */
@Component
@EnableScheduling
@ConditionalOnProperty(
        name = "travel.agent.worker-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AgentRunWorker {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRunWorker.class);
    private final AgentRunService service;

    public AgentRunWorker(AgentRunService service) {
        this.service = service;
    }

    @Scheduled(fixedDelay = 250, initialDelay = 1500)
    public void dispatch() {
        try {
            service.tick();
        } catch (RuntimeException ex) {
            // 数据库故障不清空任务。下一轮继续扫描，未提交或过期租约均可以重新领取。
            LOG.error("Agent dispatcher failed; durable tasks remain recoverable", ex);
        }
    }
}

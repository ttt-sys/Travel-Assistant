package cn.travelcopilot;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/** 单独调度线程防止有界容器等待阻塞审批/预订任务。每实例最多同时执行一个报表。 */
@Component
@ConditionalOnProperty(
        name = "travel.analysis.worker-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class AnalysisWorker {
    private final AnalysisService service;

    public AnalysisWorker(AnalysisService service) {
        this.service = service;
    }

    @Bean(name = "analysisScheduler")
    public ThreadPoolTaskScheduler analysisScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("analysis-");
        return scheduler;
    }

    /** 显式保留原业务调度池；自定义沙箱调度器会使Boot的默认调度器自动配置退让。 */
    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler businessScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("business-");
        return scheduler;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 4000, scheduler = "analysisScheduler")
    public void dispatch() {
        try {
            service.tick();
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Analysis dispatch failed; persisted tasks retained", failure);
        }
    }
}

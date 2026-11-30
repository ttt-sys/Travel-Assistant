package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.concurrent.*;

/** 防止新增沙箱调度器使Boot默认调度器退让后，所有既有任务意外共用沙箱等待线程。 */
class AnalysisSchedulerTest {
    @Configuration
    @EnableScheduling
    static class SchedulerConfiguration {
        @Bean
        AnalysisService analysisService() {
            return mock(AnalysisService.class);
        }

        @Bean
        Probe probe() {
            return new Probe();
        }
    }

    static class Probe {
        final CompletableFuture<String> observedThread = new CompletableFuture<>();

        @Scheduled(fixedDelay = 100, initialDelay = 100)
        public void defaultBusinessTask() {
            observedThread.complete(Thread.currentThread().getName());
        }
    }

    @Test
    void defaultBusinessJobsUseSeparateScheduler() throws Exception {
        try (var context =
                new AnnotationConfigApplicationContext(
                        SchedulerConfiguration.class, AnalysisWorker.class)) {
            var business = context.getBean("taskScheduler", ThreadPoolTaskScheduler.class);
            var analysis = context.getBean("analysisScheduler", ThreadPoolTaskScheduler.class);
            assertThat(business).isNotSameAs(analysis);
            assertThat(context.getBean(Probe.class).observedThread.get(5, TimeUnit.SECONDS))
                    .startsWith("business-");
            assertThat(analysis.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(1);
        }
    }
}

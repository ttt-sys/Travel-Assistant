package cn.travelcopilot;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;

/** 专用单线程调度器：远端超时不占用审批、预订或规划的调度线程，崩溃由数据库租约恢复。 */
@Component
@ConditionalOnProperty(
        name = "travel.a2a.worker-enabled",
        havingValue = "true",
        matchIfMissing = true)
public class RemoteExpenseWorker {
    private final RemoteExpenseService service;
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(
                    task -> {
                        Thread thread = new Thread(task, "remote-expense-worker");
                        thread.setDaemon(true);
                        return thread;
                    });

    public RemoteExpenseWorker(RemoteExpenseService service) {
        this.service = service;
    }

    @PostConstruct
    void start() {
        executor.scheduleWithFixedDelay(this::advance, 2, 1, TimeUnit.SECONDS);
    }

    private void advance() {
        try {
            service.tick();
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Remote expense scheduler failed", failure);
        }
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
    }
}

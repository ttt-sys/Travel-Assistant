package cn.travelcopilot.expenseagent;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 单线程推进持久化队列；重新计算无副作用，取消后不能发布迟到产物。 */
@Component
@ConditionalOnProperty(name = "agent.worker-enabled", havingValue = "true", matchIfMissing = true)
public class ExpenseTaskWorker {
    private final RemoteTaskRepository repository;
    private final ObjectMapper json;

    public ExpenseTaskWorker(RemoteTaskRepository repository, ObjectMapper json) {
        this.repository = repository;
        this.json = json;
    }

    @Scheduled(fixedDelay = 300, initialDelay = 1000)
    public void dispatch() {
        var task = repository.claim(System.currentTimeMillis());
        if (task == null) return;
        try {
            repository.complete(
                    task,
                    ExpenseAnalysis.analyze(
                            json.readValue(task.inputJson(), ExpenseAnalysis.Input.class)));
        } catch (Exception failure) {
            repository.fail(task);
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Remote expense analysis failed: {}", task.id(), failure);
        }
    }
}

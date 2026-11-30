package cn.travelcopilot.expenseagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 独立Java报销辅助进程，仅拥有自身任务库，不包含财务审批或主业务写入口。 */
@SpringBootApplication
@EnableScheduling
public class ExpenseAgentApplication {
    public static void main(String[] args) {
        SpringApplication.run(ExpenseAgentApplication.class, args);
    }
}

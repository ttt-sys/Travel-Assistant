package cn.travelcopilot;

import cn.travelcopilot.AnalysisModels.*;

/** 仅执行受控报表模板；生产实现必须使用隔离容器，无宿主脚本回退。测试可替换该边界。 */
public interface AnalysisSandbox {
    boolean configured();

    /** 在有界时间内返回结果或抛业务异常；输入不含凭据、文件路径与人员身份。 */
    Report execute(String executionId, Snapshot snapshot);

    /** 尝试停止本次执行。持久化取消先于此调用，迟到结果不得发布。 */
    void cancel(String executionId);
}

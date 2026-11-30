package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AnalysisModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 分析与业务写入隔离：只读取申请快照，下载和任务操作均限定组织与本人。 */
@Service
public class AnalysisService {
    private final AnalysisRepository repository;
    private final TripRepository trips;
    private final AnalysisSandbox sandbox;
    private final TransactionTemplate transaction;
    private final RuntimeGovernance governance;
    private final JsonCodec json;

    public AnalysisService(
            AnalysisRepository repository,
            TripRepository trips,
            AnalysisSandbox sandbox,
            TransactionTemplate transaction,
            RuntimeGovernance governance,
            ObjectMapper mapper) {
        this.repository = repository;
        this.trips = trips;
        this.sandbox = sandbox;
        this.transaction = RuntimeGovernance.readCommitted(transaction);
        this.governance = governance;
        this.json = new JsonCodec(mapper);
    }

    /** 返回管理员配置开关；不伪称 Docker 守护进程已通过健康检查。 */
    public boolean configured(Actor actor) {
        employee(actor);
        return sandbox.configured();
    }

    /** 幂等键绑定申请、版本和模板；重复请求返回原任务，绝不改写旧输入。 */
    public View start(Actor actor, String tripId, StartInput input) {
        employee(actor);
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "ANALYSIS");
                    repository.lockOwner(actor);
                    Task prior = repository.byRequest(actor, input.requestId());
                    if (prior != null) {
                        require(
                                prior.view().tripId().equals(tripId)
                                        && prior.view().tripVersion() == input.version()
                                        && prior.view().kind() == input.kind(),
                                409,
                                "IDEMPOTENCY_CONFLICT",
                                "请求标识已用于其他报表，请刷新后重试");
                        return prior.view();
                    }
                    var trip = trips.get(tripId, actor, true);
                    require(
                            trip.version == input.version(),
                            409,
                            "VERSION_CONFLICT",
                            "申请已更新，请刷新后生成报表");
                    requireConfigured();
                    repository.checkCapacity(actor);
                    Snapshot snapshot = snapshot(trip, input.kind());
                    String id = UUID.randomUUID().toString();
                    governance.admit(actor, "ANALYSIS", id, tripId, null);
                    repository.insert(
                            actor, tripId, input, snapshot, id, System.currentTimeMillis());
                    return repository.owned(actor, id).view();
                });
    }

    /** 最近50条本人任务元数据，不附带输入正文或产物内容。 */
    public List<View> list(Actor actor, String tripId) {
        employee(actor);
        trips.get(tripId, actor, false);
        return repository.list(actor, tripId);
    }

    /** 用于刷新后的进度恢复；不存在与无权访问统一返回404。 */
    public View get(Actor actor, String id) {
        employee(actor);
        return repository.owned(actor, id).view();
    }

    /** 先持久化取消屏障再停止容器；已经完成的任务不支持撤销历史结果。 */
    public View cancel(Actor actor, String id) {
        employee(actor);
        Task task =
                transaction.execute(
                        tx -> {
                            governance.lock(actor, "ANALYSIS");
                            repository.lockOwner(actor);
                            Task current = repository.owned(actor, id);
                            repository.cancel(current, System.currentTimeMillis());
                            return current;
                        });
        sandbox.cancel(task.executionId());
        return get(actor, id);
    }

    /** 失败任务最多执行3次；保留原始快照，新申请数据需创建新任务。 */
    public View retry(Actor actor, String id) {
        employee(actor);
        requireConfigured();
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "ANALYSIS");
                    repository.lockOwner(actor);
                    Task task = repository.owned(actor, id);
                    repository.checkCapacity(actor);
                    governance.admit(actor, "ANALYSIS", id, task.view().tripId(), id);
                    repository.retry(task, System.currentTimeMillis());
                    return repository.owned(actor, id).view();
                });
    }

    /** 过期访问实时拒绝，不依赖清理定时器；仅返回结构化报表，无存储路径或可执行内容。 */
    public Report report(Actor actor, String id) {
        employee(actor);
        Task task = repository.owned(actor, id);
        require(
                task.view().status() != State.EXPIRED
                        && (task.view().expiresAtMs() == 0
                                || task.view().expiresAtMs() > System.currentTimeMillis()),
                410,
                "ARTIFACT_EXPIRED",
                "报表已过期，请重新生成");
        require(task.view().status() == State.SUCCEEDED, 409, "REPORT_NOT_READY", "报表尚未生成成功");
        Report report = json.read(task.reportJson(), Report.class);
        validate(task, report);
        return report;
    }

    /** 仅从已授权且未过期的校验结果导出；文本单元格使用前缀防止公式注入。 */
    public byte[] csv(Actor actor, String id) {
        var report = report(actor, id);
        StringBuilder csv = new StringBuilder("\uFEFF项目,金额（分）,预算余额（分）\r\n");
        for (Row row : report.rows())
            csv.append(csvCell(row.label()))
                    .append(',')
                    .append(row.amountCents())
                    .append(',')
                    .append(row.remainingCents())
                    .append("\r\n");
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 调度器独立线程调用；锁事务内认领，容器在事务外执行，完成时核对租约和执行标识。 */
    public void tick() {
        repository.maintain(System.currentTimeMillis());
        if (!sandbox.configured()) return;
        Task task = transaction.execute(tx -> repository.claim(System.currentTimeMillis()));
        if (task == null) return;
        try {
            Report result = sandbox.execute(task.executionId(), task.snapshot());
            validate(task, result);
            repository.succeed(task, result, System.currentTimeMillis());
        } catch (BusinessException failure) {
            repository.fail(task, failure.code, System.currentTimeMillis());
        } catch (RuntimeException failure) {
            repository.fail(task, "REPORT_INVALID", System.currentTimeMillis());
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Analysis failed: {}", task.view().id(), failure);
        }
    }

    private Snapshot snapshot(Trip trip, Kind kind) {
        List<Entry> entries;
        if (kind == Kind.BUDGET_COMPARISON) {
            require(!trip.plans.isEmpty(), 409, "NO_PLAN", "请先生成行程方案");
            entries =
                    trip.plans.stream()
                            .map(plan -> new Entry(plan.title(), plan.totalCents()))
                            .toList();
        } else {
            require(
                    trip.expense != null && !trip.expense.items().isEmpty(),
                    409,
                    "NO_EXPENSE",
                    "请先登记费用");
            var totals = new TreeMap<String, Long>();
            trip.expense
                    .items()
                    .forEach(
                            line ->
                                    totals.merge(
                                            line.category(), line.amountCents(), Math::addExact));
            entries = new ArrayList<>();
            totals.forEach((category, amount) -> entries.add(new Entry(category, amount)));
        }
        require(entries.size() <= 30, 422, "ANALYSIS_INPUT_LIMIT", "报表最多30行");
        return new Snapshot(kind, trip.request.budgetCents(), entries);
    }

    /** 对容器输出进行独立算术复核，错误、重复或缺失行均不能成为可下载产物。 */
    private void validate(Task task, Report report) {
        require(
                report != null
                        && task.executionId().equals(report.executionId())
                        && report.rows() != null
                        && report.rows().size() == task.snapshot().entries().size(),
                502,
                "REPORT_INVALID",
                "报表结果格式不正确");
        long spent = 0;
        for (int index = 0; index < report.rows().size(); index++) {
            Row row = report.rows().get(index);
            Entry entry = task.snapshot().entries().get(index);
            spent =
                    task.view().kind() == Kind.EXPENSE_SUMMARY
                            ? Math.addExact(spent, entry.amountCents())
                            : entry.amountCents();
            require(
                    row != null
                            && Objects.equals(row.label(), entry.label())
                            && row.amountCents() == entry.amountCents()
                            && row.remainingCents() == task.snapshot().budgetCents() - spent,
                    502,
                    "REPORT_INVALID",
                    "报表金额与输入快照不一致");
        }
        require(
                json.write(report).getBytes(StandardCharsets.UTF_8).length
                        <= DockerAnalysisSandbox.MAX_OUTPUT_BYTES,
                422,
                "SANDBOX_OUTPUT_LIMIT",
                "报表输出超过限制");
    }

    private String csvCell(String value) {
        // Excel 可能将前导空白后的 = + - @ 解析为公式；所有文本列强制添加文本前缀。
        return "\"'" + value.replace("\"", "\"\"").replace('\r', ' ').replace('\n', ' ') + "\"";
    }

    private void employee(Actor actor) {
        TripService.role(actor, Role.EMPLOYEE);
    }

    private void requireConfigured() {
        require(sandbox.configured(), 503, "SANDBOX_NOT_CONFIGURED", "沙箱未配置，请先配置容器环境");
    }
}

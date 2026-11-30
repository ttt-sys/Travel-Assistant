package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AgentRunModels.*;
import cn.travelcopilot.AgentToolRegistry.ToolCall;
import cn.travelcopilot.AgentToolRegistry.ToolResult;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

/** 持久化规划状态机。只读工具在事务外执行，检查点落库受租约 token 和截止时间保护。 */
@Service
public class AgentRunService {
    private static final Logger LOG = LoggerFactory.getLogger(AgentRunService.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final long LEASE_MILLIS = 30_000;
    private final AgentRunRepository repository;
    private final TripService trips;
    private final AuthService auth;
    private final AgentToolRegistry tools;
    private final TransactionTemplate transaction;
    private final RuntimeGovernance governance;
    private final ExecutionHooks hooks;
    private final ToolResultStore resultStore;
    private final CapabilityGovernance capabilities;
    private final String aiMode;
    private final int maxSteps;
    private final int maxDecisions;
    private final long attemptTimeoutMillis;
    private final long stepTimeoutMillis;
    // 最多两个隔离工具线程和一个排队调用；超时工具不配合中断时也不会无限创建线程。
    private final ExecutorService executor =
            new ThreadPoolExecutor(
                    2,
                    2,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1),
                    Thread.ofPlatform().daemon().name("agent-tool-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());

    public AgentRunService(
            AgentRunRepository repository,
            TripService trips,
            AuthService auth,
            AgentToolRegistry tools,
            TransactionTemplate transaction,
            RuntimeGovernance governance,
            ExecutionHooks hooks,
            ToolResultStore resultStore,
            CapabilityGovernance capabilities,
            @Value("${travel.ai.mode:DEMO}") String aiMode,
            @Value("${travel.agent.max-steps:8}") int maxSteps,
            @Value("${travel.agent.max-decisions:18}") int maxDecisions,
            @Value("${travel.agent.attempt-timeout-ms:60000}") long attemptTimeoutMillis,
            @Value("${travel.agent.step-timeout-ms:5000}") long stepTimeoutMillis) {
        this.repository = repository;
        this.trips = trips;
        this.auth = auth;
        this.tools = tools;
        this.transaction = RuntimeGovernance.readCommitted(transaction);
        this.governance = governance;
        this.hooks = hooks;
        this.resultStore = resultStore;
        this.capabilities = capabilities;
        this.aiMode = aiMode;
        require(
                maxSteps >= 1
                        && maxSteps <= 12
                        && maxDecisions >= 1
                        && maxDecisions <= 36
                        && attemptTimeoutMillis >= 100
                        && attemptTimeoutMillis <= 120_000
                        && stepTimeoutMillis >= 10
                        && stepTimeoutMillis <= 20_000,
                500,
                "TASK_CONFIGURATION",
                "任务限额配置超出范围");
        this.maxSteps = maxSteps;
        this.maxDecisions = maxDecisions;
        this.attemptTimeoutMillis = attemptTimeoutMillis;
        this.stepTimeoutMillis = stepTimeoutMillis;
    }

    /** 创建本人当前版本的规划任务；相同请求或申请版本复用已有记录，不自动再次规划。 */
    public RunView start(Actor actor, String tripId, StartInput input) {
        TripService.role(actor, Role.EMPLOYEE);
        require("DEMO".equals(aiMode), 503, "TASK_DEMO_ONLY", "当前工具任务仅开放演示模式，请使用 DEMO 配置");
        require(
                input != null
                        && input.version() != null
                        && input.version() >= 0
                        && input.requestId() != null
                        && input.requestId().matches("[a-zA-Z0-9-]{1,36}"),
                400,
                "INVALID_INPUT",
                "任务版本或请求标识不合法");
        require(
                java.util.Set.of("rail", "flight").contains(input.transportSkill()),
                400,
                "INVALID_SKILL",
                "交通Skill不合法");
        try {
            return transaction.execute(tx -> createOrReplay(actor, tripId, input));
        } catch (DuplicateKeyException ex) {
            // 唯一键竞争事务完全退出后，在新事务中读取赢家并绑定别名，避开 MySQL 旧快照。
            // 创建任务不持有申请锁，避免与“任务锁→申请锁”的确认入口构成反向锁序。
            return transaction.execute(tx -> createOrReplay(actor, tripId, input));
        }
    }

    private RunView createOrReplay(Actor actor, String tripId, StartInput input) {
        governance.lock(actor, "PLANNING");
        Checkpoint replay = repository.findRequest(actor, input.requestId());
        if (replay != null) {
            checkRequest(replay, tripId, input.version());
            require(
                    replay.transportSkill.equals(input.transportSkill()),
                    409,
                    "IDEMPOTENCY_CONFLICT",
                    "相同请求不能改变交通Skill");
            return replay.view();
        }
        Trip trip = trips.get(actor, tripId);
        TripService.checkVersion(trip, input.version());
        TripService.state(trip, Status.DRAFT, Status.REJECTED);
        capabilities.authorize(
                actor, capabilities.planningIds(input.transportSkill(), trip.request));
        Checkpoint existing = repository.findVersion(actor, tripId, input.version());
        if (existing != null) {
            require(
                    existing.transportSkill.equals(input.transportSkill()),
                    409,
                    "SKILL_CONFLICT",
                    "当前申请版本已有另一交通Skill任务，请编辑申请后重新规划");
            repository.bindRequest(existing, input.requestId());
            return existing.view();
        }
        Checkpoint run = new Checkpoint();
        run.id = UUID.randomUUID().toString();
        run.organizationId = actor.organizationId();
        run.ownerId = actor.id();
        run.tripId = tripId;
        run.tripVersion = input.version();
        run.requestId = input.requestId();
        run.transportSkill = input.transportSkill();
        run.request = trip.request;
        run.skills = capabilities.loadPlanning(actor, run.transportSkill, run.request);
        run.status = RunStatus.QUEUED;
        run.maxSteps = maxSteps;
        run.maxDecisions = maxDecisions;
        run.createdAt = run.updatedAt = Instant.now();
        governance.admit(actor, "PLANNING", run.id, tripId, null);
        repository.insert(run);
        repository.event(run, "QUEUED", "任务已排队，使用演示选择器与模拟报价");
        repository.save(run, null, 0);
        return run.view();
    }

    /** 仅读取本人任务的脱敏视图；后台执行不依赖浏览器保持连接。 */
    public RunView get(Actor actor, String id) {
        TripService.role(actor, Role.EMPLOYEE);
        return repository.get(actor, id, false).view();
    }

    public List<RunView> list(Actor actor, String tripId) {
        TripService.role(actor, Role.EMPLOYEE);
        trips.get(actor, tripId);
        return repository.list(actor, tripId);
    }

    /** 按需读取本人成功工具结果；先查组织/用户范围，存储缺失或校验失败时明确报错，不重跑工具。 */
    public JsonNode result(Actor actor, String id, String toolName) {
        TripService.role(actor, Role.EMPLOYEE);
        Checkpoint run = repository.get(actor, id, false);
        require(run.results.containsKey(toolName), 404, "NOT_FOUND", "成功工具结果不存在或不可见");
        return resultStore.read(run, toolName, run.results.get(toolName));
    }

    /** 从 after 的下一条开始补发，未来游标拒绝；事件内容与检查点同事务持久化。 */
    public List<RunEvent> events(Actor actor, String id, int after) {
        RunView run = get(actor, id);
        require(after >= 0 && after <= run.lastEventSequence(), 400, "INVALID_CURSOR", "事件游标超出范围");
        return repository.events(actor, id, after);
    }

    /** 取消未完成任务并撤销执行租约，迟到结果无法提交；已保存的业务结果不能被取消。 */
    public RunView cancel(Actor actor, String id) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Checkpoint run = repository.get(actor, id, true);
                    if (run.status == RunStatus.CANCELLED) return run.view();
                    require(run.status != RunStatus.SUCCEEDED, 409, "TASK_STATE", "任务已完成，不能取消");
                    finishRunningStep(run, "任务已取消，本轮未完成的结果不会写入");
                    run.status = RunStatus.CANCELLED;
                    run.errorCode = null;
                    run.errorMessage = null;
                    repository.event(run, "CANCELLED", "已取消；已完成的查询检查点仍保留");
                    repository.save(run, null, 0);
                    return run.view();
                });
    }

    /** 最多三次尝试；复用成功只读结果，总决策额度不重置，修改过的申请必须新建任务。 */
    public RunView retry(Actor actor, String id) {
        TripService.role(actor, Role.EMPLOYEE);
        require("DEMO".equals(aiMode), 503, "TASK_DEMO_ONLY", "当前工具任务仅开放演示模式");
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "PLANNING");
                    Checkpoint run = repository.get(actor, id, true);
                    require(
                            run.status == RunStatus.FAILED || run.status == RunStatus.CANCELLED,
                            409,
                            "TASK_STATE",
                            "只有失败或取消的任务可以恢复");
                    require(run.attempt < MAX_ATTEMPTS, 409, "TASK_RETRY_LIMIT", "任务已达到三次尝试上限");
                    checkTrip(actor, run);
                    governance.admit(actor, "PLANNING", id, run.tripId, id);
                    run.attempt++;
                    run.status = RunStatus.QUEUED;
                    run.deadlineAt = null;
                    run.errorCode = null;
                    run.errorMessage = null;
                    repository.event(run, "RETRY", "已从检查点重新排队，成功查询不会重复执行");
                    repository.save(run, null, 0);
                    return run.view();
                });
    }

    /** 人工确认后保存候选；先查副作用回执，申请、回执和成功事件在同一数据库事务提交。 */
    public RunView confirm(Actor actor, String id) {
        return confirmSubset(actor, id, null);
    }

    /** 协作入口只允许从真实查询结果选择子集；空集合和伪造候选拒绝，沿用原子写回执。 */
    RunView confirmSubset(Actor actor, String id, List<String> planIds) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Checkpoint run = repository.get(actor, id, true);
                    if (repository.effectVersion(run) != null) {
                        require(
                                planIds == null
                                        || run.plans.stream()
                                                .map(Plan::id)
                                                .toList()
                                                .equals(planIds),
                                409,
                                "CONFIRMED_PLANS_CHANGED",
                                "其他入口已保存不同候选，请刷新申请");
                        return run.view();
                    }
                    require(
                            run.status == RunStatus.WAITING_USER,
                            409,
                            "TASK_STATE",
                            "请等待候选方案生成后再确认");
                    capabilities.authorize(
                            actor, capabilities.planningIds(run.transportSkill, run.request));
                    run.plans = selectedPlans(run, planIds);
                    Trip saved =
                            trips.saveAgentPlans(actor, run.tripId, run.tripVersion, run.plans);
                    repository.recordEffect(run, saved.version);
                    long savedAt = System.nanoTime();
                    String hookId = hooks.begin(actor, id, "TASK_SAVE", null);
                    hooks.finish(
                            hookId,
                            true,
                            savedAt,
                            new cn.travelcopilot.ConversationModels.Usage(0L, 0L));
                    run.status = RunStatus.SUCCEEDED;
                    repository.event(run, "SUCCEEDED", "候选方案已保存到申请，请选择方案并提交审批");
                    repository.save(run, null, 0);
                    return run.view();
                });
    }

    /** 每次调度最多处理一个工具；包内入口便于测试用明确检查点控制并发，不依赖随机等待。 */
    void tick() {
        for (String id : repository.due(System.currentTimeMillis())) {
            Lease observed = repository.readInternal(id);
            if (observed == null) continue;
            Map<String, JsonNode> results;
            try {
                // 外部对象读取不占用数据库锁；身份重新解析，缓存/对象引用不授予任务执行权。
                auth.taskActor(observed.checkpoint().organizationId, observed.checkpoint().ownerId);
                results = resultStore.resolve(observed.checkpoint());
            } catch (BusinessException failure) {
                failObserved(observed, failure);
                continue;
            }
            ClaimedStep claimed = transaction.execute(tx -> claim(id, observed, results));
            if (claimed != null) {
                execute(claimed);
                return;
            }
        }
    }

    private void failObserved(Lease observed, BusinessException failure) {
        transaction.executeWithoutResult(
                tx -> {
                    Lease current = repository.lockInternal(observed.checkpoint().id);
                    if (sameObservation(current, observed))
                        fail(current.checkpoint(), failure.code, failure.getMessage());
                });
    }

    private boolean sameObservation(Lease current, Lease observed) {
        return current != null
                && current.untilMillis() <= System.currentTimeMillis()
                && (current.checkpoint().status == RunStatus.QUEUED
                        || current.checkpoint().status == RunStatus.RUNNING)
                && current.checkpoint().lastEventSequence == observed.checkpoint().lastEventSequence
                && Objects.equals(current.token(), observed.token());
    }

    private ClaimedStep claim(String id, Lease observed, Map<String, JsonNode> resolvedResults) {
        Lease lease = repository.lockInternal(id);
        if (!sameObservation(lease, observed)) return null;
        Checkpoint run = lease.checkpoint();
        if (run.status != RunStatus.QUEUED && run.status != RunStatus.RUNNING) return null;
        try {
            require("DEMO".equals(aiMode), 503, "TASK_DEMO_ONLY", "工具任务已暂停：当前未使用演示模式");
            Actor actor = auth.taskActor(run.organizationId, run.ownerId);
            checkTrip(actor, run);
            if (run.deadlineAt == null)
                run.deadlineAt = Instant.now().plusMillis(attemptTimeoutMillis);
            require(
                    Instant.now().isBefore(run.deadlineAt),
                    504,
                    "TASK_TIMEOUT",
                    "本次任务执行时间已用尽，请恢复任务");
            if (lease.token() != null) {
                finishRunningStep(run, "执行租约过期，本次查询将重新执行");
                repository.event(run, "RECOVERED", "已发现中断任务，按已持久化检查点恢复");
            }
            require(
                    run.decisionCount < run.maxDecisions,
                    422,
                    "TASK_DECISION_LIMIT",
                    "任务已达到决策次数上限");
            run.decisionCount++;
            var capabilitySettings =
                    capabilities.authorize(
                            actor, capabilities.planningIds(run.transportSkill, run.request));
            ToolCall call = tools.nextCall(run.request, resolvedResults, run.transportSkill);
            if (call == null) {
                run.plans = tools.plans(resolvedResults);
                require(!run.plans.isEmpty(), 422, "NO_PLANS", "没有可用候选方案");
                run.status = RunStatus.WAITING_USER;
                repository.event(run, "WAITING_USER", "候选方案已生成，等待本人确认保存");
                repository.save(run, null, 0);
                return null;
            }
            if (run.skills.isEmpty())
                run.skills = capabilities.loadPlanning(actor, run.transportSkill, run.request);
            require(
                    run.skills.stream()
                            .flatMap(skill -> skill.manifest().tools().stream())
                            .anyMatch(call.name()::equals),
                    422,
                    "TOOL_NOT_ALLOWED",
                    "工具未在当前按需加载的Skill中声明");
            require(run.results.size() < run.maxSteps, 422, "TASK_STEP_LIMIT", "任务已达到工具步骤上限");
            run.status = RunStatus.RUNNING;
            RunStep step =
                    new RunStep(
                            run.steps.size() + 1,
                            call.name(),
                            "RUNNING",
                            "正在执行受控查询",
                            Instant.now(),
                            null);
            run.steps.add(step);
            repository.insertStep(run, step, call.arguments());
            repository.event(run, "TOOL_STARTED", "开始执行工具：" + call.name());
            String token = UUID.randomUUID().toString();
            repository.save(run, token, System.currentTimeMillis() + LEASE_MILLIS);
            return new ClaimedStep(run, token, actor, call, resolvedResults, capabilitySettings);
        } catch (BusinessException ex) {
            fail(run, ex.code, ex.getMessage());
            return null;
        }
    }

    private void execute(ClaimedStep claimed) {
        Future<ToolResult> future = null;
        long startedNanos = System.nanoTime();
        String hookId = hooks.begin(claimed.actor(), claimed.run().id, "TOOL_EXECUTE", null);
        boolean succeeded = false;
        try {
            future =
                    executor.submit(
                            () -> {
                                ToolResult result =
                                        tools.execute(
                                                claimed.actor(),
                                                claimed.run().tripId,
                                                claimed.run().request,
                                                claimed.call(),
                                                claimed.resolvedResults(),
                                                claimed.run().transportSkill);
                                return new ToolResult(
                                        resultStore.persist(
                                                claimed.run(),
                                                claimed.call().name(),
                                                result.data()),
                                        result.summary());
                            });
            long remainingMillis =
                    Math.max(
                            1,
                            claimed.run().deadlineAt.toEpochMilli() - System.currentTimeMillis());
            ToolResult result =
                    future.get(Math.min(stepTimeoutMillis, remainingMillis), TimeUnit.MILLISECONDS);
            complete(claimed, result);
            succeeded = true;
        } catch (TimeoutException ex) {
            failClaim(claimed, "TOOL_TIMEOUT", "工具调用超时，可从检查点恢复");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            // 进程关闭不写成业务失败；租约过期后由新的工作线程恢复。
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof BusinessException business) {
                failClaim(claimed, business.code, business.getMessage());
            } else {
                LOG.error("Agent tool failed runId={}", claimed.run().id, ex.getCause());
                failClaim(claimed, "TOOL_FAILED", "工具执行异常，请重试或联系维护者");
            }
        } catch (RejectedExecutionException ex) {
            failClaim(claimed, "TOOL_BUSY", "工具执行容量已满，请稍后恢复");
        } finally {
            if (future != null && !future.isDone()) future.cancel(true);
            hooks.finish(
                    hookId,
                    succeeded,
                    startedNanos,
                    new cn.travelcopilot.ConversationModels.Usage(0L, 0L));
        }
    }

    private void complete(ClaimedStep claimed, ToolResult result) {
        transaction.executeWithoutResult(
                tx -> {
                    Lease lease = repository.lockInternal(claimed.run().id);
                    if (!ownsLease(lease, claimed.token())) return;
                    Checkpoint run = lease.checkpoint();
                    try {
                        capabilities.recheck(claimed.actor(), claimed.capabilitySettings());
                    } catch (BusinessException disabled) {
                        fail(run, disabled.code, disabled.getMessage());
                        return;
                    }
                    if (!Instant.now().isBefore(run.deadlineAt)) {
                        fail(run, "TASK_TIMEOUT", "本次任务执行时间已用尽，请恢复任务");
                        return;
                    }
                    RunStep previous = run.steps.getLast();
                    RunStep finished =
                            new RunStep(
                                    previous.sequence(),
                                    previous.toolName(),
                                    "SUCCEEDED",
                                    result.summary(),
                                    previous.startedAt(),
                                    Instant.now());
                    run.steps.set(run.steps.size() - 1, finished);
                    run.results.put(claimed.call().name(), result.data());
                    repository.finishStep(run, finished, result.data());
                    repository.event(run, "TOOL_SUCCEEDED", result.summary());
                    repository.save(run, null, 0);
                });
    }

    private void failClaim(ClaimedStep claimed, String code, String message) {
        transaction.executeWithoutResult(
                tx -> {
                    Lease lease = repository.lockInternal(claimed.run().id);
                    if (ownsLease(lease, claimed.token())) fail(lease.checkpoint(), code, message);
                });
    }

    private boolean ownsLease(Lease lease, String token) {
        return lease != null
                && lease.checkpoint().status == RunStatus.RUNNING
                && Objects.equals(lease.token(), token)
                && lease.untilMillis() > System.currentTimeMillis();
    }

    private void fail(Checkpoint run, String code, String message) {
        finishRunningStep(run, message);
        run.status = RunStatus.FAILED;
        run.errorCode = code;
        run.errorMessage = message;
        repository.event(run, "FAILED", message);
        repository.save(run, null, 0);
    }

    private void finishRunningStep(Checkpoint run, String summary) {
        if (run.steps.isEmpty() || !"RUNNING".equals(run.steps.getLast().status())) return;
        RunStep previous = run.steps.getLast();
        RunStep failed =
                new RunStep(
                        previous.sequence(),
                        previous.toolName(),
                        "FAILED",
                        summary,
                        previous.startedAt(),
                        Instant.now());
        run.steps.set(run.steps.size() - 1, failed);
        repository.finishStep(run, failed, null);
    }

    private void checkTrip(Actor actor, Checkpoint run) {
        Trip trip = trips.get(actor, run.tripId);
        TripService.checkVersion(trip, run.tripVersion);
        TripService.state(trip, Status.DRAFT, Status.REJECTED);
    }

    private void checkRequest(Checkpoint run, String tripId, int version) {
        require(
                run.tripId.equals(tripId) && run.tripVersion == version,
                409,
                "IDEMPOTENCY_CONFLICT",
                "同一请求标识不能用于不同申请或版本");
    }

    private List<Plan> selectedPlans(Checkpoint run, List<String> planIds) {
        if (planIds == null) return run.plans;
        require(
                !planIds.isEmpty()
                        && planIds.size() <= run.plans.size()
                        && planIds.stream().distinct().count() == planIds.size()
                        && planIds.stream()
                                .allMatch(
                                        id ->
                                                run.plans.stream()
                                                        .anyMatch(plan -> plan.id().equals(id))),
                422,
                "INVALID_PLANS",
                "只能确认任务生成的非空候选子集");
        return run.plans.stream().filter(plan -> planIds.contains(plan.id())).toList();
    }

    @PreDestroy
    void close() {
        executor.shutdownNow();
    }

    private record ClaimedStep(
            Checkpoint run,
            String token,
            Actor actor,
            ToolCall call,
            Map<String, JsonNode> resolvedResults,
            List<CapabilityGovernance.Setting> capabilitySettings) {}
}

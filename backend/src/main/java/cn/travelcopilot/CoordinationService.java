package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.CoordinationModels.*;
import cn.travelcopilot.Models.*;

import jakarta.validation.Validator;

import org.springframework.beans.factory.annotation.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.*;

/** 主助手协调生命周期。只读节点有界执行，写入仅在确认入口，所有身份均重新鉴权。 */
@Service
public class CoordinationService {
    private final CoordinationRepository repository;
    private final CoordinationRouter router;
    private final TripService trips;
    private final TripRepository tripRepository;
    private final AgentRunService planner;
    private final CoordinationAdvisors advisors;
    private final RemoteExpenseService remoteExpense;
    private final AuthService auth;
    private final TransactionTemplate transaction;
    private final RuntimeGovernance governance;
    private final Validator validator;
    private final Clock clock;
    private final String mode;

    public CoordinationService(
            CoordinationRepository repository,
            CoordinationRouter router,
            TripService trips,
            TripRepository tripRepository,
            AgentRunService planner,
            CoordinationAdvisors advisors,
            RemoteExpenseService remoteExpense,
            AuthService auth,
            TransactionTemplate transaction,
            RuntimeGovernance governance,
            Validator validator,
            @Qualifier("coordinationClock") Clock clock,
            @Value("${travel.ai.mode:DEMO}") String mode) {
        this.repository = repository;
        this.router = router;
        this.trips = trips;
        this.tripRepository = tripRepository;
        this.planner = planner;
        this.advisors = advisors;
        this.remoteExpense = remoteExpense;
        this.auth = auth;
        this.transaction = RuntimeGovernance.readCommitted(transaction);
        this.governance = governance;
        this.validator = validator;
        this.clock = clock;
        this.mode = mode;
    }

    /** 创建本人协作记录；同幂等键同请求重放，异请求冲突。模型服务未配置时仅支持 DEMO。 */
    public View start(Actor actor, String tripId, StartInput input) {
        require("DEMO".equals(mode), 503, "COORDINATION_DEMO_ONLY", "协作任务当前仅支持 DEMO 模式");
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "协作请求格式不正确");
        try {
            return transaction.execute(tx -> create(actor, tripId, input));
        } catch (DuplicateKeyException ex) {
            return transaction.execute(tx -> create(actor, tripId, input));
        }
    }

    private View create(Actor actor, String tripId, StartInput input) {
        governance.lock(actor, "COORDINATION");
        Run replay = repository.findRequest(actor, input.requestId());
        if (replay != null) {
            authorize(actor, replay);
            require(
                    replay.sourceTripId.equals(tripId) && replay.input.equals(input),
                    409,
                    "IDEMPOTENCY_CONFLICT",
                    "请求标识已用于其他内容");
            return replay.view();
        }
        Trip trip = tripRepository.get(tripId, actor, false);
        TripService.checkVersion(trip, input.version());
        Route route = router.classify(input);
        checkRole(actor, route.intent());
        Run run = new Run();
        run.id = UUID.randomUUID().toString();
        run.organizationId = actor.organizationId();
        run.ownerId = actor.id();
        run.ownerRole = actor.role();
        run.sourceTripId = tripId;
        run.workTripId = tripId;
        run.workTripVersion = trip.version;
        run.input = input;
        run.parentRunId = input.parentRunId();
        run.route = route;
        if (run.parentRunId != null) {
            Run parent = repository.get(actor, run.parentRunId, false);
            authorize(actor, parent);
            require(
                    parent.sourceTripId.equals(tripId) || parent.workTripId.equals(tripId),
                    409,
                    "PARENT_TRIP",
                    "上级任务属于其他申请");
            require(route.intent() == Intent.REPLAN, 400, "PARENT_INTENT", "仅重规划可以关联上级任务");
            run.generation = parent.generation + 1;
            require(run.generation <= 3, 422, "REPLAN_LIMIT", "同一任务链最多重规划三次，请检查业务条件");
        }
        run.createdAtMs = run.updatedAtMs = clock.millis();
        run.context =
                new ContextSummary(
                        trip.id,
                        trip.version,
                        trip.status,
                        trip.request.origin() + " → " + trip.request.destination(),
                        trip.request.startDate() + " 至 " + trip.request.endDate(),
                        trip.request.budgetCents());
        run.nodes = CoordinationPlan.create(route.intent());
        run.status = State.QUEUED;
        run.message = route.reason();
        if (route.intent() == Intent.STATUS || route.intent() == Intent.CLARIFY) {
            run.status = State.SUCCEEDED;
            run.message =
                    route.intent() == Intent.STATUS
                            ? "已读取申请当前状态和预算，详见任务上下文；本次未调用规划助手"
                            : route.reason();
            CoordinationPlan.finish(
                    run.nodes.getFirst(), CoordinationPlan.summary(run.message), clock.millis());
        } else if (route.intent() == Intent.REPLAN) prepareChanges(run, trip, input);
        else if (route.intent() == Intent.PLAN)
            TripService.state(trip, Status.DRAFT, Status.REJECTED);
        if (run.status != State.SUCCEEDED)
            governance.admit(actor, "COORDINATION", run.id, tripId, null);
        repository.insert(run);
        return run.view();
    }

    private void prepareChanges(Run run, Trip trip, StartInput input) {
        run.proposedRequest = router.propose(trip.request, input);
        run.excludedOfferIds =
                input.excludedOfferIds() == null
                        ? List.of()
                        : input.excludedOfferIds().stream().distinct().toList();
        Set<String> available = new HashSet<>();
        for (Plan plan : trip.plans) for (Offer offer : plan.offers()) available.add(offer.id());
        require(available.containsAll(run.excludedOfferIds), 422, "UNKNOWN_OFFER", "只能排除当前申请已有的报价");
        if (!Objects.equals(trip.request.departurePeriod(), run.proposedRequest.departurePeriod()))
            run.changes.add(
                    "出发时段："
                            + Objects.toString(trip.request.departurePeriod(), "ANY")
                            + " → "
                            + run.proposedRequest.departurePeriod());
        if (!Objects.equals(trip.request.pricePreference(), run.proposedRequest.pricePreference()))
            run.changes.add(
                    "价格偏好："
                            + Objects.toString(trip.request.pricePreference(), "BALANCED")
                            + " → "
                            + run.proposedRequest.pricePreference());
        if (!run.excludedOfferIds.isEmpty())
            run.changes.add("排除不可用报价：" + String.join("、", run.excludedOfferIds));
        if (run.changes.isEmpty()) run.changes.add("保持出行信息，重新查询与组合候选");
        run.changes.add("创建关联的新草稿，原审批和订单保留；新方案必须重新选择并提交审批");
        run.status = State.WAITING_CONFIRMATION;
        run.message = "请核对变更。确认前不创建申请、不执行预订；原订单不会自动取消。";
    }

    /** 读取本人任务，重新校验原申请权限与当前角色；不可见资源不返回快照。 */
    public View get(Actor actor, String id) {
        Run run = repository.get(actor, id, false);
        authorize(actor, run);
        return run.view();
    }

    /** 返回授权申请关联的本人最近二十条协作记录，包含新草稿关联的规划任务。 */
    public List<View> list(Actor actor, String tripId) {
        tripRepository.get(tripId, actor, false);
        return repository.list(actor, tripId);
    }

    /** 库存不足的演示反馈只替换未保存候选，保留成功查询及旧核对节点，最多三轮局部重规划。 */
    public View reviseCandidates(Actor actor, String id, ReplanInput input) {
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "请提供版本、排除报价和原因");
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Run run = repository.get(actor, id, true);
                    authorize(actor, run);
                    require(run.revision == input.revision(), 409, "STALE_VERSION", "协作任务已变化，请刷新");
                    require(
                            run.status == State.WAITING_USER,
                            409,
                            "COORDINATION_STATE",
                            "仅未保存候选可以局部重规划");
                    require(run.planChanges.size() < 3, 422, "REPLAN_LIMIT", "局部重规划最多三次");
                    Trip trip = tripRepository.get(run.workTripId, actor, false);
                    TripService.checkVersion(trip, run.workTripVersion);
                    Set<String> known = new HashSet<>();
                    for (Plan plan : run.plans)
                        for (Offer offer : plan.offers()) known.add(offer.id());
                    require(
                            known.containsAll(input.excludedOfferIds()),
                            422,
                            "UNKNOWN_OFFER",
                            "排除报价须来自当前候选");
                    Set<String> excluded = new LinkedHashSet<>(run.excludedOfferIds);
                    excluded.addAll(input.excludedOfferIds());
                    require(excluded.size() <= 3, 422, "EXCLUSION_LIMIT", "最多排除三个报价");
                    List<Plan> remaining =
                            run.plans.stream()
                                    .filter(
                                            plan ->
                                                    plan.offers().stream()
                                                            .noneMatch(
                                                                    offer ->
                                                                            excluded.contains(
                                                                                    offer.id())))
                                    .toList();
                    require(!remaining.isEmpty(), 422, "NO_ALTERNATIVES", "没有剩余候选，请调整出行约束后创建新规划");
                    Node planning =
                            run.nodes.stream()
                                    .filter(node -> node.agent == AgentKind.PLANNER)
                                    .findFirst()
                                    .orElseThrow();
                    require(
                            planner.get(actor, planning.plannerRunId).status()
                                    == AgentRunModels.RunStatus.WAITING_USER,
                            409,
                            "CHILD_ALREADY_SAVED",
                            "规划候选已从其他入口保存");
                    run.plans = remaining;
                    run.excludedOfferIds = List.copyOf(excluded);
                    run.planChanges.add(
                            new PlanChange(
                                    run.planChanges.size() + 2,
                                    input.reason(),
                                    run.excludedOfferIds,
                                    planning.plannerRunId,
                                    clock.millis()));
                    Node approval = new Node();
                    approval.agent = AgentKind.APPROVAL_ASSISTANT;
                    approval.parentId = run.nodes.getFirst().id;
                    approval.title = "审批助手 · 重规划后再次核对";
                    approval.dependsOn = List.of(planning.id);
                    approval.tools = List.of("read_application", "evaluate_policy");
                    approval.maxToolSteps = 2;
                    run.nodes.add(approval);
                    Node root = run.nodes.getFirst();
                    root.status = State.RUNNING;
                    root.startedAtMs = clock.millis();
                    root.finishedAtMs = null;
                    root.maxAttempts = 4;
                    root.attempts++;
                    root.output = null;
                    run.status = State.RUNNING;
                    run.message = "已替换未保存候选，复用已完成查询，重新核对制度后仍需本人确认";
                    repository.save(run, clock.millis());
                    return run.view();
                });
    }

    /** 确认变更时原子创建新草稿；确认候选时复用原任务回执，不自动选单、审批或预订。 */
    public View confirm(Actor actor, String id, int revision) {
        return transaction.execute(
                tx -> {
                    Run run = repository.get(actor, id, true);
                    authorize(actor, run);
                    TripService.role(actor, Role.EMPLOYEE);
                    require(
                            run.route.intent() == Intent.PLAN
                                    || run.route.intent() == Intent.REPLAN,
                            409,
                            "COORDINATION_STATE",
                            "辅助建议不具有业务确认动作");
                    if (run.status == State.SUCCEEDED) return run.view();
                    require(run.revision == revision, 409, "STALE_VERSION", "任务已变化，请刷新后确认");
                    if (run.status == State.WAITING_CONFIRMATION) {
                        Trip source = tripRepository.get(run.sourceTripId, actor, false);
                        TripService.checkVersion(source, run.input.version());
                        Trip draft =
                                trips.createReplacement(
                                        actor,
                                        run.sourceTripId,
                                        run.input.version(),
                                        run.proposedRequest);
                        run.workTripId = draft.id;
                        run.workTripVersion = draft.version;
                        run.status = State.QUEUED;
                        run.message = "新草稿已创建，开始规划；原申请未修改";
                    } else {
                        require(
                                run.status == State.WAITING_USER,
                                409,
                                "COORDINATION_STATE",
                                "当前没有待确认的候选");
                        Node planning =
                                run.nodes.stream()
                                        .filter(node -> node.agent == AgentKind.PLANNER)
                                        .findFirst()
                                        .orElseThrow();
                        planner.confirmSubset(
                                actor,
                                planning.plannerRunId,
                                run.plans.stream().map(Plan::id).toList());
                        run.status = State.SUCCEEDED;
                        run.message = "候选已保存，请进入申请选择合规方案并提交经理审批";
                        CoordinationPlan.finish(
                                run.nodes.getFirst(),
                                CoordinationPlan.summary(run.message),
                                clock.millis());
                    }
                    repository.save(run, clock.millis());
                    return run.view();
                });
    }

    /** 取消协作并取消仍未保存的规划子任务；已经创建的草稿和历史业务事实保留。 */
    public View cancel(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    Run run = repository.get(actor, id, true);
                    authorize(actor, run);
                    if (run.status == State.CANCELLED) return run.view();
                    require(run.status != State.SUCCEEDED, 409, "COORDINATION_STATE", "已完成任务不能取消");
                    cancelPlanner(actor, run);
                    for (Node node : run.nodes) {
                        if (node.remoteRunId != null) remoteExpense.cancel(actor, node.remoteRunId);
                    }
                    terminate(run, State.CANCELLED, "CANCELLED", "协作已取消；已创建草稿和查询记录保留");
                    repository.save(run, clock.millis());
                    return run.view();
                });
    }

    /** 调度每轮推进一个依赖节点。跨进程工具由既有规划工作器在事务外执行。 */
    void tick() {
        for (String id : repository.due()) {
            try {
                transaction.executeWithoutResult(tx -> advance(id));
            } catch (BusinessException ex) {
                fail(id, ex.code, ex.getMessage());
            }
        }
    }

    private void advance(String id) {
        Run run = repository.lockInternal(id);
        if (run == null || (run.status != State.QUEUED && run.status != State.RUNNING)) return;
        Actor actor = auth.coordinationActor(run.organizationId, run.ownerId);
        authorize(actor, run);
        require("DEMO".equals(mode), 503, "COORDINATION_DEMO_ONLY", "协作任务仅支持演示模式");
        Trip trip = tripRepository.get(run.workTripId, actor, false);
        TripService.checkVersion(trip, run.workTripVersion);
        long now = clock.millis();
        Node root = run.nodes.getFirst();
        if (root.startedAtMs == null) {
            root.startedAtMs = now;
            root.status = State.RUNNING;
            root.attempts = 1;
        }
        require(
                now - root.startedAtMs < root.timeoutMillis,
                504,
                "COORDINATION_TIMEOUT",
                "协作执行时间已用尽，请检查条件后创建关联重规划");
        run.status = State.RUNNING;
        Node next =
                run.nodes.stream()
                        .skip(1)
                        .filter(node -> node.status != State.SUCCEEDED)
                        .findFirst()
                        .orElse(null);
        if (next == null) {
            run.status =
                    (run.route.intent() == Intent.PLAN || run.route.intent() == Intent.REPLAN)
                            ? State.WAITING_USER
                            : State.SUCCEEDED;
            run.message =
                    run.status == State.WAITING_USER
                            ? "规划与制度核对已完成，等待本人确认保存候选"
                            : "辅助核对已完成，正式审批和报销仍由授权人员操作";
            root.status = run.status;
            root.output = CoordinationPlan.summary(run.message);
            root.finishedAtMs = now;
        } else executeNode(actor, run, trip, next, now);
        repository.save(run, now);
    }

    private void executeNode(Actor actor, Run run, Trip trip, Node node, long now) {
        require(
                node.dependsOn.stream()
                        .allMatch(
                                dependency ->
                                        run.nodes.stream()
                                                .anyMatch(
                                                        other ->
                                                                other.id.equals(dependency)
                                                                        && other.status
                                                                                == State
                                                                                        .SUCCEEDED)),
                409,
                "DEPENDENCY_FAILED",
                "前置任务尚未成功");
        if (node.startedAtMs == null) {
            node.startedAtMs = now;
            node.attempts++;
            node.status = State.RUNNING;
        }
        require(
                node.attempts <= node.maxAttempts && now - node.startedAtMs < node.timeoutMillis,
                504,
                "CHILD_LIMIT",
                "子任务超出执行限额");
        if (node.agent == AgentKind.PLANNER) {
            if (node.plannerRunId == null) {
                node.plannerRunId =
                        planner.start(
                                        actor,
                                        trip.id,
                                        new AgentRunModels.StartInput(trip.version, node.id))
                                .id();
                return;
            }
            var child = planner.get(actor, node.plannerRunId);
            require(
                    child.status() != AgentRunModels.RunStatus.FAILED
                            && child.status() != AgentRunModels.RunStatus.CANCELLED,
                    422,
                    "CHILD_FAILED",
                    "规划子任务失败或已取消：" + Objects.toString(child.errorMessage(), "请查看子任务记录"));
            require(
                    child.status() != AgentRunModels.RunStatus.SUCCEEDED,
                    409,
                    "CHILD_ALREADY_SAVED",
                    "候选已从其他入口保存，请刷新申请");
            if (child.status() == AgentRunModels.RunStatus.WAITING_USER) {
                run.plans =
                        child.plans().stream()
                                .filter(
                                        plan ->
                                                plan.offers().stream()
                                                        .noneMatch(
                                                                offer ->
                                                                        run.excludedOfferIds
                                                                                .contains(
                                                                                        offer
                                                                                                .id())))
                                .toList();
                require(!run.plans.isEmpty(), 422, "NO_ALTERNATIVES", "排除不可用报价后没有候选，请调整约束");
                CoordinationPlan.finish(
                        node,
                        CoordinationPlan.summary(
                                "已完成 "
                                        + child.completedSteps()
                                        + " 个工具步骤，保留 "
                                        + run.plans.size()
                                        + " 个候选"),
                        now);
            }
        } else if (node.agent == AgentKind.EXPENSE_ASSISTANT
                && (remoteExpense.configured() || node.remoteRunId != null)) {
            advanceRemoteExpense(actor, trip, node, now);
        } else {
            if (node.agent == AgentKind.APPROVAL_ASSISTANT && !run.plans.isEmpty())
                run.plans = advisors.checkCandidates(actor, trip, run.plans);
            Advice advice =
                    node.agent == AgentKind.APPROVAL_ASSISTANT
                            ? advisors.approval(
                                    actor,
                                    trip,
                                    trip.approvedPlan != null
                                            ? List.of(trip.approvedPlan)
                                            : run.plans.isEmpty() ? trip.plans : run.plans)
                            : advisors.expense(actor, trip);
            long completedAt = clock.millis();
            require(
                    completedAt - node.startedAtMs < node.timeoutMillis,
                    504,
                    "CHILD_LIMIT",
                    "子任务超出耗时上限");
            CoordinationPlan.finish(node, advice, completedAt);
        }
    }

    /** 此处只读写本地回执，网络由独立工作器执行，避免将远程等待放进协作事务。 */
    private void advanceRemoteExpense(Actor actor, Trip trip, Node node, long now) {
        if (node.remoteRunId == null) {
            node.remoteRunId =
                    remoteExpense
                            .start(
                                    actor,
                                    trip.id,
                                    new RemoteExpenseModels.StartInput(node.id, trip.version))
                            .id();
            node.title = "报销助手 · 独立服务核对";
            node.tools = List.of("a2a_expense_review");
            return;
        }
        var child = remoteExpense.get(actor, node.remoteRunId);
        require(
                child.status() != RemoteExpenseModels.State.WAITING_RETRY,
                503,
                "REMOTE_EXPENSE_INTERRUPTED",
                "远程核对通信中断；请在报销页恢复原任务，协作记录保留本次中断状态");
        require(
                child.status() != RemoteExpenseModels.State.FAILED
                        && child.status() != RemoteExpenseModels.State.CANCELLED,
                422,
                "REMOTE_EXPENSE_FAILED",
                "远程核对失败或已取消，请查看报销页任务记录");
        if (child.status() != RemoteExpenseModels.State.SUCCEEDED) return;
        var result = child.result();
        List<Finding> findings =
                result.findings().stream()
                        .map(
                                finding ->
                                        new Finding(
                                                finding.code(),
                                                RemoteExpenseAdvice.describe(finding)))
                        .toList();
        CoordinationPlan.finish(
                node,
                new Advice(
                        "独立报销Agent已完成费用与凭证关联核对；不代替财务审批",
                        findings,
                        List.of(),
                        List.of(),
                        result.totalCents()),
                now);
    }

    private void fail(String id, String code, String message) {
        transaction.executeWithoutResult(
                tx -> {
                    Run run = repository.lockInternal(id);
                    if (run == null || (run.status != State.RUNNING && run.status != State.QUEUED))
                        return;
                    terminate(run, State.FAILED, code, message);
                    repository.save(run, clock.millis());
                });
    }

    private void terminate(Run run, State state, String code, String message) {
        run.status = state;
        run.errorCode = code;
        run.message = message;
        for (Node node : run.nodes)
            if (node.status != State.SUCCEEDED) {
                node.status = state;
                node.errorCode = code;
                node.finishedAtMs = clock.millis();
                node.output = CoordinationPlan.summary(message);
            }
    }

    private void cancelPlanner(Actor actor, Run run) {
        if (actor.role() != Role.EMPLOYEE) return;
        for (Node node : run.nodes)
            if (node.plannerRunId != null) {
                var child = planner.get(actor, node.plannerRunId);
                if (child.status() != AgentRunModels.RunStatus.SUCCEEDED)
                    planner.cancel(actor, child.id());
            }
    }

    private void authorize(Actor actor, Run run) {
        require(actor.role() == run.ownerRole, 403, "TASK_ROLE_CHANGED", "任务所属角色已变化，请重新创建任务");
        tripRepository.get(run.sourceTripId, actor, false);
        checkRole(actor, run.route.intent());
    }

    private void checkRole(Actor actor, Intent intent) {
        if (intent == Intent.PLAN || intent == Intent.REPLAN)
            TripService.role(actor, Role.EMPLOYEE);
        else if (intent == Intent.APPROVAL)
            require(
                    actor.role() == Role.EMPLOYEE || actor.role() == Role.MANAGER,
                    403,
                    "FORBIDDEN",
                    "仅员工或经理可发起审批辅助");
        else if (intent == Intent.EXPENSE)
            require(
                    actor.role() == Role.EMPLOYEE || actor.role() == Role.FINANCE,
                    403,
                    "FORBIDDEN",
                    "仅员工或财务可发起报销辅助");
    }
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/** 申请与审批状态机。网络规划在事务外执行，结果通过版本校验写回，避免长事务与覆盖旧审批。 */
@Service
public class TripService {
    private final TripRepository repository;
    private final TransactionTemplate transaction;
    private final ModelBudget modelBudget;
    private final ItineraryPlanner planner;
    private final PolicyRules policies;

    public TripService(
            TripRepository repository,
            TransactionTemplate transaction,
            ModelBudget modelBudget,
            ItineraryPlanner planner,
            PolicyRules policies) {
        this.repository = repository;
        this.transaction = transaction;
        this.modelBudget = modelBudget;
        this.planner = planner;
        this.policies = policies;
    }

    public List<Trip> list(Actor actor, int page) {
        require(page >= 0 && page <= 1000, 400, "INVALID_PAGE", "页码范围为 0–1000");
        return repository.list(actor, page);
    }

    /** 草稿展示当前制度校验，已提交方案展示冻结结果；此读取不改写历史报价。 */
    public Trip get(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    Trip trip = repository.get(id, actor, false);
                    if (trip.status == Status.DRAFT || trip.status == Status.REJECTED)
                        trip.plans =
                                trip.plans.stream()
                                        .map(plan -> policies.apply(actor, trip, plan))
                                        .toList();
                    else if (trip.approvedPlan != null) {
                        var saved = policies.saved(trip);
                        if (saved != null) {
                            Plan approved = trip.approvedPlan;
                            trip.approvedPlan =
                                    new Plan(
                                            approved.id(),
                                            approved.title(),
                                            approved.reason(),
                                            approved.offers(),
                                            approved.totalCents(),
                                            saved.compliant(),
                                            saved.violations());
                            trip.plans =
                                    trip.plans.stream()
                                            .map(
                                                    plan ->
                                                            plan.id().equals(approved.id())
                                                                    ? trip.approvedPlan
                                                                    : plan)
                                            .toList();
                        }
                    }
                    return trip;
                });
    }

    /** 创建员工本人申请，返回持久化后的草稿；预算单位为分。 */
    public Trip create(Actor actor, TripInput input) {
        role(actor, Role.EMPLOYEE);
        validate(input);
        return transaction.execute(
                tx -> {
                    Trip trip = new Trip();
                    trip.id = UUID.randomUUID().toString();
                    trip.ownerId = actor.id();
                    trip.ownerName = actor.name();
                    trip.organizationId = actor.organizationId();
                    trip.departmentId = actor.departmentId();
                    trip.request = input;
                    trip.createdAt =
                            Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
                    trip.updatedAt = trip.createdAt;
                    event(trip, actor, "创建申请", "已保存出行目的与预算");
                    repository.insert(trip);
                    return trip;
                });
    }

    /** 协作变更确认：锁定原申请并复核版本后创建新草稿，原审批和订单不改写。 */
    Trip createReplacement(Actor actor, String sourceId, int sourceVersion, TripInput input) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip source = repository.get(sourceId, actor, true);
                    checkVersion(source, sourceVersion);
                    return create(actor, input);
                });
    }

    /** 已审批但未预订的申请允许修改；任何修改都会清除方案及审批快照，必须重新规划审批。 */
    public Trip edit(Actor actor, String id, int version, TripInput input) {
        role(actor, Role.EMPLOYEE);
        validate(input);
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, version);
                    require(trip.booking == null, 409, "STATE_CONFLICT", "已开始预订的申请不能修改");
                    state(trip, Status.DRAFT, Status.REJECTED, Status.APPROVED);
                    trip.request = input;
                    trip.status = Status.DRAFT;
                    trip.plans = List.of();
                    trip.planRevision = trip.version + 1;
                    trip.selectedPlanId = null;
                    trip.approvedPlan = null;
                    trip.planning = null;
                    event(trip, actor, "修改申请", "旧行程及审批已失效，请重新规划和提交");
                    repository.save(trip);
                    return trip;
                });
    }

    /** 生成可比方案；提交期间的并发修改会使本次结果被拒绝，模型失败也记录在申请中。 */
    public Trip plan(Actor actor, String id, int version) {
        role(actor, Role.EMPLOYEE);
        Trip original = get(actor, id);
        checkVersion(original, version);
        state(original, Status.DRAFT, Status.REJECTED);
        List<Plan> plans;
        try {
            plans =
                    modelBudget
                            .execute(
                                    actor,
                                    id,
                                    "ITINERARY_RANK",
                                    limit ->
                                            planner.planWithUsage(
                                                    original.request,
                                                    limit.maxOutputTokens(),
                                                    limit.assets().rankingPrompt()),
                                    ItineraryPlanner.ModelPlans::usage)
                            .plans();
        } catch (BusinessException ex) {
            transaction.executeWithoutResult(
                    tx -> {
                        Trip current = repository.get(id, actor, true);
                        if (current.version == version
                                && (current.status == Status.DRAFT
                                        || current.status == Status.REJECTED)) {
                            current.planning =
                                    new Planning(
                                            planner.mode(),
                                            "FAILED",
                                            Instant.now()
                                                    .truncatedTo(
                                                            java.time.temporal.ChronoUnit.MILLIS),
                                            ex.getMessage(),
                                            List.of("读取差旅申请", "规划失败"));
                            event(current, actor, "规划失败", ex.getMessage());
                            repository.save(current);
                        }
                    });
            throw ex;
        }
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, version);
                    state(trip, Status.DRAFT, Status.REJECTED);
                    trip.plans =
                            plans.stream().map(plan -> policies.apply(actor, trip, plan)).toList();
                    trip.planRevision = trip.version + 1;
                    trip.selectedPlanId = null;
                    trip.status = Status.DRAFT;
                    trip.planning =
                            new Planning(
                                    planner.mode(),
                                    "SUCCEEDED",
                                    Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                                    null,
                                    List.of(
                                            "读取出行需求与预算",
                                            "获取模拟交通与酒店报价",
                                            "LIVE".equals(planner.mode())
                                                    ? "模型排序并生成推荐理由"
                                                    : "演示规则生成候选方案",
                                            "服务端复核价格与差标"));
                    event(
                            trip,
                            actor,
                            "生成行程",
                            "LIVE".equals(planner.mode())
                                    ? "真实模型完成候选推荐，报价来自模拟供应商"
                                    : "演示规划完成，未调用大模型");
                    repository.save(trip);
                    return trip;
                });
    }

    /** 任务确认入口：候选来自服务端受控工具；调用方将本次写入与执行回执置于同一事务。 */
    Trip saveAgentPlans(Actor actor, String id, int version, List<Plan> plans) {
        role(actor, Role.EMPLOYEE);
        require(!plans.isEmpty() && plans.size() <= 12, 422, "INVALID_PLANS", "候选方案数量不合法");
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, version);
                    state(trip, Status.DRAFT, Status.REJECTED);
                    trip.plans =
                            plans.stream().map(plan -> policies.apply(actor, trip, plan)).toList();
                    trip.planRevision = trip.version + 1;
                    trip.selectedPlanId = null;
                    trip.approvedPlan = null;
                    trip.status = Status.DRAFT;
                    trip.planning =
                            new Planning(
                                    "DEMO",
                                    "SUCCEEDED",
                                    Instant.now(),
                                    null,
                                    List.of("受控工具查询模拟报价", "组合候选并计算预算", "员工确认保存候选方案"));
                    event(trip, actor, "生成行程", "可恢复任务完成，员工确认保存模拟候选方案");
                    repository.save(trip);
                    return trip;
                });
    }

    /** 仅本人草稿可选方案；超预算候选返回 422，不允许靠前端按钮状态绕过。 */
    public Trip select(Actor actor, String id, Selection selection) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, selection.version());
                    state(trip, Status.DRAFT);
                    Plan plan =
                            trip.plans.stream()
                                    .filter(p -> p.id().equals(selection.planId()))
                                    .findFirst()
                                    .orElseThrow(
                                            () ->
                                                    new BusinessException(
                                                            400, "INVALID_PLAN", "方案不存在"));
                    Plan checked = policies.apply(actor, trip, plan);
                    require(
                            checked.compliant(),
                            422,
                            "POLICY_VIOLATION",
                            String.join("；", checked.violations()));
                    trip.selectedPlanId = plan.id();
                    event(trip, actor, "选择方案", plan.title());
                    repository.save(trip);
                    return trip;
                });
    }

    /** 提交锁定当前候选快照；后续审批与预订不重新计算或信任客户端报价。 */
    public Trip submit(Actor actor, String id, int version) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, version);
                    state(trip, Status.DRAFT);
                    Plan plan =
                            trip.plans.stream()
                                    .filter(p -> p.id().equals(trip.selectedPlanId))
                                    .findFirst()
                                    .orElseThrow(
                                            () ->
                                                    new BusinessException(
                                                            422, "PLAN_REQUIRED", "请先生成并选择行程方案"));
                    plan = policies.apply(actor, trip, plan);
                    policies.freeze(actor, trip, plan);
                    trip.approvedPlan = plan;
                    trip.status = Status.SUBMITTED;
                    event(trip, actor, "提交审批", "已锁定行程与价格快照");
                    repository.save(trip);
                    return trip;
                });
    }

    /** 经理审核当前提交版本；退回时清除已提交快照，后续编辑需重新规划。 */
    public Trip approve(Actor actor, String id, Decision decision) {
        role(actor, Role.MANAGER);
        return transaction.execute(
                tx -> {
                    Trip trip = locked(actor, id, decision.version());
                    state(trip, Status.SUBMITTED);
                    require(!trip.ownerId.equals(actor.id()), 403, "SELF_APPROVAL", "不能审批自己的申请");
                    trip.status = decision.approved() ? Status.APPROVED : Status.REJECTED;
                    if (!decision.approved()) trip.approvedPlan = null;
                    event(trip, actor, decision.approved() ? "审批通过" : "审批退回", decision.note());
                    repository.recordApproval(trip, actor, decision, "TRAVEL");
                    repository.save(trip);
                    return trip;
                });
    }

    Trip locked(Actor actor, String id, int version) {
        Trip trip = repository.get(id, actor, true);
        checkVersion(trip, version);
        return trip;
    }

    static void checkVersion(Trip trip, int version) {
        require(version >= 0, 400, "INVALID_INPUT", "版本号不能为负数");
        require(trip.version == version, 409, "STALE_VERSION", "申请已更新，请刷新后重试");
    }

    static void role(Actor actor, Role role) {
        require(actor.role() == role, 403, "FORBIDDEN", "当前角色不能执行此操作");
    }

    static void state(Trip trip, Status... allowed) {
        require(
                List.of(allowed).contains(trip.status),
                409,
                "STATE_CONFLICT",
                "当前状态不支持此操作，请刷新查看最新进度");
    }

    static void event(Trip trip, Actor actor, String action, String detail) {
        require(trip.events.size() < 300, 409, "HISTORY_LIMIT", "单张申请已达到 300 条操作上限，请新建申请");
        trip.events.add(
                new Event(
                        UUID.randomUUID().toString(),
                        Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                        actor.name(),
                        action,
                        detail,
                        actor.id()));
    }

    private void validate(TripInput input) {
        require(
                ItineraryPlanner.CITIES.contains(input.origin())
                        && ItineraryPlanner.CITIES.contains(input.destination()),
                400,
                "UNSUPPORTED_CITY",
                "请选择支持的演示城市");
        require(!input.origin().equals(input.destination()), 400, "INVALID_ROUTE", "出发地和目的地不能相同");
        long days = ChronoUnit.DAYS.between(input.startDate(), input.endDate());
        require(days >= 0 && days <= 14, 400, "INVALID_DATES", "返程不得早于出发，行程跨度最多 14 天");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        require(
                !input.startDate().isBefore(today)
                        && !input.startDate().isAfter(today.plusDays(365)),
                400,
                "INVALID_DATES",
                "出发日期须在今天至未来一年内");
    }
}

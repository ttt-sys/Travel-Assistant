package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;
import static cn.travelcopilot.TripService.*;

import cn.travelcopilot.FulfillmentModels.*;
import cn.travelcopilot.Models.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/** 持久化审批等待与预订补偿状态机。网络调用在事务外；每次调用前先提交动作与租约。 */
@Service
public class FulfillmentService {
    private static final Logger LOG = LoggerFactory.getLogger(FulfillmentService.class);
    private final TripRepository trips;
    private final FulfillmentRepository tasks;
    private final TransactionTemplate transaction;
    private final AuthService auth;
    private final SupplierGateway supplier;

    public FulfillmentService(
            TripRepository trips,
            FulfillmentRepository tasks,
            TransactionTemplate transaction,
            AuthService auth,
            SupplierGateway supplier) {
        this.trips = trips;
        this.tasks = tasks;
        this.transaction = transaction;
        this.auth = auth;
        this.supplier = supplier;
    }

    /** 本人显式授权按已提交方案预订。重复请求返回原任务，不会替换故障场景或订单键。 */
    public Task start(Actor actor, String id, StartInput input) {
        role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Trip trip = trips.get(id, actor, true);
                    Task existing = tasks.find(trip, true);
                    if (existing != null) return existing;
                    checkVersion(trip, input.version());
                    state(trip, Status.SUBMITTED, Status.APPROVED);
                    require(
                            trip.approvedPlan != null && trip.booking == null,
                            409,
                            "APPROVAL_REQUIRED",
                            "需要已提交且未预订的方案");
                    Task task = new Task();
                    task.id = UUID.randomUUID().toString();
                    task.tripId = id;
                    task.organizationId = actor.organizationId();
                    task.ownerId = actor.id();
                    task.planRevision = trip.planRevision;
                    task.plan = trip.approvedPlan;
                    task.request = trip.request;
                    task.mode = input.mode();
                    record(task, "已保存预订授权，等待经理审批；审批前不会联系供应商下单");
                    tasks.insert(task);
                    event(trip, actor, "授权分项预订", "审批通过后自动核价与预订，失败时撤销已成功项");
                    trips.save(trip);
                    return task;
                });
    }

    /** 读取权限沿用差旅资源范围，经理和财务可查看；无任务返回 null。 */
    public Task get(Actor actor, String id) {
        return transaction.execute(tx -> tasks.find(trips.get(id, actor, false), false));
    }

    /** 经理显式重试异常查询/补偿；不能将未知订单人工标记为成功。 */
    public Task retry(Actor actor, String id) {
        role(actor, Role.MANAGER);
        return transaction.execute(
                tx -> {
                    Trip trip = trips.get(id, actor, true);
                    Task task = tasks.find(trip, true);
                    require(
                            task != null && task.status == State.MANUAL_REQUIRED,
                            409,
                            "STATE_CONFLICT",
                            "当前无需人工处理");
                    task.operatorRetry = true;
                    task.failures = 0;
                    task.actions = 0;
                    task.nextAttemptMs = 0;
                    task.status = task.items.isEmpty() ? State.QUOTING : State.COMPENSATING;
                    record(task, "经理确认模拟供应商已恢复，重新查单并执行撤销");
                    tasks.save(task, null, 0);
                    event(trip, actor, "人工恢复补偿", "保留原订单键；只查单与撤销，不补建订单");
                    trips.save(trip);
                    return task;
                });
    }

    /** 每轮最多 20 项；失败保留检查点，日志仅包含任务标识与错误类型。 */
    void tick() {
        for (var due : tasks.due()) {
            try {
                Actor actor = auth.taskActor(due.organizationId(), due.ownerId());
                Work work = transaction.execute(tx -> claim(actor, due));
                if (work != null) execute(actor, work);
            } catch (RuntimeException ex) {
                LOG.warn("Fulfillment {} failed: {}", due.id(), ex.getClass().getSimpleName());
            }
        }
    }

    private Work claim(Actor actor, FulfillmentRepository.Due due) {
        Trip trip = trips.get(due.tripId(), actor, true);
        Task task = tasks.findById(trip, due.id());
        if (task == null
                || !active(task.status)
                || !tasks.available(task)
                || task.nextAttemptMs > System.currentTimeMillis()) return null;
        if (task.status == State.WAITING_APPROVAL) {
            if (trip.planRevision != task.planRevision
                    || !Objects.equals(trip.approvedPlan, task.plan)
                    || trip.status == Status.REJECTED) {
                finish(task, State.CANCELLED, "申请或方案已变更，原授权失效，需重新提交审批");
                return null;
            }
            if (trip.status == Status.SUBMITTED) {
                task.nextAttemptMs = System.currentTimeMillis() + 1000;
                tasks.save(task, null, 0);
                return null;
            }
            if (trip.status != Status.APPROVED || trip.booking != null) {
                finish(task, State.CANCELLED, "申请不再满足预订条件");
                return null;
            }
            task.status = State.QUOTING;
            record(task, "读取到经理审批通过，开始供应商核价");
        }
        // 核价期间申请仍可修改；只有在锁内确认原审批后，才能创建待发送的订单。
        if (task.status == State.QUOTING
                && (trip.status != Status.APPROVED
                        || trip.planRevision != task.planRevision
                        || !Objects.equals(trip.approvedPlan, task.plan))) {
            finish(task, State.CANCELLED, "核价期间审批快照失效，未下单");
            return null;
        }
        String operation = "quotes";
        int index = -1;
        if (task.status == State.BOOKING || task.status == State.COMPENSATING) {
            boolean compensating = task.status == State.COMPENSATING;
            for (int i = 0; i < task.items.size(); i++) {
                Item item = task.items.get(i);
                if (compensating && "PENDING".equals(item.status)) {
                    item.status = "SKIPPED";
                    continue;
                }
                if (Set.of("UNKNOWN", "SENDING", "CANCEL_UNKNOWN").contains(item.status)) {
                    index = i;
                    operation = "query";
                    break;
                }
                if (compensating && "CONFIRMED".equals(item.status)) {
                    index = i;
                    operation = "cancel";
                    item.status = "CANCEL_UNKNOWN";
                    break;
                }
                if (!compensating && "PENDING".equals(item.status)) {
                    index = i;
                    operation = "create";
                    item.status = "SENDING";
                    break;
                }
            }
            if (index < 0) {
                task.status = compensating ? State.COMPENSATED : State.SUCCEEDED;
                record(task, compensating ? "已撤销全部成功项，未完成整体预订" : "全部分项预订成功，可提交报销");
                trip.booking =
                        new Booking(
                                task.id,
                                task.plan.totalCents(),
                                compensating ? "COMPENSATED" : "CONFIRMED",
                                BookingMode.NORMAL);
                trip.status = compensating ? Status.BOOKING_FAILED : Status.BOOKED;
                event(trip, actor, compensating ? "分项预订已补偿" : "分项预订成功", task.message);
                trips.save(trip);
                tasks.save(task, null, 0);
                return null;
            }
        }
        if (++task.actions > 60) {
            finish(task, State.MANUAL_REQUIRED, "执行次数达到上限，等待经理处理");
            return null;
        }
        String token = UUID.randomUUID().toString();
        record(
                task,
                index < 0
                        ? "已记录核价动作"
                        : "已记录 "
                                + task.items.get(index).quote.offerId()
                                + " 的 "
                                + operation
                                + " 动作");
        tasks.save(task, token, System.currentTimeMillis() + 15000);
        return new Work(task, token, operation, index);
    }

    private record SupplierResult(List<Quote> quotes, Order order) {}

    private void execute(Actor actor, Work work) {
        SupplierResult result;
        try {
            result =
                    work.index() < 0
                            ? new SupplierResult(supplier.quotes(work.task()), null)
                            : new SupplierResult(
                                    null,
                                    supplier.order(
                                            work.task(),
                                            work.task().items.get(work.index()),
                                            work.operation()));
        } catch (RuntimeException ex) {
            LOG.warn(
                    "Supplier action {} for {} failed: {}",
                    work.operation(),
                    work.task().id,
                    ex.getClass().getSimpleName());
            transaction.executeWithoutResult(tx -> complete(actor, work, null));
            return;
        }
        transaction.executeWithoutResult(tx -> complete(actor, work, result));
    }

    private void complete(Actor actor, Work work, SupplierResult result) {
        Trip trip = trips.get(work.task().tripId, actor, true);
        Task task = tasks.findById(trip, work.task().id);
        if (task == null || !tasks.owns(task, work.token())) return;
        if (result == null) {
            if (work.index() >= 0 && "create".equals(work.operation()))
                task.items.get(work.index()).status = "UNKNOWN";
            task.failures++;
            task.nextAttemptMs =
                    System.currentTimeMillis() + Math.min(10000, task.failures * 1000L);
            if (task.failures >= 3) task.status = State.MANUAL_REQUIRED;
            record(task, task.failures >= 3 ? "连续异常，保留原订单与待执行动作，等待经理处理" : "供应商结果未知，将使用原幂等键查询恢复");
        } else if (work.index() < 0) {
            acceptQuotes(trip, actor, task, result.quotes());
        } else {
            acceptOrder(task, task.items.get(work.index()), result.order(), work.operation());
        }
        tasks.save(task, null, 0);
    }

    private void acceptQuotes(Trip trip, Actor actor, Task task, List<Quote> quotes) {
        if (trip.status != Status.APPROVED
                || trip.planRevision != task.planRevision
                || !Objects.equals(trip.approvedPlan, task.plan)) {
            finish(task, State.CANCELLED, "审批快照已失效，未下单");
            return;
        }
        task.items.clear();
        for (int i = 0; i < quotes.size(); i++) {
            Item item = new Item();
            item.key = task.id + ":" + i;
            item.quote = quotes.get(i);
            task.items.add(item);
        }
        for (int i = 0; i < quotes.size(); i++) {
            if (quotes.get(i).amountCents() != task.plan.offers().get(i).totalCents()) {
                finish(task, State.PRICE_CHANGED, "供应商价格与审批金额不同，未下单；请修改申请后重新规划审批");
                return;
            }
            if (quotes.get(i).expiresAtMs() <= System.currentTimeMillis()
                    || quotes.get(i).available() == 0) {
                finish(task, State.EXPIRED, "报价已过期或无库存，未下单；请重新规划审批");
                return;
            }
        }
        task.status = State.BOOKING;
        task.failures = 0;
        task.nextAttemptMs = 0;
        trip.booking = new Booking(null, task.plan.totalCents(), "IN_PROGRESS", BookingMode.NORMAL);
        trip.status = Status.BOOKING_UNKNOWN;
        event(trip, actor, "开始分项预订", "供应商报价与审批快照一致；逐项执行，部分失败则补偿");
        trips.save(trip);
        record(task, "核价通过，交通与酒店分别使用固定幂等键预订");
    }

    private void acceptOrder(Task task, Item item, Order order, String operation) {
        if (!("query".equals(operation)
                && "CANCEL_UNKNOWN".equals(item.status)
                && "CONFIRMED".equals(order.status()))) task.failures = 0;
        task.nextAttemptMs = 0;
        item.orderNo = order.orderNo();
        switch (order.status()) {
            case "NOT_FOUND" ->
                    item.status = task.status == State.COMPENSATING ? "SKIPPED" : "PENDING";
            case "CONFIRMED" -> item.status = "CONFIRMED";
            case "REJECTED", "CANCELLED" -> {
                item.status = order.status();
                task.status = State.COMPENSATING;
            }
            case "CANCEL_REJECTED" -> {
                item.status = "CONFIRMED";
                task.status = State.MANUAL_REQUIRED;
            }
            default -> throw new IllegalStateException("Unsupported supplier state");
        }
        record(
                task,
                item.quote.offerId()
                        + " · "
                        + operation
                        + " → "
                        + order.status()
                        + (task.status == State.MANUAL_REQUIRED ? "，撤销失败，等待经理处理" : ""));
    }

    private void finish(Task task, State status, String message) {
        task.status = status;
        record(task, message);
        tasks.save(task, null, 0);
    }

    private static boolean active(State status) {
        return Set.of(State.WAITING_APPROVAL, State.QUOTING, State.BOOKING, State.COMPENSATING)
                .contains(status);
    }

    private static void record(Task task, String message) {
        task.message = message;
        if (task.events.size() >= 80) task.events.removeFirst();
        int sequence = task.events.isEmpty() ? 1 : task.events.getLast().sequence() + 1;
        task.events.add(new FulfillmentModels.Event(sequence, System.currentTimeMillis(), message));
    }
}

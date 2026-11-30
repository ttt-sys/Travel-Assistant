package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.RemoteExpenseModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.validation.Validator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** 主服务的报销委派入口：只传授权快照，网络操作不持有业务事务，远程产物无权批准报销。 */
@Service
public class RemoteExpenseService {
    private final RemoteExpenseRepository repository;
    private final TripRepository trips;
    private final AttachmentService attachments;
    private final AuthService auth;
    private final A2aExpenseClient client;
    private final TransactionTemplate transaction;
    private final RuntimeGovernance governance;
    private final Validator validator;
    private final JsonCodec json;

    public RemoteExpenseService(
            RemoteExpenseRepository repository,
            TripRepository trips,
            AttachmentService attachments,
            AuthService auth,
            A2aExpenseClient client,
            TransactionTemplate transaction,
            RuntimeGovernance governance,
            Validator validator,
            ObjectMapper mapper) {
        this.repository = repository;
        this.trips = trips;
        this.attachments = attachments;
        this.auth = auth;
        this.client = client;
        this.transaction = RuntimeGovernance.readCommitted(transaction);
        this.governance = governance;
        this.validator = validator;
        json = new JsonCodec(mapper);
    }

    public boolean configured() {
        return client.configured();
    }

    /** 通过固定服务卡验证能力；调用者只能是员工或财务，不返回密钥。 */
    public com.fasterxml.jackson.databind.JsonNode discover(Actor actor) {
        role(actor);
        return client.discover();
    }

    /** 请求键绑定申请版本。创建时不访问网络，允许协作主任务在自身事务中委派。 */
    public View start(Actor actor, String tripId, StartInput input) {
        role(actor);
        require(
                input != null && validator.validate(input).isEmpty(),
                400,
                "INVALID_INPUT",
                "请提供有效的请求标识与版本");
        require(configured(), 503, "A2A_NOT_CONFIGURED", "尚未配置独立报销Agent");
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "REMOTE_EXPENSE");
                    repository.lockOwner(actor);
                    Task prior = repository.findRequest(actor, input.requestId());
                    if (prior != null) {
                        authorize(actor, prior);
                        require(
                                prior.view().tripId().equals(tripId)
                                        && prior.view().tripVersion() == input.version(),
                                409,
                                "IDEMPOTENCY_CONFLICT",
                                "请求标识已用于其他快照");
                        return prior.view();
                    }
                    Trip trip = trips.get(tripId, actor, true);
                    TripService.checkVersion(trip, input.version());
                    repository.capacity(actor);
                    String id = UUID.randomUUID().toString();
                    governance.admit(actor, "REMOTE_EXPENSE", id, tripId, null);
                    Snapshot snapshot = snapshot(actor, trip, id);
                    repository.insert(actor, id, input, snapshot, System.currentTimeMillis());
                    return repository.owned(actor, id).view();
                });
    }

    /** 当前授权再次校验后读取本人回执和结果；审批角色变化不会沿用旧任务授权。 */
    public View get(Actor actor, String id) {
        Task task = repository.owned(actor, id);
        authorize(actor, task);
        return task.view();
    }

    /** 返回当前角色下本人最近二十条回执，不向其他财务或同组织员工共享委派产物。 */
    public List<View> list(Actor actor, String tripId) {
        role(actor);
        trips.get(tripId, actor, false);
        return repository.list(actor, tripId);
    }

    /** 恢复通信沿用原messageId/remoteTaskId，不重新运行已经终结的远程任务。 */
    public View resume(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "REMOTE_EXPENSE");
                    repository.lockOwner(actor);
                    Task task = repository.owned(actor, id);
                    authorize(actor, task);
                    repository.capacity(actor);
                    governance.admit(actor, "REMOTE_EXPENSE", id, task.view().tripId(), id);
                    repository.resume(task, System.currentTimeMillis());
                    return repository.owned(actor, id).view();
                });
    }

    /** 先保存取消意图；远端可能已经完成，结果仍不再被本地采用。 */
    public View cancel(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    governance.lock(actor, "REMOTE_EXPENSE");
                    repository.lockOwner(actor);
                    Task task = repository.owned(actor, id);
                    authorize(actor, task);
                    repository.cancel(task, System.currentTimeMillis());
                    return repository.owned(actor, id).view();
                });
    }

    /** 仅下载本地校验通过的结构化结果；不代理远程任意URL，也不返回凭据或原始票据。 */
    public byte[] download(Actor actor, String id) {
        View view = get(actor, id);
        require(
                view.status() == State.SUCCEEDED && view.result() != null,
                409,
                "A2A_RESULT_NOT_READY",
                "远程核对尚未成功");
        return json.write(view.result()).getBytes(StandardCharsets.UTF_8);
    }

    /** 每轮推进一个回执，租约过期后复用幂等消息找回原任务。离线明确等待人工恢复。 */
    public void tick() {
        if (!configured()) return;
        Task task = transaction.execute(tx -> repository.claim(System.currentTimeMillis()));
        if (task == null) return;
        try {
            Actor actor =
                    auth.coordinationActor(task.scope().organizationId(), task.scope().ownerId());
            authorize(actor, task);
            require(
                    System.currentTimeMillis() < task.deadlineAtMs(),
                    504,
                    "A2A_WAIT_LIMIT",
                    "等待远程任务超过90秒，请检查服务后恢复");
            RemoteTask remote =
                    task.view().remoteTaskId() == null
                            ? client.send(task.scope(), task.view().id(), task.snapshot())
                            : client.get(task.scope(), task.view().remoteTaskId());
            if (task.view().remoteTaskId() != null)
                require(
                        task.view().remoteTaskId().equals(remote.id()),
                        502,
                        "A2A_PROTOCOL",
                        "远程任务标识发生变化");
            if (task.view().cancelRequested()) {
                String expectedId = remote.id();
                if (Set.of("submitted", "working").contains(remote.state()))
                    remote = client.cancel(task.scope(), expectedId);
                require(
                        expectedId.equals(remote.id())
                                && !Set.of("submitted", "working").contains(remote.state()),
                        502,
                        "A2A_PROTOCOL",
                        "远程取消回执不正确");
                repository.accept(task, remote, State.CANCELLED, System.currentTimeMillis());
                return;
            }
            State next =
                    switch (remote.state()) {
                        case "completed" -> State.SUCCEEDED;
                        case "canceled" -> State.CANCELLED;
                        case "failed", "rejected" -> State.FAILED;
                        default -> State.REMOTE_RUNNING;
                    };
            if (next == State.SUCCEEDED) validate(task.snapshot(), remote.result());
            repository.accept(task, remote, next, System.currentTimeMillis());
        } catch (BusinessException failure) {
            repository.fail(
                    task,
                    failure.code,
                    Set.of(
                                    "A2A_UNAVAILABLE",
                                    "A2A_AUTHENTICATION",
                                    "A2A_CAPACITY",
                                    "A2A_WAIT_LIMIT")
                            .contains(failure.code),
                    System.currentTimeMillis());
        } catch (RuntimeException failure) {
            repository.fail(task, "A2A_INTERNAL", false, System.currentTimeMillis());
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .error("Remote expense dispatch failed: {}", task.view().id(), failure);
        }
    }

    /** 远程响应不作为金额事实：再次核对快照身份、合计及所有行引用和建议代码。 */
    private void validate(Snapshot snapshot, Result result) {
        long total = snapshot.lines().stream().mapToLong(Line::amountCents).sum();
        require(
                result != null
                        && snapshot.tripId().equals(result.tripId())
                        && snapshot.tripVersion() == result.tripVersion()
                        && result.totalCents() == total
                        && result.receiptCount() == snapshot.receiptRefs().size()
                        && result.findings() != null
                        && result.findings().size() <= 65,
                502,
                "A2A_RESULT_INVALID",
                "远程产物与授权快照不一致");
        Set<Finding> unique = new HashSet<>();
        for (Finding finding : result.findings()) {
            require(
                    finding != null && finding.code() != null && unique.add(finding),
                    502,
                    "A2A_RESULT_INVALID",
                    "远程建议重复或缺失");
            boolean lineFinding =
                    Set.of("RECEIPT_REQUIRED", "DUPLICATE_RECEIPT").contains(finding.code());
            require(
                    lineFinding
                            ? finding.lineIndex() >= 0
                                    && finding.lineIndex() < snapshot.lines().size()
                            : finding.lineIndex() == -1
                                    && Set.of(
                                                    "BOOKING_REQUIRED",
                                                    "EXPENSE_ITEMS_REQUIRED",
                                                    "UNUSED_RECEIPT",
                                                    "OVER_BUDGET")
                                            .contains(finding.code()),
                    502,
                    "A2A_RESULT_INVALID",
                    "远程建议引用非法行或能力");
        }
    }

    private Snapshot snapshot(Actor actor, Trip trip, String salt) {
        var receipts =
                attachments.list(actor, trip.id).stream()
                        .map(receipt -> receiptRef(salt, receipt.receiptNo()))
                        .distinct()
                        .sorted()
                        .toList();
        List<Line> lines =
                trip.expense == null
                        ? List.of()
                        : trip.expense.items().stream()
                                .map(
                                        line ->
                                                new Line(
                                                        line.category(),
                                                        line.amountCents(),
                                                        receiptRef(salt, line.receiptNo())))
                                .toList();
        return new Snapshot(
                trip.id,
                trip.version,
                trip.booking != null && "CONFIRMED".equals(trip.booking.status()),
                trip.request.budgetCents(),
                lines,
                receipts);
    }

    private String receiptRef(String salt, String receiptNo) {
        return A2aExpenseClient.hash((salt + ":" + receiptNo).getBytes(StandardCharsets.UTF_8));
    }

    private void authorize(Actor actor, Task task) {
        role(actor);
        require(
                actor.role().name().equals(task.ownerRole()),
                403,
                "TASK_ROLE_CHANGED",
                "任务所属角色已变化");
        trips.get(task.view().tripId(), actor, false);
    }

    private void role(Actor actor) {
        require(
                actor.role() == Role.EMPLOYEE || actor.role() == Role.FINANCE,
                403,
                "FORBIDDEN",
                "仅员工或财务可使用报销辅助");
    }
}

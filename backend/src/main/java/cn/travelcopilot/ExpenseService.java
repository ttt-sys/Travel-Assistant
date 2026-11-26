package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;
import static cn.travelcopilot.TripService.*;

import cn.travelcopilot.Models.*;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;

/** 报销核算与财务审核。组织内票据唯一约束阻止跨单重复报销；不包含真实打款。 */
@Service
public class ExpenseService {
    private final TripRepository repository;
    private final TransactionTemplate transaction;
    private final AttachmentService attachments;

    public ExpenseService(
            TripRepository repository,
            TransactionTemplate transaction,
            AttachmentService attachments) {
        this.repository = repository;
        this.transaction = transaction;
        this.attachments = attachments;
    }

    /** 已模拟预订的申请可提交费用。演示允许提前录入行程日期内的费用，金额不能超过申请预算。 */
    public Trip submit(Actor actor, String id, ExpenseInput input) {
        role(actor, Role.EMPLOYEE);
        try {
            return transaction.execute(
                    tx -> {
                        Trip trip = repository.get(id, actor, true);
                        checkVersion(trip, input.version());
                        state(trip, Status.BOOKED, Status.EXPENSE_REJECTED);
                        long total = 0;
                        var receipts = new HashSet<String>();
                        for (ExpenseLine item : input.items()) {
                            require(
                                    !item.date().isBefore(trip.request.startDate())
                                            && !item.date().isAfter(trip.request.endDate()),
                                    422,
                                    "EXPENSE_DATE",
                                    "费用日期必须在差旅行程内");
                            require(
                                    item.receiptNo().equals(item.receiptNo().trim())
                                            && receipts.add(item.receiptNo()),
                                    422,
                                    "DUPLICATE_RECEIPT",
                                    "票据编号不能有首尾空格或在明细中重复");
                            total = Math.addExact(total, item.amountCents());
                        }
                        require(
                                total <= trip.request.budgetCents(),
                                422,
                                "EXPENSE_BUDGET",
                                "报销总额不能超过申请预算");
                        attachments.validateReceipts(trip, receipts);
                        // 子仓库在同一事务替换明细；组织内票据唯一键失败时整体回滚。
                        trip.expense = new Expense(input.items(), total);
                        trip.status = Status.EXPENSE_SUBMITTED;
                        event(
                                trip,
                                actor,
                                "提交报销",
                                "共 "
                                        + input.items().size()
                                        + " 条费用，合计 "
                                        + java.math.BigDecimal.valueOf(total, 2)
                                        + " 元");
                        repository.save(trip);
                        return trip;
                    });
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "DUPLICATE_RECEIPT", "票据编号已被其他报销单使用，请检查");
        }
    }

    /** 财务审核已提交明细；通过仅归档状态，不包含资金支付；退回允许原单修正重提。 */
    public Trip review(Actor actor, String id, Decision decision) {
        role(actor, Role.FINANCE);
        return transaction.execute(
                tx -> {
                    Trip trip = repository.get(id, actor, true);
                    checkVersion(trip, decision.version());
                    state(trip, Status.EXPENSE_SUBMITTED);
                    trip.status = decision.approved() ? Status.COMPLETED : Status.EXPENSE_REJECTED;
                    event(trip, actor, decision.approved() ? "报销审核通过" : "报销退回", decision.note());
                    repository.recordApproval(trip, actor, decision, "EXPENSE");
                    repository.save(trip);
                    return trip;
                });
    }
}

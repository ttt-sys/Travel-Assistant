package cn.travelcopilot.expenseagent;

import java.util.*;

/** DEMO确定性核对，只处理授权快照；凭证ref为主服务生成的摘要，不读取图片、不验真。 */
public final class ExpenseAnalysis {
    private ExpenseAnalysis() {}

    public record Line(String category, long amountCents, String receiptRef) {}

    public record Input(
            String tripId,
            int tripVersion,
            boolean booked,
            long budgetCents,
            List<Line> lines,
            List<String> receiptRefs) {}

    public record Finding(String code, int lineIndex) {}

    /** lineIndex=-1 表示整单建议；金额均为人民币分。 */
    public record Result(
            String tripId,
            int tripVersion,
            long totalCents,
            int receiptCount,
            List<Finding> findings) {}

    /** 缺项是可解释分析结果；非法协议输入抛出错误，不能伪装成空的成功结果。 */
    public static Result analyze(Input input) {
        validate(input);
        List<Finding> findings = new ArrayList<>();
        if (!input.booked()) findings.add(new Finding("BOOKING_REQUIRED", -1));
        if (input.lines().isEmpty()) findings.add(new Finding("EXPENSE_ITEMS_REQUIRED", -1));
        Set<String> available = new HashSet<>(input.receiptRefs());
        Set<String> used = new HashSet<>();
        long total = 0;
        for (int index = 0; index < input.lines().size(); index++) {
            Line line = input.lines().get(index);
            total = Math.addExact(total, line.amountCents());
            if (!available.contains(line.receiptRef()))
                findings.add(new Finding("RECEIPT_REQUIRED", index));
            if (!used.add(line.receiptRef())) findings.add(new Finding("DUPLICATE_RECEIPT", index));
        }
        if (available.stream().anyMatch(ref -> !used.contains(ref)))
            findings.add(new Finding("UNUSED_RECEIPT", -1));
        if (total > input.budgetCents()) findings.add(new Finding("OVER_BUDGET", -1));
        return new Result(
                input.tripId(),
                input.tripVersion(),
                total,
                available.size(),
                List.copyOf(findings));
    }

    static void validate(Input input) {
        if (input == null
                || !isUuid(input.tripId())
                || input.tripVersion() < 0
                || input.budgetCents() < 100
                || input.budgetCents() > 10000000
                || input.lines() == null
                || input.lines().size() > 30
                || input.receiptRefs() == null
                || input.receiptRefs().size() > 16)
            throw new RpcFailure(-32602, "Invalid expense snapshot");
        for (Line line : input.lines())
            if (line == null
                    || line.category() == null
                    || !Set.of("TRANSPORT", "HOTEL", "MEAL", "OTHER").contains(line.category())
                    || line.amountCents() < 1
                    || line.amountCents() > 10000000
                    || !isReceiptRef(line.receiptRef()))
                throw new RpcFailure(-32602, "Invalid expense line");
        if (input.receiptRefs().stream().anyMatch(ref -> !isReceiptRef(ref))
                || new HashSet<>(input.receiptRefs()).size() != input.receiptRefs().size())
            throw new RpcFailure(-32602, "Invalid receipt references");
    }

    static boolean isUuid(String value) {
        return value != null && value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    private static boolean isReceiptRef(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }
}

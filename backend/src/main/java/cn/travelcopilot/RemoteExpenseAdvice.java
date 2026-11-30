package cn.travelcopilot;

/** 只展示白名单核对代码；不渲染远程自由文本或把远程输出当成业务指令。 */
final class RemoteExpenseAdvice {
    private RemoteExpenseAdvice() {}

    static String describe(RemoteExpenseModels.Finding finding) {
        return switch (finding.code()) {
            case "BOOKING_REQUIRED" -> "尚无成功预订记录";
            case "EXPENSE_ITEMS_REQUIRED" -> "尚未保存报销费用明细";
            case "RECEIPT_REQUIRED" -> "第" + (finding.lineIndex() + 1) + "项费用缺少关联凭证";
            case "DUPLICATE_RECEIPT" -> "第" + (finding.lineIndex() + 1) + "项费用重复使用凭证";
            case "UNUSED_RECEIPT" -> "存在未关联费用的凭证";
            case "OVER_BUDGET" -> "费用合计超过申请预算";
            default -> throw new IllegalArgumentException("Unsupported expense finding");
        };
    }
}

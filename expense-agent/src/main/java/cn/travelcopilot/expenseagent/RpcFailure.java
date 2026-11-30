package cn.travelcopilot.expenseagent;

/** 仅保存可对外返回的稳定协议错误，不包含输入原文、SQL或密钥。 */
final class RpcFailure extends RuntimeException {
    final int code;

    RpcFailure(int code, String message) {
        super(message);
        this.code = code;
    }
}

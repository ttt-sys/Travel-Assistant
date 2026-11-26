package cn.travelcopilot;

/** 可预期的业务拒绝，状态码与稳定错误码在 HTTP 边界统一输出。 */
public class BusinessException extends RuntimeException {
    public final int status;
    public final String code;

    public BusinessException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public BusinessException(int status, String code, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
    }

    public static void require(boolean condition, int status, String code, String message) {
        if (!condition) throw new BusinessException(status, code, message);
    }
}

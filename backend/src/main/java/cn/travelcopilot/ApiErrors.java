package cn.travelcopilot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.util.UUID;

/** 统一错误响应，不向客户端泄露 SQL、堆栈或模型凭据。 */
@RestControllerAdvice
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<?> business(BusinessException ex) {
        return ResponseEntity.status(ex.status)
                .body(Map.of("code", ex.code, "message", ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> validation(MethodArgumentNotValidException ex) {
        String field =
                ex.getBindingResult().getFieldErrors().stream()
                        .findFirst()
                        .map(e -> e.getField())
                        .orElse("request");
        return ResponseEntity.badRequest()
                .body(Map.of("code", "INVALID_INPUT", "message", "请检查输入字段：" + field));
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        org.springframework.web.multipart.support.MissingServletRequestPartException.class,
        org.springframework.web.bind.MissingServletRequestParameterException.class
    })
    ResponseEntity<?> malformed() {
        return ResponseEntity.badRequest()
                .body(Map.of("code", "INVALID_INPUT", "message", "请求格式或字段取值不正确"));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    ResponseEntity<?> oversizedUpload() {
        return ResponseEntity.status(413)
                .body(Map.of("code", "FILE_SIZE", "message", "凭证文件超过上传限制，请使用 1 MB 以内的文件"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> unexpected(Exception ex) {
        String traceId = org.slf4j.MDC.get("traceId");
        if (traceId == null) traceId = UUID.randomUUID().toString();
        // 驱动及外部客户端异常消息可能带SQL参数或响应正文；默认日志只保留类型与追踪号。
        LOG.error(
                "Unhandled request failure traceId={} exceptionType={}",
                traceId,
                ex.getClass().getName());
        return ResponseEntity.internalServerError()
                .body(
                        Map.of(
                                "code",
                                "INTERNAL_ERROR",
                                "message",
                                "服务暂时异常，请重试",
                                "traceId",
                                traceId));
    }
}

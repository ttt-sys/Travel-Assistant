package cn.travelcopilot;

import java.net.http.*;
import java.time.Duration;
import java.util.List;

/** 两个模型入口共享响应字节上限及覆盖正文的截止时间，防止仅响应头及时返回的长挂起。 */
final class BoundedModelHttp {
    private BoundedModelHttp() {}

    /** 截止时间覆盖响应正文；供应商已返回响应头但不结束正文时也取消请求。 */
    static HttpResponse<String> send(HttpClient http, HttpRequest request, Duration timeout)
            throws Exception {
        var response = http.sendAsync(request, limitedBody());
        try {
            return response.get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException ex) {
            response.cancel(true);
            throw new HttpTimeoutException("Conversation response deadline exceeded");
        } catch (InterruptedException ex) {
            response.cancel(true);
            throw ex;
        } catch (java.util.concurrent.ExecutionException ex) {
            if (ex.getCause() instanceof Exception cause) throw cause;
            throw new java.io.IOException("Conversation request failed", ex);
        }
    }

    /** 在接收阶段限制响应至128KiB，避免先加载任意大供应商正文后再检查。 */
    private static HttpResponse.BodyHandler<String> limitedBody() {
        return info ->
                new HttpResponse.BodySubscriber<>() {
                    private final java.io.ByteArrayOutputStream bytes =
                            new java.io.ByteArrayOutputStream();
                    private final java.util.concurrent.CompletableFuture<String> result =
                            new java.util.concurrent.CompletableFuture<>();
                    private java.util.concurrent.Flow.Subscription subscription;

                    public java.util.concurrent.CompletionStage<String> getBody() {
                        return result;
                    }

                    public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
                        subscription = value;
                        value.request(1);
                    }

                    public void onNext(List<java.nio.ByteBuffer> buffers) {
                        for (var buffer : buffers) {
                            if (bytes.size() + buffer.remaining() > 131072) {
                                subscription.cancel();
                                result.completeExceptionally(
                                        new IllegalStateException("Model response limit"));
                                return;
                            }
                            byte[] chunk = new byte[buffer.remaining()];
                            buffer.get(chunk);
                            bytes.writeBytes(chunk);
                        }
                        subscription.request(1);
                    }

                    public void onError(Throwable failure) {
                        result.completeExceptionally(failure);
                    }

                    public void onComplete() {
                        result.complete(bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
                    }
                };
    }
}

package cn.travelcopilot;

import io.minio.*;

import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** MinIO/S3私有桶适配器；固定region避免额外查询，不生成公开URL或放宽桶权限。 */
final class S3ToolResultObjects implements ToolResultObjects, AutoCloseable {
    private final MinioClient client;
    private final OkHttpClient http;
    private final String bucket;

    S3ToolResultObjects(String endpoint, String accessKey, String secretKey, String bucket) {
        URI uri = URI.create(endpoint);
        boolean local =
                "127.0.0.1".equals(uri.getHost())
                        || "localhost".equals(uri.getHost())
                        || "[::1]".equals(uri.getHost());
        if (!("https".equals(uri.getScheme()) || (local && "http".equals(uri.getScheme())))
                || uri.getUserInfo() != null
                || accessKey.isBlank()
                || secretKey.isBlank()
                || !bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]"))
            throw new IllegalArgumentException("Invalid private object storage configuration");
        this.bucket = bucket;
        http =
                new OkHttpClient.Builder()
                        // 本地存储长时间空闲后可能关闭连接；提前退役空闲连接，保持写操作不自动重试。
                        .connectionPool(new ConnectionPool(2, 1, TimeUnit.SECONDS))
                        .connectTimeout(Duration.ofSeconds(1))
                        .readTimeout(Duration.ofSeconds(2))
                        .writeTimeout(Duration.ofSeconds(2))
                        .callTimeout(Duration.ofSeconds(3))
                        .retryOnConnectionFailure(false)
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
        client =
                MinioClient.builder()
                        .endpoint(endpoint)
                        .credentials(accessKey, secretKey)
                        .region("us-east-1")
                        .httpClient(http)
                        .build();
    }

    /** 仅在显式启用本地开发初始化时调用；默认要求运维预建私有桶，不修改既有桶策略。 */
    void ensureBucket() {
        try {
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                try {
                    client.makeBucket(
                            MakeBucketArgs.builder().bucket(bucket).region("us-east-1").build());
                } catch (io.minio.errors.ErrorResponseException concurrent) {
                    if (!"BucketAlreadyOwnedByYou".equals(concurrent.errorResponse().code()))
                        throw concurrent;
                }
            }
        } catch (Exception failure) {
            throw unavailable(failure);
        }
    }

    @Override
    public void put(String key, byte[] content) {
        if (content.length > MAX_BYTES)
            throw new BusinessException(422, "TOOL_RESULT_TOO_LARGE", "工具结果超过2MiB限制");
        try (var input = new ByteArrayInputStream(content)) {
            client.putObject(
                    PutObjectArgs.builder().bucket(bucket).object(key).stream(
                                    input, content.length, -1)
                            .contentType("application/json")
                            .build());
        } catch (Exception failure) {
            throw unavailable(failure);
        }
    }

    @Override
    public byte[] read(String key) {
        try (var input =
                client.getObject(GetObjectArgs.builder().bucket(bucket).object(key).build())) {
            byte[] content = input.readNBytes(MAX_BYTES + 1);
            if (content.length > MAX_BYTES)
                throw new BusinessException(409, "TOOL_RESULT_CORRUPT", "工具结果超过允许大小");
            return content;
        } catch (BusinessException failure) {
            throw failure;
        } catch (Exception failure) {
            throw unavailable(failure);
        }
    }

    private BusinessException unavailable(Exception failure) {
        if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        // 只记录故障类型，不输出端点、签名、对象键或凭据，便于区分网络与服务端错误。
        org.slf4j.LoggerFactory.getLogger(getClass())
                .warn(
                        "Private tool result storage unavailable: {}",
                        failure.getClass().getSimpleName());
        return new BusinessException(503, "TOOL_RESULT_STORAGE", "私有对象存储不可用，请恢复后重试", failure);
    }

    @Override
    public void close() {
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }
}

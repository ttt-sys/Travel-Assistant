package cn.travelcopilot;

import cn.travelcopilot.AgentRunModels.Checkpoint;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** 大工具结果内容寻址存储。数据库只保存作用域绑定的引用，原文不进入任务公开视图。 上传在数据库事务外完成；取消/事务回滚可能留下未引用对象，禁止据此视为业务已提交。 */
@Component
public class ToolResultStore {
    private static final String REFERENCE_FIELD = "$toolResult";
    private final ObjectMapper json;
    private final int inlineLimitBytes;
    private final String mode;
    private final ToolResultObjects local;
    private final S3ToolResultObjects s3;

    @Autowired
    public ToolResultStore(
            ObjectMapper json,
            @Value("${travel.tool-results.mode:LOCAL}") String mode,
            @Value("${travel.tool-results.directory:./data/tool-results}") String directory,
            @Value("${travel.tool-results.inline-limit-bytes:4096}") int inlineLimitBytes,
            @Value("${travel.tool-results.endpoint:}") String endpoint,
            @Value("${travel.tool-results.access-key:}") String accessKey,
            @Value("${travel.tool-results.secret-key:}") String secretKey,
            @Value("${travel.tool-results.bucket:travel-tool-results}") String bucket,
            @Value("${travel.tool-results.create-bucket:false}") boolean createBucket) {
        this(
                json,
                mode,
                inlineLimitBytes,
                new LocalToolResultObjects(Path.of(directory)),
                endpoint.isBlank()
                        ? null
                        : new S3ToolResultObjects(endpoint, accessKey, secretKey, bucket));
        if (createBucket && s3 != null) s3.ensureBucket();
    }

    ToolResultStore(
            ObjectMapper json,
            String mode,
            int inlineLimitBytes,
            ToolResultObjects local,
            S3ToolResultObjects s3) {
        if (!Set.of("LOCAL", "S3").contains(mode)
                || inlineLimitBytes < 256
                || inlineLimitBytes > 65536
                || ("S3".equals(mode) && s3 == null))
            throw new IllegalArgumentException("Invalid tool result storage configuration");
        this.json = json;
        this.mode = mode;
        this.inlineLimitBytes = inlineLimitBytes;
        this.local = local;
        this.s3 = s3;
    }

    /** 保存可信工具JSON，超过阈值返回引用；最大2MiB，失败不写成功检查点。调用必须位于事务外。 */
    JsonNode persist(Checkpoint run, String toolName, JsonNode result) {
        if (result == null || !result.isObject() || result.has(REFERENCE_FIELD)) throw corrupt();
        try {
            byte[] content = json.writeValueAsBytes(result);
            if (content.length > ToolResultObjects.MAX_BYTES)
                throw new BusinessException(422, "TOOL_RESULT_TOO_LARGE", "工具结果超过2MiB限制");
            if (content.length <= inlineLimitBytes) return result;
            String sha256 = digest(content);
            String key = scope(run, toolName) + "/" + sha256 + ".json";
            objects(mode).put(key, content);
            return json.createObjectNode()
                    .set(
                            REFERENCE_FIELD,
                            json.valueToTree(new Reference(1, mode, key, sha256, content.length)));
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize tool result", failure);
        }
    }

    /** 仅对已鉴权任务的服务端检查点解引用；逐个校验作用域、长度和SHA-256，不修改持久化引用。 */
    Map<String, JsonNode> resolve(Checkpoint run) {
        Map<String, JsonNode> resolved = new LinkedHashMap<>();
        run.results.forEach((tool, value) -> resolved.put(tool, read(run, tool, value)));
        return resolved;
    }

    JsonNode read(Checkpoint run, String toolName, JsonNode value) {
        if (value == null) throw corrupt();
        if (!value.has(REFERENCE_FIELD)) return value; // 兼容V10以前的内联检查点，不重写历史数据。
        try {
            if (value.size() != 1) throw corrupt();
            Reference reference = json.treeToValue(value.get(REFERENCE_FIELD), Reference.class);
            if (reference == null
                    || reference.version() != 1
                    || reference.sha256() == null
                    || !reference.sha256().matches("[a-f0-9]{64}")
                    || reference.sizeBytes() < 1
                    || reference.sizeBytes() > ToolResultObjects.MAX_BYTES
                    || !(scope(run, toolName) + "/" + reference.sha256() + ".json")
                            .equals(reference.key())) throw corrupt();
            byte[] content = objects(reference.store()).read(reference.key());
            if (content.length != reference.sizeBytes()
                    || !digest(content).equals(reference.sha256())) throw corrupt();
            JsonNode result = json.readTree(content);
            if (result == null || !result.isObject() || result.has(REFERENCE_FIELD))
                throw corrupt();
            return result;
        } catch (JsonProcessingException failure) {
            throw new BusinessException(409, "TOOL_RESULT_CORRUPT", "工具结果格式损坏", failure);
        } catch (java.io.IOException failure) {
            throw new BusinessException(503, "TOOL_RESULT_STORAGE", "工具结果读取失败", failure);
        }
    }

    private ToolResultObjects objects(String store) {
        if ("LOCAL".equals(store)) return local;
        if ("S3".equals(store) && s3 != null) return s3;
        throw new BusinessException(503, "TOOL_RESULT_STORAGE", "检查点所需对象存储未配置，请恢复配置后重试");
    }

    private String scope(Checkpoint run, String toolName) {
        return digest(
                (run.organizationId + "\n" + run.ownerId + "\n" + run.id + "\n" + toolName)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private BusinessException corrupt() {
        return new BusinessException(409, "TOOL_RESULT_CORRUPT", "工具结果引用或内容损坏，请恢复存储后重试");
    }

    @PreDestroy
    void close() {
        if (s3 != null) s3.close();
    }

    /** sizeBytes为UTF-8 JSON字节数；引用仅保存在内部检查点中。 */
    record Reference(int version, String store, String key, String sha256, int sizeBytes) {}
}

package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.AnalysisModels.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** 每个任务一个独立 Linux worker 容器。仅 stdin/stdout 传递快照，不挂载宿主目录或 Docker socket。 */
@Component
public class DockerAnalysisSandbox implements AnalysisSandbox {
    static final int MAX_OUTPUT_BYTES = 65536;
    private final boolean enabled;
    private final String image;
    private final ObjectMapper json;

    public DockerAnalysisSandbox(
            @Value("${travel.analysis.enabled:false}") boolean enabled,
            @Value("${travel.analysis.image:travel-report-worker:1}") String image,
            ObjectMapper json) {
        require(image.matches("[a-z0-9][a-z0-9./:@_-]{0,200}"), 500, "SANDBOX_CONFIG", "沙箱镜像配置不正确");
        this.enabled = enabled;
        this.image = image;
        this.json = json;
    }

    @Override
    public boolean configured() {
        return enabled;
    }

    /** 固定资源限制；镜像必须预先构建，禁止执行时拉取或从请求添加命令行参数。 */
    List<String> command(String executionId) {
        String name = containerName(executionId);
        return List.of(
                "docker",
                "run",
                "--rm",
                "--pull=never",
                "--name",
                name,
                "--label",
                "travel-copilot.analysis=true",
                "--network=none",
                "--read-only",
                "--user=65532:65532",
                "--cap-drop=ALL",
                "--security-opt=no-new-privileges",
                "--pids-limit=32",
                "--cpus=0.5",
                "--memory=128m",
                "--memory-swap=128m",
                "--ulimit",
                "fsize=131072:131072",
                "--ulimit",
                "cpu=10:10",
                "--tmpfs",
                "/work:rw,noexec,nosuid,nodev,size=1m,uid=65532,gid=65532,mode=700",
                "--workdir=/work",
                "-i",
                image);
    }

    @Override
    public Report execute(String executionId, Snapshot snapshot) {
        require(enabled, 503, "SANDBOX_NOT_CONFIGURED", "沙箱未配置，请先配置容器环境");
        Process process = null;
        try {
            byte[] request =
                    json.writeValueAsBytes(
                            Map.of("executionId", executionId, "snapshot", snapshot));
            require(request.length <= 16384, 422, "ANALYSIS_INPUT_LIMIT", "报表输入超过限制");
            process =
                    new ProcessBuilder(command(executionId))
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
            Process running = process;
            FutureTask<byte[]> output =
                    new FutureTask<>(
                            () -> {
                                try (var stream = running.getInputStream()) {
                                    byte[] bytes = stream.readNBytes(MAX_OUTPUT_BYTES + 1);
                                    if (bytes.length > MAX_OUTPUT_BYTES) running.destroyForcibly();
                                    return bytes;
                                }
                            });
            Thread.ofVirtual().name("analysis-output").start(output);
            FutureTask<Void> writer =
                    new FutureTask<>(
                            () -> {
                                try (var input = running.getOutputStream()) {
                                    input.write(request);
                                }
                                return null;
                            });
            Thread.ofVirtual().name("analysis-input").start(writer);
            if (!process.waitFor(25, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new BusinessException(504, "SANDBOX_TIMEOUT", "报表执行超时");
            }
            byte[] bytes = output.get(2, TimeUnit.SECONDS);
            writer.get(2, TimeUnit.SECONDS);
            require(bytes.length <= MAX_OUTPUT_BYTES, 422, "SANDBOX_OUTPUT_LIMIT", "报表输出超过限制");
            require(process.exitValue() == 0, 503, "SANDBOX_EXECUTION_FAILED", "容器执行失败，请检查镜像与容器服务");
            return decode(bytes);
        } catch (BusinessException failure) {
            throw failure;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new BusinessException(503, "SANDBOX_INTERRUPTED", "报表执行中断", failure);
        } catch (IOException | ExecutionException | TimeoutException failure) {
            throw new BusinessException(503, "SANDBOX_UNAVAILABLE", "容器服务或报表响应不可用", failure);
        } finally {
            if (process != null) {
                process.destroyForcibly();
                cancel(executionId);
            }
        }
    }

    /** 对全部 stdout 一次解析；拒绝超限与 JSON 后追加内容，避免部分响应被误认为完整产物。 */
    Report decode(byte[] bytes) throws IOException {
        require(bytes.length <= MAX_OUTPUT_BYTES, 422, "SANDBOX_OUTPUT_LIMIT", "报表输出超过限制");
        return json.readerFor(Report.class)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(bytes);
    }

    @Override
    public void cancel(String executionId) {
        if (!enabled || executionId == null) return;
        Process cleanup = null;
        try {
            cleanup =
                    new ProcessBuilder("docker", "rm", "-f", containerName(executionId))
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .redirectError(ProcessBuilder.Redirect.DISCARD)
                            .start();
            if (!cleanup.waitFor(3, TimeUnit.SECONDS))
                org.slf4j.LoggerFactory.getLogger(getClass())
                        .warn("Analysis container cleanup timed out: {}", executionId);
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger(getClass())
                    .warn("Analysis container cleanup unavailable: {}", executionId);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
        } finally {
            if (cleanup != null) cleanup.destroyForcibly();
        }
    }

    private String containerName(String executionId) {
        require(
                executionId != null
                        && executionId.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}"),
                400,
                "INVALID_EXECUTION",
                "执行标识不正确");
        return "travel-analysis-" + executionId;
    }
}

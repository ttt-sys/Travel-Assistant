package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.UUID;

/** CLI 配置契约测试，不启动容器，也不能替代 Linux 容器隔离验收。 */
class DockerAnalysisSandboxTest {
    @Test
    void hardenedCommandCannotAddHostMountsOrNetwork() {
        var sandbox = new DockerAnalysisSandbox(true, "travel-report-worker:1", new ObjectMapper());
        var command = sandbox.command(UUID.randomUUID().toString());
        assertThat(command)
                .contains(
                        "--network=none",
                        "--read-only",
                        "--user=65532:65532",
                        "--cap-drop=ALL",
                        "--security-opt=no-new-privileges",
                        "--memory=128m",
                        "--memory-swap=128m",
                        "--cpus=0.5",
                        "--pids-limit=32",
                        "--pull=never");
        assertThat(command)
                .doesNotContain(
                        "--privileged",
                        "--volume",
                        "-v",
                        "--mount",
                        "--use-api-socket",
                        "--entrypoint");
        assertThat(command.getLast()).isEqualTo("travel-report-worker:1");
    }

    @Test
    void disabledModeNeverStartsHostFallback() {
        var sandbox =
                new DockerAnalysisSandbox(false, "travel-report-worker:1", new ObjectMapper());
        assertThat(sandbox.configured()).isFalse();
        assertThatThrownBy(() -> sandbox.execute(UUID.randomUUID().toString(), null))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo("SANDBOX_NOT_CONFIGURED"));
    }

    @Test
    void executionAndImageCannotInjectArguments() {
        var sandbox = new DockerAnalysisSandbox(true, "travel-report-worker:1", new ObjectMapper());
        assertThatThrownBy(() -> sandbox.command("../host; cmd.exe"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () ->
                                new DockerAnalysisSandbox(
                                        true, "image --privileged", new ObjectMapper()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void oversizedOutputIsRejectedBeforeParsing() {
        var sandbox = new DockerAnalysisSandbox(true, "travel-report-worker:1", new ObjectMapper());
        assertThatThrownBy(() -> sandbox.decode(new byte[65537]))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo("SANDBOX_OUTPUT_LIMIT"));
    }

    @Test
    void trailingDocumentsAndUnknownResultFieldsAreRejected() {
        var sandbox = new DockerAnalysisSandbox(true, "travel-report-worker:1", new ObjectMapper());
        for (String value :
                java.util.List.of(
                        "{\"executionId\":\"x\",\"rows\":[]} {}",
                        "{\"executionId\":\"x\",\"rows\":[],\"path\":\"/etc/passwd\"}"))
            assertThatThrownBy(
                            () ->
                                    sandbox.decode(
                                            value.getBytes(
                                                    java.nio.charset.StandardCharsets.UTF_8)))
                    .isInstanceOf(java.io.IOException.class);
    }
}

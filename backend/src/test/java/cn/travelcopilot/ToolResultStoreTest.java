package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.AgentRunModels.Checkpoint;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** 大结果外置的内容完整性、作用域、兼容性和落盘恢复契约。 */
class ToolResultStoreTest {
    @TempDir Path directory;
    private final ObjectMapper json = new ObjectMapper();

    private ToolResultStore store() {
        return new ToolResultStore(json, "LOCAL", 256, new LocalToolResultObjects(directory), null);
    }

    private Checkpoint run() {
        var run = new Checkpoint();
        run.organizationId = "org";
        run.ownerId = "owner";
        run.id = UUID.randomUUID().toString();
        return run;
    }

    @Test
    void smallAndLegacyResultsRemainInline() {
        var run = run();
        var value = json.createObjectNode().put("budget", 200000);
        assertThat(store().persist(run, "get_application", value)).isEqualTo(value);
        assertThat(store().read(run, "get_application", value)).isEqualTo(value);
    }

    @Test
    void largeResultsAreReferencesAndSurviveNewStoreInstance() throws Exception {
        var run = run();
        var value = json.createObjectNode().put("detail", "测试".repeat(2000));
        var reference = store().persist(run, "search_hotels", value);
        assertThat(json.writeValueAsBytes(reference).length).isLessThan(512);
        assertThat(reference.toString()).doesNotContain("测试");
        assertThat(store().read(run, "search_hotels", reference)).isEqualTo(value);
        assertThat(store().persist(run, "search_hotels", value)).isEqualTo(reference);
        try (var files = Files.walk(directory)) {
            assertThat(files.filter(Files::isRegularFile).count()).isEqualTo(1);
        }
    }

    @Test
    void copiedReferencesCannotCrossOrganizationOwnerRunOrTool() {
        var run = run();
        var value = json.createObjectNode().put("detail", "x".repeat(1000));
        var reference = store().persist(run, "search_hotels", value);
        run.ownerId = "another";
        assertCorrupt(() -> store().read(run, "search_hotels", reference));
        run.ownerId = "owner";
        run.organizationId = "other-org";
        assertCorrupt(() -> store().read(run, "search_hotels", reference));
        run.organizationId = "org";
        assertCorrupt(() -> store().read(run, "search_transport", reference));
        run.id = UUID.randomUUID().toString();
        assertCorrupt(() -> store().read(run, "search_hotels", reference));
    }

    @Test
    void changedBytesAndMissingObjectsNeverBecomeEmptySuccess() throws Exception {
        var run = run();
        var value = json.createObjectNode().put("detail", "x".repeat(1000));
        var reference = store().persist(run, "search_hotels", value);
        Path file = directory.resolve(reference.path("$toolResult").path("key").asText());
        byte[] changed = Files.readAllBytes(file);
        changed[20] = 'z';
        Files.write(file, changed);
        assertCorrupt(() -> store().read(run, "search_hotels", reference));
        Files.delete(file);
        assertThatThrownBy(() -> store().read(run, "search_hotels", reference))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo("TOOL_RESULT_STORAGE"));
    }

    @Test
    void maliciousPathsAndOversizedResultsAreRejected() {
        var local = new LocalToolResultObjects(directory);
        assertCorrupt(() -> local.read("../secret"));
        var run = run();
        assertThatThrownBy(
                        () ->
                                store().persist(
                                                run,
                                                "search_hotels",
                                                json.createObjectNode()
                                                        .put(
                                                                "detail",
                                                                "x"
                                                                        .repeat(
                                                                                ToolResultObjects
                                                                                        .MAX_BYTES))))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo("TOOL_RESULT_TOO_LARGE"));
    }

    private void assertCorrupt(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action)
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        failure -> assertThat(failure.code).isEqualTo("TOOL_RESULT_CORRUPT"));
    }
}

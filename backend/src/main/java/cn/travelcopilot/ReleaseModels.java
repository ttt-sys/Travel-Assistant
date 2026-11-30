package cn.travelcopilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.LocalDate;
import java.util.*;

/** 发布包只含组织配置，不含用户对话、模型密钥、请求正文或任意外部地址。 */
public final class ReleaseModels {
    private ReleaseModels() {}

    public record Assets(
            @NotBlank @Size(max = 8000) String draftPrompt,
            @NotBlank @Size(max = 8000) String rankingPrompt,
            @NotNull @Size(min = 4, max = 4)
                    Map<String, @NotBlank @Size(max = 8192) String> skills) {}

    /** 制度版本不可变，保留规则、有效期、原文哈希及范围；原文仍从受权制度接口取得。 */
    public record Policy(
            String documentId,
            String title,
            String departmentId,
            int version,
            String contentHash,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            KnowledgeModels.Rules rules) {}

    public record Snapshot(
            RuntimeModels.Config limits,
            Assets assets,
            List<SkillCatalog.Manifest> skillCatalog,
            Map<String, Boolean> tools,
            List<Policy> policies) {}

    public record Revision(int revision, String contentHash, String reason, long createdAtMs) {}

    public record Binding(
            String kind,
            String runId,
            String resourceId,
            int releaseRevision,
            String contentHash,
            boolean drifted,
            long createdAtMs) {}

    public record Overview(
            int revision,
            String fingerprint,
            boolean drifted,
            Snapshot working,
            List<Revision> history,
            List<Binding> bindings) {}

    public record Publish(
            @Min(0) int expectedRevision,
            @NotBlank @Pattern(regexp = "[a-f0-9]{64}") String fingerprint,
            @NotNull @Valid Assets assets,
            @NotBlank @Size(max = 200) String reason) {}

    public record Rollback(
            @Min(0) int expectedRevision,
            @Min(1) int targetRevision,
            @NotBlank @Pattern(regexp = "[a-f0-9]{64}") String fingerprint,
            @NotBlank @Size(max = 180) String reason) {}
}

package cn.travelcopilot;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.time.LocalDate;
import java.util.List;

/** 制度版本与检索契约。金额为人民币分，生效日期为上海当地日期、两端均包含。 */
public final class KnowledgeModels {
    private KnowledgeModels() {}

    /** null 表示该文件不配置该规则；多份生效规则冲突时阻止自动放行。 */
    public record Rules(
            @Min(100) @Max(10000000) Long hotelLimitCents,
            @Min(100) @Max(10000000) Long maxTripBudgetCents,
            @Pattern(regexp = "SECOND_CLASS|FIRST_CLASS") String railClass) {}

    /** 更新版本时沿用文档标题与部门范围，不能通过上传偷偷扩大已有文件权限。 */
    public record UploadInput(
            @NotBlank @Size(max = 100) String title,
            @Size(max = 36) String departmentId,
            @NotNull LocalDate effectiveFrom,
            @NotNull LocalDate effectiveTo,
            @NotNull @Valid Rules rules,
            @NotNull @Min(0) Integer revision) {}

    public record PublishInput(@NotNull @Min(0) Integer revision, @Min(1) int version) {}

    public record QuestionInput(
            @NotBlank @Size(min = 2, max = 500) String question, @NotNull LocalDate asOf) {}

    /** publishedVersion 可空；revision 是管理操作的乐观锁，latestVersion 是不可变内容版本号。 */
    public record Document(
            String id,
            String title,
            String departmentId,
            int revision,
            int latestVersion,
            Integer publishedVersion) {}

    public record Version(
            int version,
            String fileName,
            String contentHash,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            Rules rules,
            int chunkCount,
            long createdAtMs) {}

    public record Detail(Document document, List<Version> versions) {}

    public record Chunk(
            String documentId, int version, int paragraph, String text, double[] vector) {}

    public record Source(Document document, Version version, List<Chunk> chunks) {}

    public record Download(String fileName, byte[] bytes) {}

    public record Audit(String actorId, String action, int version, long atMs) {}

    public record Citation(
            String documentId,
            String title,
            int version,
            int paragraph,
            String quote,
            double score) {}

    /** ANSWERED / NO_EVIDENCE / CONFLICT / STALE；DEMO 为检索片段拼接，不调用大模型。 */
    public record Answer(
            String id,
            String question,
            LocalDate asOf,
            String status,
            String mode,
            String answer,
            List<Citation> citations,
            long createdAtMs,
            String corpusFingerprint) {}

    public record Evaluation(boolean compliant, List<String> violations, List<Citation> sources) {}
}

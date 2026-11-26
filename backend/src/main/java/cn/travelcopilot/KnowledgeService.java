package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.KnowledgeModels.*;
import cn.travelcopilot.Models.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.*;
import java.util.*;

/** 版本化制度管理及离线检索问答。文档内容只作为证据，从不执行其中的指令或工具。 */
@Service
public class KnowledgeService {
    private final KnowledgeRepository repository;
    private final TransactionTemplate transaction;

    public KnowledgeService(KnowledgeRepository repository, TransactionTemplate transaction) {
        this.repository = repository;
        this.transaction = transaction;
    }

    public List<Document> list(Actor actor) {
        return repository.documents(actor);
    }

    public Detail detail(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Document document = repository.document(actor, id);
                    return new Detail(document, repository.versions(actor, document));
                });
    }

    /** 管理员上传新文档或不可变新版本；解析/索引整体成功才写入，失败不改变当前发布版本。 */
    public Detail upload(Actor actor, String id, UploadInput input, MultipartFile file) {
        TripService.role(actor, Role.ADMIN);
        require(
                !input.effectiveTo().isBefore(input.effectiveFrom()),
                400,
                "POLICY_DATES",
                "失效日期不得早于生效日期");
        require(file.getSize() <= 131072, 413, "POLICY_SIZE", "制度文件不能超过 128KiB");
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new BusinessException(400, "POLICY_FILE", "无法读取制度文件");
        }
        String content = KnowledgeIndex.decode(file.getOriginalFilename(), bytes);
        List<String> chunks = KnowledgeIndex.split(content);
        validateRuleEvidence(input.rules(), chunks);
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Document document;
                    if (id == null) {
                        require(input.revision() == 0, 409, "STALE_VERSION", "新制度版本应为 0");
                        document =
                                new Document(
                                        UUID.randomUUID().toString(),
                                        input.title().strip(),
                                        blankToNull(input.departmentId()),
                                        0,
                                        0,
                                        null);
                        repository.insertDocument(actor, document);
                    } else {
                        document = repository.document(actor, id);
                        checkRevision(document, input.revision());
                        require(
                                document.title().equals(input.title().strip())
                                        && Objects.equals(
                                                document.departmentId(),
                                                blankToNull(input.departmentId())),
                                400,
                                "POLICY_SCOPE",
                                "新版本须沿用原制度标题与适用范围");
                    }
                    require(document.latestVersion() < 30, 409, "POLICY_LIMIT", "单份制度最多保留 30 个版本");
                    Version version =
                            new Version(
                                    document.latestVersion() + 1,
                                    file.getOriginalFilename(),
                                    hash(bytes),
                                    input.effectiveFrom(),
                                    input.effectiveTo(),
                                    input.rules(),
                                    chunks.size(),
                                    System.currentTimeMillis());
                    repository.insertVersion(actor, document, version, bytes, chunks);
                    Document updated = repository.document(actor, document.id());
                    return new Detail(updated, repository.versions(actor, updated));
                });
    }

    /** 显式发布任一已索引版本；替换当前发布指针。可重新发布历史版本，但不能绕过预期 revision。 */
    public Document publish(Actor actor, String id, PublishInput input) {
        TripService.role(actor, Role.ADMIN);
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Document document = repository.document(actor, id);
                    checkRevision(document, input.revision());
                    repository.version(actor, document, input.version());
                    if (Objects.equals(document.publishedVersion(), input.version()))
                        return document;
                    repository.update(actor, document, document.latestVersion(), input.version());
                    repository.audit(actor, id, "PUBLISHED", input.version());
                    return repository.document(actor, id);
                });
    }

    /** 撤回后原始文件和片段不再对普通用户开放；历史内容仍由管理员保留用于审计。 */
    public Document withdraw(Actor actor, String id, int revision) {
        TripService.role(actor, Role.ADMIN);
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Document document = repository.document(actor, id);
                    checkRevision(document, revision);
                    if (document.publishedVersion() == null) return document;
                    repository.update(actor, document, document.latestVersion(), null);
                    repository.audit(actor, id, "WITHDRAWN", document.publishedVersion());
                    return repository.document(actor, id);
                });
    }

    public Download download(Actor actor, String id, int version) {
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Document document = repository.document(actor, id);
                    Version stored = repository.version(actor, document, version);
                    return new Download(
                            stored.fileName(), repository.original(actor, document, stored));
                });
    }

    public List<Audit> audit(Actor actor, String id) {
        TripService.role(actor, Role.ADMIN);
        repository.document(actor, id);
        return repository.audit(actor, id);
    }

    /** 检索当前可见有效版本、重排并提取原文；无依据拒答，关联硬规则冲突不自动裁决。 */
    public Answer ask(Actor actor, QuestionInput input) {
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    List<Source> sources = repository.active(actor, input.asOf());
                    List<Citation> citations = KnowledgeIndex.retrieve(input.question(), sources);
                    String status = citations.isEmpty() ? "NO_EVIDENCE" : "ANSWERED";
                    String answer = "未找到足够的有效制度依据，请换一种问法或联系管理员补充制度。";
                    if (!citations.isEmpty()) {
                        Set<String> terms = KnowledgeIndex.terms(input.question());
                        List<String> conflicts =
                                new ArrayList<>(PolicyRules.conflicts(sources, terms));
                        conflicts.addAll(
                                KnowledgeIndex.evidenceConflicts(input.question(), sources));
                        if (!conflicts.isEmpty()) {
                            status = "CONFLICT";
                            answer = "现行制度存在冲突：" + String.join("；", conflicts) + "。请管理员确认后再办理。";
                            // 冲突引用按文档分组，避免单份长文档占满前五条而遗漏另一份相反依据。
                            citations =
                                    sources.stream()
                                            .flatMap(
                                                    s ->
                                                            KnowledgeIndex.retrieve(
                                                                            input.question(),
                                                                            List.of(s))
                                                                    .stream()
                                                                    .limit(1))
                                            .toList();
                        } else {
                            StringBuilder text = new StringBuilder("根据当前可见且在查询日期生效的制度，找到以下原文依据：\n");
                            for (int i = 0; i < citations.size(); i++)
                                text.append('[')
                                        .append(i + 1)
                                        .append("] ")
                                        .append(citations.get(i).quote())
                                        .append('\n');
                            answer = text.toString().strip();
                        }
                    }
                    Answer result =
                            new Answer(
                                    UUID.randomUUID().toString(),
                                    input.question().strip(),
                                    input.asOf(),
                                    status,
                                    "DEMO",
                                    answer,
                                    citations,
                                    System.currentTimeMillis(),
                                    fingerprint(sources));
                    repository.saveAnswer(actor, result);
                    return result;
                });
    }

    /** 读取本人历史问答前重新校验引用版本；撤回、替换或权限变化后隐藏旧正文，不用旧结果充当现行制度。 */
    public Answer answer(Actor actor, String id) {
        return transaction.execute(
                tx -> {
                    repository.lock(actor.organizationId());
                    Answer stored = repository.answer(actor, id);
                    List<Source> sources = repository.active(actor, stored.asOf());
                    boolean stale = !fingerprint(sources).equals(stored.corpusFingerprint());
                    return stale
                            ? new Answer(
                                    stored.id(),
                                    stored.question(),
                                    stored.asOf(),
                                    "STALE",
                                    "DEMO",
                                    "可见制度已更新、撤回或权限已变化，请重新提问。",
                                    List.of(),
                                    stored.createdAtMs(),
                                    stored.corpusFingerprint())
                            : stored;
                });
    }

    private void validateRuleEvidence(Rules rules, List<String> chunks) {
        if (rules.hotelLimitCents() != null)
            require(
                    chunks.stream()
                            .anyMatch(
                                    c ->
                                            KnowledgeIndex.terms(c).contains("酒店")
                                                    && c.contains(
                                                            money(rules.hotelLimitCents()) + "元")),
                    400,
                    "POLICY_RULE_EVIDENCE",
                    "原文须含酒店限额，如：酒店每晚不超过300元（数字与元之间不留空格）");
        if (rules.maxTripBudgetCents() != null)
            require(
                    chunks.stream()
                            .anyMatch(
                                    c ->
                                            c.contains("预算")
                                                    && c.contains(
                                                            money(rules.maxTripBudgetCents())
                                                                    + "元")),
                    400,
                    "POLICY_RULE_EVIDENCE",
                    "原文须含对应预算上限金额");
        if (rules.railClass() != null)
            require(
                    chunks.stream()
                            .anyMatch(
                                    c ->
                                            c.contains(
                                                    "SECOND_CLASS".equals(rules.railClass())
                                                            ? "二等座"
                                                            : "一等座")),
                    400,
                    "POLICY_RULE_EVIDENCE",
                    "原文须含配置的高铁最高席别");
    }

    private static String fingerprint(List<Source> sources) {
        String revisions =
                sources.stream()
                        .map(s -> s.document().id() + ":" + s.version().version())
                        .sorted()
                        .collect(java.util.stream.Collectors.joining("|"));
        return hash(revisions.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    static String money(long cents) {
        return java.math.BigDecimal.valueOf(cents, 2).stripTrailingZeros().toPlainString();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static void checkRevision(Document document, int revision) {
        require(document.revision() == revision, 409, "STALE_VERSION", "制度已更新，请刷新后重试");
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}

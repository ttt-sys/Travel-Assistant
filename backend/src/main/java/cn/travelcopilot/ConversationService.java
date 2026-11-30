package cn.travelcopilot;

import static cn.travelcopilot.BusinessException.require;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/** 会话→字段补丁→确定性校验→待确认草稿。模型调用在事务外；写回与确认使用行锁及版本防覆盖。 */
@Service
public class ConversationService {
    private final ConversationRepository repository;
    private final ConversationExtractor extractor;
    private final DraftPolicy policy;
    private final TripService trips;
    private final TransactionTemplate transaction;
    private final ModelBudget modelBudget;
    private final ExecutionHooks hooks;
    private final ConversationContextCache contextCache;

    public ConversationService(
            ConversationRepository repository,
            ConversationExtractor extractor,
            DraftPolicy policy,
            TripService trips,
            TransactionTemplate transaction,
            ModelBudget modelBudget,
            ExecutionHooks hooks,
            ConversationContextCache contextCache) {
        this.repository = repository;
        this.extractor = extractor;
        this.policy = policy;
        this.trips = trips;
        this.transaction = transaction;
        this.modelBudget = modelBudget;
        this.hooks = hooks;
        this.contextCache = contextCache;
    }

    public List<Summary> list(Actor actor, int page) {
        TripService.role(actor, Role.EMPLOYEE);
        require(page >= 0 && page <= 1000, 400, "INVALID_PAGE", "页码范围为0–1000");
        return repository.list(actor, page);
    }

    public Conversation create(Actor actor) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    String id = UUID.randomUUID().toString();
                    repository.insert(actor, id);
                    return repository.get(actor, id, false);
                });
    }

    public Conversation get(Actor actor, String id) {
        TripService.role(actor, Role.EMPLOYEE);
        return repository.get(actor, id, false);
    }

    /** 重发相同requestId/version/content返回当前已提交会话；重复模型调用最多只能有一份结果落库。 */
    public Conversation message(
            Actor actor, String id, MessageInput input, Consumer<String> progress) {
        Conversation original = get(actor, id);
        String hash = hash(input.version() + "\n" + input.content());
        if (repository.replayed(actor, id, input.requestId(), hash)) return get(actor, id);
        writable(original, input.version());
        progress.accept("正在提取本轮需求");
        var context = contextCache.get(actor, original);
        long startedNanos = System.nanoTime();
        String hookId = hooks.begin(actor, id, "DRAFT_EXTRACT", context);
        Extraction extraction;
        try {
            extraction =
                    modelBudget.execute(
                            actor,
                            id,
                            "DRAFT_EXTRACT",
                            limit ->
                                    extractor.extract(
                                            original,
                                            input.content(),
                                            context,
                                            limit.maxOutputTokens(),
                                            limit.assets().draftPrompt()),
                            Extraction::usage);
            hooks.finish(
                    hookId,
                    true,
                    startedNanos,
                    "DEMO".equals(extraction.mode()) ? new Usage(0L, 0L) : extraction.usage());
        } catch (RuntimeException failure) {
            hooks.finish(hookId, false, startedNanos, null);
            throw failure;
        }
        Draft draft = policy.merge(original.draft(), extraction.patch());
        progress.accept("正在校验日期、预算与草稿字段");
        var changes = policy.changes(original.draft(), draft);
        String reply = reply(draft, changes, extraction.notice());
        return transaction.execute(
                tx -> {
                    Conversation current = repository.get(actor, id, true);
                    if (repository.replayed(actor, id, input.requestId(), hash)) return current;
                    writable(current, input.version());
                    Turn turn =
                            new Turn(
                                    current.turns().size() + 1,
                                    input.requestId(),
                                    input.content(),
                                    reply,
                                    extraction.mode(),
                                    extraction.model(),
                                    extraction.usage(),
                                    changes,
                                    Instant.now());
                    repository.save(actor, current, draft, null, turn, hash);
                    return repository.get(actor, id, false);
                });
    }

    /** 手动编辑与对话共享同一草稿版本，所有变更进入历史；允许保存缺项但不允许确认缺项。 */
    public Conversation edit(Actor actor, String id, DraftInput input) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Conversation current = repository.get(actor, id, true);
                    writable(current, input.version());
                    var changes = policy.changes(current.draft(), input.draft());
                    Turn turn =
                            new Turn(
                                    current.turns().size() + 1,
                                    UUID.randomUUID().toString(),
                                    "手动编辑草稿",
                                    reply(input.draft(), changes, ""),
                                    "MANUAL",
                                    null,
                                    null,
                                    changes,
                                    Instant.now());
                    repository.save(
                            actor,
                            current,
                            input.draft(),
                            null,
                            turn,
                            hash("manual:" + turn.requestId()));
                    return repository.get(actor, id, false);
                });
    }

    /** 本人确认当前版本后原子创建DRAFT申请并关联；重复确认返回同一申请，不自动规划/提交/审批。 */
    public Trip confirm(Actor actor, String id, int version) {
        TripService.role(actor, Role.EMPLOYEE);
        return transaction.execute(
                tx -> {
                    Conversation current = repository.get(actor, id, true);
                    if (current.tripId() != null) return trips.get(actor, current.tripId());
                    require(
                            current.version() == version,
                            409,
                            "STALE_VERSION",
                            "草稿已更新，请查看最新摘要后再确认");
                    Trip trip = trips.create(actor, policy.confirmedInput(current.draft()));
                    repository.save(actor, current, current.draft(), trip.id, null, null);
                    return trip;
                });
    }

    private void writable(Conversation conversation, int version) {
        require(
                conversation.tripId() == null,
                409,
                "CONVERSATION_CONFIRMED",
                "本对话已生成申请，请前往申请详情修改或新建对话");
        require(conversation.version() == version, 409, "STALE_VERSION", "对话已更新，请刷新后重试");
        require(conversation.turns().size() < 40, 409, "HISTORY_LIMIT", "本对话已达到40轮上限，请确认草稿或新建对话");
    }

    private String reply(Draft draft, List<Change> changes, String notice) {
        var issues = policy.issues(draft);
        String summary =
                changes.isEmpty()
                        ? "本轮没有修改草稿。"
                        : "已更新："
                                + String.join("、", changes.stream().map(Change::label).toList())
                                + "。";
        String next =
                issues.isEmpty()
                        ? "信息已齐全，请核对草稿。确认生成申请后，仍需规划方案并提交经理审批。"
                        : "还需要确认：\n"
                                + String.join("\n", issues.stream().map(Issue::message).toList());
        return summary + "\n" + (notice == null || notice.isBlank() ? "" : notice + "\n") + next;
    }

    private String hash(String content) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}

package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.travelcopilot.Models.*;
import cn.travelcopilot.ReleaseModels.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 使用真实事务验证发布、跨组织权限、模型冻结与回滚；不访问外部模型。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:release;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.coordination.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.analysis.worker-enabled=false",
            "travel.a2a.worker-enabled=false"
        })
@AutoConfigureMockMvc
class ReleaseWorkflowTest {
    @Autowired ReleaseService releases;
    @Autowired RuntimeGovernance runtime;
    @Autowired CapabilityGovernance capabilities;
    @Autowired KnowledgeService knowledge;
    @Autowired RuntimeMetrics metrics;
    @Autowired ModelBudget budget;
    @Autowired AuthService auth;
    @Autowired TripService trips;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @Autowired MockMvc mvc;
    Actor admin, employee, outsider;
    int baseline;

    String token(String name, String org) {
        return "Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token");
    }

    @BeforeEach
    void setup() {
        admin = auth.actor(token("admin_b", "partner"));
        employee = auth.actor(token("employee_b", "partner"));
        outsider = auth.actor(token("admin", "demo"));
        baseline = publish(releases.overview(admin).working().assets()).revision();
    }

    @AfterEach
    void restore() {
        var current = releases.overview(admin);
        releases.rollback(
                admin,
                new Rollback(current.revision(), baseline, current.fingerprint(), "恢复测试前配置"));
    }

    Revision publish(Assets assets) {
        var current = releases.overview(admin);
        return releases.publish(
                admin, new Publish(current.revision(), current.fingerprint(), assets, "验证统一配置发布"));
    }

    Assets changed(String suffix) {
        var old = releases.overview(admin).working().assets();
        var skills = new TreeMap<>(old.skills());
        skills.put("rail", old.skills().get("rail") + "\n" + suffix);
        return new Assets(
                old.draftPrompt() + "\n" + suffix, old.rankingPrompt() + "\n" + suffix, skills);
    }

    @Test
    void rollbackRestoresAllModulesWithoutRewritingFrozenBindings() {
        var original = releases.release(admin, baseline);
        String resource = UUID.randomUUID().toString();
        budget.execute(employee, resource, "DRAFT", context -> context.assets(), ignored -> null);
        String frozen =
                jdbc.queryForObject(
                        "SELECT content_hash FROM release_binding WHERE resource_id=?",
                        String.class,
                        resource);
        var setting =
                capabilities.settings(admin).stream()
                        .filter(s -> s.id().equals("skill.rail"))
                        .findFirst()
                        .orElseThrow();
        capabilities.update(
                admin,
                setting.id(),
                new CapabilityGovernance.SettingInput(!setting.enabled(), setting.revision()));
        var limits = original.limits();
        runtime.update(
                admin,
                new RuntimeModels.Update(
                        runtime.current(admin).revision(),
                        new RuntimeModels.Config(
                                limits.planning(),
                                limits.coordination(),
                                limits.analysis(),
                                limits.remoteExpense(),
                                limits.dailyBudgetCents() + 1,
                                limits.pricedModel(),
                                limits.inputCentsPerMillion(),
                                limits.outputCentsPerMillion(),
                                limits.maxOutputTokens()),
                        "测试预算变更"));
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var detail =
                knowledge.upload(
                        admin,
                        null,
                        new KnowledgeModels.UploadInput(
                                "发布包测试制度",
                                null,
                                today,
                                today.plusDays(10),
                                new KnowledgeModels.Rules(30000L, null, null),
                                0),
                        new MockMultipartFile(
                                "file",
                                "release.txt",
                                "text/plain",
                                "住宿每晚不超过300元。".getBytes(StandardCharsets.UTF_8)));
        knowledge.publish(
                admin,
                detail.document().id(),
                new KnowledgeModels.PublishInput(detail.document().revision(), 1));
        var edited = changed("发布用例 " + UUID.randomUUID());
        publish(edited);
        assertThat(capabilities.instructions(admin, "rail")).isEqualTo(edited.skills().get("rail"));
        var current = releases.overview(admin);
        var rolled =
                releases.rollback(
                        admin,
                        new Rollback(
                                current.revision(), baseline, current.fingerprint(), "恢复所有模块"));
        assertThat(rolled.revision()).isEqualTo(current.revision() + 1);
        assertThat(releases.overview(admin).working()).isEqualTo(original);
        assertThat(releases.overview(admin).drifted()).isFalse();
        assertThat(runtime.current(admin).config()).isEqualTo(limits);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT published_version FROM policy_document WHERE id=?",
                                Integer.class,
                                detail.document().id()))
                .isNull();
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM policy_version WHERE document_id=?",
                                Integer.class,
                                detail.document().id()))
                .isEqualTo(1);
        assertThat(releases.manifest(admin, frozen)).isEqualTo(original);
    }

    @Test
    void rollbackChecksPolicyIntegrityAtomicallyAndRestoresOlderVersion() {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        var input =
                new KnowledgeModels.UploadInput(
                        "制度回滚完整性",
                        null,
                        date,
                        date.plusDays(10),
                        new KnowledgeModels.Rules(30000L, null, null),
                        0);
        var first =
                knowledge.upload(
                        admin,
                        null,
                        input,
                        new MockMultipartFile(
                                "file",
                                "policy.txt",
                                "text/plain",
                                "酒店每晚300元。".getBytes(StandardCharsets.UTF_8)));
        var document =
                knowledge.publish(
                        admin,
                        first.document().id(),
                        new KnowledgeModels.PublishInput(first.document().revision(), 1));
        var target = publish(releases.assets(admin));
        var second =
                knowledge.upload(
                        admin,
                        document.id(),
                        new KnowledgeModels.UploadInput(
                                document.title(),
                                null,
                                date,
                                date.plusDays(10),
                                new KnowledgeModels.Rules(40000L, null, null),
                                document.revision()),
                        new MockMultipartFile(
                                "file",
                                "policy.txt",
                                "text/plain",
                                "酒店每晚400元。".getBytes(StandardCharsets.UTF_8)));
        knowledge.publish(
                admin,
                document.id(),
                new KnowledgeModels.PublishInput(second.document().revision(), 2));
        var state = releases.overview(admin);
        String hash =
                jdbc.queryForObject(
                        "SELECT content_hash FROM policy_version WHERE document_id=? AND"
                                + " version_no=1",
                        String.class,
                        document.id());
        try {
            jdbc.update(
                    "UPDATE policy_version SET content_hash=? WHERE document_id=? AND version_no=1",
                    "0".repeat(64),
                    document.id());
            assertThatThrownBy(
                            () ->
                                    releases.rollback(
                                            admin,
                                            new Rollback(
                                                    state.revision(),
                                                    target.revision(),
                                                    state.fingerprint(),
                                                    "损坏的目标不能恢复")))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            e -> assertThat(e.code).isEqualTo("RELEASE_INCOMPATIBLE"));
            assertThat(releases.overview(admin).revision()).isEqualTo(state.revision());
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT published_version FROM policy_document WHERE id=?",
                                    Integer.class,
                                    document.id()))
                    .isEqualTo(2);
        } finally {
            jdbc.update(
                    "UPDATE policy_version SET content_hash=? WHERE document_id=? AND version_no=1",
                    hash,
                    document.id());
        }
        releases.rollback(
                admin,
                new Rollback(state.revision(), target.revision(), state.fingerprint(), "原文完整后恢复"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT published_version FROM policy_document WHERE id=?",
                                Integer.class,
                                document.id()))
                .isEqualTo(1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT latest_version FROM policy_document WHERE id=?",
                                Integer.class,
                                document.id()))
                .isEqualTo(2);
    }

    @Test
    void staleModuleFingerprintRejectsPublishWithoutPartialChanges() {
        var prior = releases.overview(admin);
        var setting = capabilities.settings(admin).getFirst();
        capabilities.update(
                admin,
                setting.id(),
                new CapabilityGovernance.SettingInput(!setting.enabled(), setting.revision()));
        assertThatThrownBy(
                        () ->
                                releases.publish(
                                        admin,
                                        new Publish(
                                                prior.revision(),
                                                prior.fingerprint(),
                                                changed("不会发布"),
                                                "旧指纹")))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.code).isEqualTo("RELEASE_CHANGED"));
        assertThat(releases.overview(admin).revision()).isEqualTo(prior.revision());
        assertThat(releases.overview(admin).drifted()).isTrue();
    }

    @Test
    void concurrentPublishUsesCompareAndSet() throws Exception {
        var prior = releases.overview(admin);
        var input = new Publish(prior.revision(), prior.fingerprint(), changed("并发"), "并发发布");
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<String> call =
                    () -> {
                        start.await();
                        try {
                            releases.publish(admin, input);
                            return "OK";
                        } catch (BusinessException failure) {
                            return failure.code;
                        }
                    };
            var a = executor.submit(call);
            var b = executor.submit(call);
            start.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("OK", "RELEASE_CHANGED");
        }
    }

    @Test
    void concurrentBindingsDeduplicateManifestWithoutLosingExecutions() throws Exception {
        var start = new CountDownLatch(1);
        var ids = List.of(UUID.randomUUID().toString(), UUID.randomUUID().toString());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var futures =
                    ids.stream()
                            .map(
                                    id ->
                                            executor.submit(
                                                    () -> {
                                                        start.await();
                                                        transaction.executeWithoutResult(
                                                                tx ->
                                                                        releases.bind(
                                                                                employee,
                                                                                "PLANNING",
                                                                                id,
                                                                                id,
                                                                                runtime.current(
                                                                                                admin)
                                                                                        .config()));
                                                        return id;
                                                    }))
                            .toList();
            start.countDown();
            for (var future : futures) future.get(15, TimeUnit.SECONDS);
        }
        var hashes =
                jdbc.queryForList(
                        "SELECT content_hash FROM release_binding WHERE run_id IN (?,?)",
                        String.class,
                        ids.get(0),
                        ids.get(1));
        assertThat(hashes).hasSize(2);
        assertThat(new HashSet<>(hashes)).hasSize(1);
    }

    @Test
    void modelContextKeepsReservedPromptAcrossLaterPublication() {
        Assets original = releases.assets(admin);
        String resource = UUID.randomUUID().toString();
        Assets actual =
                budget.execute(
                        employee,
                        resource,
                        "DRAFT",
                        context -> {
                            publish(changed("后续版本"));
                            return context.assets();
                        },
                        ignored -> null);
        assertThat(actual).isEqualTo(original);
        String hash =
                jdbc.queryForObject(
                        "SELECT content_hash FROM release_binding WHERE resource_id=?",
                        String.class,
                        resource);
        assertThat(releases.manifest(admin, hash).assets()).isEqualTo(original);
        assertThat(releases.assets(admin)).isNotEqualTo(original);
    }

    @Test
    void administratorBoundaryAndOrganizationIsolation() throws Exception {
        var unique = publish(changed(UUID.randomUUID().toString()));
        mvc.perform(get("/api/runtime/releases")).andExpect(status().isUnauthorized());
        mvc.perform(
                        get("/api/runtime/releases")
                                .header("Authorization", token("employee_b", "partner")))
                .andExpect(status().isForbidden());
        mvc.perform(
                        get("/api/runtime/metrics")
                                .header("Authorization", token("employee_b", "partner")))
                .andExpect(status().isForbidden());
        mvc.perform(
                        get("/api/runtime/manifests/" + unique.contentHash())
                                .header("Authorization", token("admin", "demo")))
                .andExpect(status().isNotFound());
        assertThatThrownBy(() -> releases.manifest(outsider, unique.contentHash()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void missingTemplateVariableIsRejectedBeforePublication() {
        var original = releases.assets(admin);
        assertThatThrownBy(
                        () ->
                                publish(
                                        new Assets(
                                                "缺少模板变量",
                                                original.rankingPrompt(),
                                                original.skills())))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.code).isEqualTo("PROMPT_TEMPLATE"));
        assertThat(releases.overview(admin).revision()).isEqualTo(baseline);
    }

    @Test
    void fullMetricsCrossBatchBoundaryAndPreserveUnknownTimestamps() {
        var before =
                metrics.overview(admin).tasks().stream()
                        .filter(t -> t.kind().equals("ANALYSIS"))
                        .findFirst()
                        .orElseThrow();
        var outside = metrics.overview(outsider).tasks();
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(8);
        Trip trip =
                trips.create(
                        employee,
                        new TripInput("杭州", "上海", date, date.plusDays(1), "统计边界验证", 200000, ""));
        try {
            transaction.executeWithoutResult(
                    tx -> {
                        for (int index = 0; index < 205; index++) {
                            jdbc.update(
                                    "INSERT INTO"
                                        + " analysis_task(id,organization_id,owner_id,trip_id,request_id,trip_version,kind,status,attempt,input_json,created_at_ms,updated_at_ms,lease_until_ms,expires_at_ms,first_started_at_ms)"
                                        + " VALUES(?,?,?,?,?,?,'COST_SUMMARY','SUCCEEDED',1,'{}',1000,1500,0,9999999999999,?)",
                                    UUID.randomUUID().toString(),
                                    admin.organizationId(),
                                    employee.id(),
                                    trip.id,
                                    UUID.randomUUID().toString(),
                                    trip.version,
                                    index == 204 ? null : 1200L);
                        }
                    });
            var after =
                    metrics.overview(admin).tasks().stream()
                            .filter(t -> t.kind().equals("ANALYSIS"))
                            .findFirst()
                            .orElseThrow();
            assertThat(after.total()).isEqualTo(before.total() + 205);
            assertThat(after.queueWait().samples()).isEqualTo(before.queueWait().samples() + 204);
            assertThat(after.queueWait().unknown()).isEqualTo(before.queueWait().unknown() + 1);
            assertThat(after.lifecycle().samples()).isEqualTo(before.lifecycle().samples() + 205);
            assertThat(metrics.overview(outsider).tasks()).isEqualTo(outside);
        } finally {
            jdbc.update("DELETE FROM analysis_task WHERE trip_id=?", trip.id);
        }
    }
}

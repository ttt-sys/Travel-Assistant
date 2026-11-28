package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.ConversationModels.*;
import cn.travelcopilot.Models.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 偏好删除/应用、版本竞争、上下文保真及调用记录的真实持久化验证。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:memory;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false",
            "travel.coordination.worker-enabled=false"
        })
@AutoConfigureMockMvc
class MemoryWorkflowTest {
    @Autowired TravelMemory memory;
    @Autowired MemoryApplication application;
    @Autowired ConversationService conversations;
    @Autowired ExecutionHooks hooks;
    @Autowired AuthService auth;
    @Autowired MockMvc mvc;
    Actor employee;

    @BeforeEach
    void setup() {
        employee = actor("employee", "demo");
    }

    Actor actor(String name, String org) {
        return auth.actor("Bearer " + auth.login(new Login(name, "Travel@2026", org)).get("token"));
    }

    TravelMemory.Preference save(DeparturePeriod period) {
        return memory.save(
                employee,
                new TravelMemory.SaveInput(
                        memory.get(employee).version(),
                        true,
                        period,
                        PricePreference.LOWEST,
                        30000L));
    }

    @Test
    void preferencesRequireExplicitConfirmation() {
        assertThatThrownBy(
                        () ->
                                memory.save(
                                        employee,
                                        new TravelMemory.SaveInput(0, false, null, null, null)))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void memoryIsIsolatedByOwnerAndOrganization() {
        var colleague = actor("colleague", "demo");
        var partner = actor("employee_b", "partner");
        var beforeColleague = memory.get(colleague);
        var beforePartner = memory.get(partner);
        save(DeparturePeriod.MORNING);
        assertThat(memory.get(colleague)).isEqualTo(beforeColleague);
        assertThat(memory.get(partner)).isEqualTo(beforePartner);
        assertThatThrownBy(() -> memory.get(actor("manager", "demo")))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void deletionPreventsReuseAndStalePageResurrection() {
        var saved = save(DeparturePeriod.MORNING);
        var deleted =
                memory.save(
                        employee,
                        new TravelMemory.SaveInput(saved.version(), true, null, null, null));
        assertThat(deleted.departurePeriod()).isNull();
        assertThat(deleted.version()).isGreaterThan(saved.version());
        assertThatThrownBy(
                        () ->
                                memory.save(
                                        employee,
                                        new TravelMemory.SaveInput(
                                                saved.version(),
                                                true,
                                                DeparturePeriod.MORNING,
                                                null,
                                                null)))
                .isInstanceOf(BusinessException.class);
        var conversation = conversations.create(employee);
        assertThatThrownBy(
                        () ->
                                application.apply(
                                        employee, conversation.id(), conversation.version()))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void applyingPreferencesPreservesDatesBudgetAndRequiresVersion() {
        save(DeparturePeriod.MORNING);
        var conversation = conversations.create(employee);
        conversation =
                conversations.message(
                        employee,
                        conversation.id(),
                        new MessageInput(
                                conversation.version(),
                                UUID.randomUUID().toString(),
                                "明天从杭州到上海，出差三天，参加客户验收，预算2000元"),
                        ignored -> {});
        var result = application.apply(employee, conversation.id(), conversation.version());
        assertThat(result.draft().startDate()).isEqualTo(conversation.draft().startDate());
        assertThat(result.draft().budgetCents()).isEqualTo(200000);
        assertThat(result.draft().departurePeriod()).isEqualTo(DeparturePeriod.MORNING);
        assertThat(result.tripId()).isNull();
        String id = conversation.id();
        int version = conversation.version();
        assertThatThrownBy(() -> application.apply(employee, id, version))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void crossUserApplyDoesNotModifyDraft() {
        save(DeparturePeriod.MORNING);
        var other = conversations.create(actor("colleague", "demo"));
        assertThatThrownBy(() -> application.apply(employee, other.id(), 0))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void concurrentUpdatesHaveOnlyOneWinner() throws Exception {
        int version = save(DeparturePeriod.ANY).version();
        var gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Boolean> update =
                    () -> {
                        gate.await();
                        try {
                            memory.save(
                                    employee,
                                    new TravelMemory.SaveInput(
                                            version, true, DeparturePeriod.AFTERNOON, null, null));
                            return true;
                        } catch (BusinessException conflict) {
                            assertThat(conflict.status).isEqualTo(409);
                            return false;
                        }
                    };
            var first = executor.submit(update);
            var second = executor.submit(update);
            gate.countDown();
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void contextKeepsWholePairsWithinBudgetAndDoesNotRewriteFacts() {
        var conversation = longConversation();
        var original = conversation.draft();
        var window = ConversationContext.build(conversation);
        assertThat(window.retainedChars()).isLessThanOrEqualTo(6000);
        assertThat(window.omittedTurns()).isGreaterThan(0);
        assertThat(window.turns())
                .allMatch(
                        turn -> turn.userContent().length() == 2000 && turn.reply().equals("已记录"));
        assertThat(conversation.draft()).isEqualTo(original);
        assertThat(window.summary()).doesNotContain("自动批准");
    }

    @Test
    void cacheIsVersionedScopedAndExpires() {
        var clock = new MutableClock();
        var cache = new ContextCache(clock);
        var conversation = longConversation();
        var first = cache.get(employee, conversation);
        assertThat(cache.get(employee, conversation)).isSameAs(first);
        assertThat(cache.get(actor("employee_b", "partner"), conversation)).isNotSameAs(first);
        var changed =
                new Conversation(
                        conversation.id(),
                        2,
                        conversation.draft(),
                        null,
                        Instant.EPOCH,
                        Instant.EPOCH,
                        conversation.turns(),
                        List.of(),
                        false);
        assertThat(cache.get(employee, changed)).isNotSameAs(first);
        clock.now = 30001;
        assertThat(cache.get(employee, conversation)).isNotSameAs(first);
    }

    @Test
    void hooksPersistMetadataAndDoNotLeakAcrossUsers() {
        var colleague = actor("colleague", "demo");
        var before = hooks.list(colleague);
        var conversation = conversations.create(employee);
        conversations.message(
                employee,
                conversation.id(),
                new MessageInput(0, UUID.randomUUID().toString(), "上午出发"),
                ignored -> {});
        var record =
                hooks.list(employee).stream()
                        .filter(row -> row.resourceId().equals(conversation.id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(record.status()).isEqualTo("SUCCEEDED");
        assertThat(record.promptTokens()).isZero();
        assertThat(record.elapsedMs()).isGreaterThanOrEqualTo(0);
        assertThat(hooks.list(colleague)).isEqualTo(before);
    }

    @Test
    void memoryHttpRejectsAnonymousAndForgedOwner() throws Exception {
        assertThat(mvc.perform(get("/api/memory")).andReturn().getResponse().getStatus())
                .isEqualTo(401);
        String token =
                "Bearer " + auth.login(new Login("employee", "Travel@2026", "demo")).get("token");
        assertThat(
                        mvc.perform(
                                        put("/api/memory")
                                                .header("Authorization", token)
                                                .contentType("application/json")
                                                .content(
                                                        "{\"version\":0,\"confirmed\":true,\"ownerId\":\"other\"}"))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(400);
    }

    Conversation longConversation() {
        List<Turn> turns = new ArrayList<>();
        for (int index = 0; index < 20; index++)
            turns.add(
                    new Turn(
                            index + 1,
                            UUID.randomUUID().toString(),
                            "需".repeat(2000),
                            "已记录",
                            "DEMO",
                            null,
                            null,
                            List.of(),
                            Instant.EPOCH));
        return new Conversation(
                "context-test",
                1,
                new Draft(
                        "杭州",
                        "上海",
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 1, 3),
                        "验收",
                        200000L,
                        null,
                        null,
                        DeparturePeriod.ANY,
                        PricePreference.BALANCED),
                null,
                Instant.EPOCH,
                Instant.EPOCH,
                turns,
                List.of(),
                true);
    }

    static class MutableClock extends Clock {
        long now;

        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        public Clock withZone(ZoneId zone) {
            return this;
        }

        public Instant instant() {
            return Instant.ofEpochMilli(now);
        }
    }
}

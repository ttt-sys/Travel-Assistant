package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;

import cn.travelcopilot.ConversationModels.*;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import jakarta.validation.Validation;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.*;

/** 固定上海业务日期，覆盖10组完整需求、5组缺项/冲突以及多轮补丁与精度边界。 */
class DraftExtractionTest {

    final com.fasterxml.jackson.databind.ObjectMapper json =
            JsonMapper.builder()
                    .addModule(new JavaTimeModule())
                    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                    .build();
    final jakarta.validation.ValidatorFactory validators =
            Validation.buildDefaultValidatorFactory();
    final DraftPolicy policy =
            new DraftPolicy(
                    json,
                    validators.getValidator(),
                    Clock.fixed(Instant.parse("2026-11-25T02:00:00Z"), ZoneId.of("Asia/Shanghai")));
    final DemoDraftExtractor extractor = new DemoDraftExtractor(json, policy);

    @AfterEach
    void close() {
        validators.close();
    }

    Draft parse(String text) {
        return policy.merge(Draft.empty(), extractor.extract(Draft.empty(), text).patch());
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "明天从杭州到上海，出差三天，参加客户项目验收，预算2000元|杭州|上海|2026-11-26|2026-11-28|200000",
                "后天从上海到北京，共2天，拜访北京客户，预算3000元|上海|北京|2026-11-27|2026-11-28|300000",
                "2026-12-01至2026-12-03，从北京去深圳，事由：项目现场培训，预算5000元|北京|深圳|2026-12-01|2026-12-03|500000",
                "12月2日到12月5日，从广州去成都，参加年度技术会议，预算1万元|广州|成都|2026-12-02|2026-12-05|1000000",
                "下周一从南京到杭州，出差一天，开展项目调研，预算1000元|南京|杭州|2026-11-30|2026-11-30|100000",
                "今天从深圳去广州，共1天，进行业务培训，预算888.88元|深圳|广州|2026-11-25|2026-11-25|88888",
                "12月10日从成都到上海，待4天，洽谈合作方案，预算4千元|成都|上海|2026-12-10|2026-12-13|400000",
                "下周三从杭州去北京，共三天，参加技术交流会议，预算2500元，上午出发|杭州|北京|2026-12-02|2026-12-04|250000",
                "2027-01-01至2027-01-03，上海到南京，事由：客户验收交付，预算1500元，更便宜一点|上海|南京|2027-01-01|2027-01-03|150000",
                "明天从广州去杭州，出差2天，参加产品发布会议，预算2200元，会议地点在西湖会议中心|广州|杭州|2026-11-26|2026-11-27|220000"
            })
    void extractsCompleteRequests(
            String text, String origin, String destination, String start, String end, long cents) {
        Draft draft = parse(text);
        assertThat(policy.issues(draft)).isEmpty();
        assertThat(draft.origin()).isEqualTo(origin);
        assertThat(draft.destination()).isEqualTo(destination);
        assertThat(draft.startDate()).isEqualTo(LocalDate.parse(start));
        assertThat(draft.endDate()).isEqualTo(LocalDate.parse(end));
        assertThat(draft.budgetCents()).isEqualTo(cents);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "明天去上海，出差三天，参加客户验收会议，预算2000元|origin",
                "明天从杭州去上海，参加客户验收会议，预算2000元|endDate",
                "明天从杭州去上海，出差三天，参加客户验收会议|budgetCents",
                "2026-12-03至2026-12-01，从杭州去上海，参加客户验收会议，预算2000元|endDate",
                "明天从杭州去杭州，出差三天，参加客户验收会议，预算2000元|destination"
            })
    void asksForMissingOrConflictingInformation(String text, String field) {
        Draft draft = parse(text);
        assertThat(policy.issues(draft)).extracting(Issue::field).contains(field);
        assertThatThrownBy(() -> policy.confirmedInput(draft))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void multiTurnPreservesFieldsAndChangesRealConstraints() {
        Draft first = parse("明天从杭州去上海，出差三天，参加客户验收会议，预算2000元");
        Draft changed =
                policy.merge(
                        first,
                        extractor.extract(first, "预算改为1500元，更便宜一点，上午出发，会议地点在虹桥会议中心").patch());
        assertThat(changed.startDate()).isEqualTo(first.startDate());
        assertThat(changed.purpose()).isEqualTo(first.purpose());
        assertThat(changed.budgetCents()).isEqualTo(150000);
        assertThat(changed.pricePreference()).isEqualTo(PricePreference.LOWEST);
        assertThat(changed.departurePeriod()).isEqualTo(DeparturePeriod.MORNING);
        assertThat(changed.meetingLocation()).isEqualTo("虹桥会议中心");
        Draft moved =
                policy.merge(
                        changed, extractor.extract(changed, "目的地改为北京，返程改为2026-11-29，下午出发").patch());
        assertThat(moved.purpose()).isEqualTo(first.purpose());
        assertThat(moved.destination()).isEqualTo("北京");
        assertThat(moved.endDate()).isEqualTo(LocalDate.of(2026, 11, 29));
        assertThat(moved.departurePeriod()).isEqualTo(DeparturePeriod.AFTERNOON);
    }

    @Test
    void conflictingDurationRequiresExplicitReturnDate() {
        Draft conflict = parse("下周三从杭州去上海出差两天，参加客户验收会议，预算2000元，周五晚上回来");
        assertThat(conflict.startDate()).isEqualTo(LocalDate.of(2026, 12, 2));
        assertThat(conflict.endDate()).isNull();
        assertThat(policy.issues(conflict)).extracting(Issue::field).contains("endDate");
        Draft corrected = policy.merge(conflict, extractor.extract(conflict, "周五返程").patch());
        assertThat(corrected.endDate()).isEqualTo(LocalDate.of(2026, 12, 4));
        assertThat(policy.issues(corrected)).isEmpty();
    }

    @Test
    void invalidDateAndFractionCannotSilentlyRoundOrDefault() {
        assertThatThrownBy(() -> parse("2026-02-30从杭州去上海")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> parse("预算100.001元")).isInstanceOf(BusinessException.class);
        assertThat(policy.issues(parse("预算-3元"))).extracting(Issue::field).contains("budgetCents");
    }

    @Test
    void unknownAndMaliciousFieldsCannotEnterDraft() throws Exception {
        for (String patch :
                new String[] {
                    "{\"ownerId\":\"other\"}",
                    "{\"budgetCents\":\"100\"}",
                    "{\"startDate\":\"tomorrow\"}",
                    "{\"departurePeriod\":\"NIGHT\"}"
                })
            assertThatThrownBy(
                            () ->
                                    policy.merge(
                                            Draft.empty(),
                                            (com.fasterxml.jackson.databind.node.ObjectNode)
                                                    json.readTree(patch)))
                    .isInstanceOf(BusinessException.class);
    }

    @Test
    void sameDayAndCrossYearAndExplicitClearingArePreserved() {
        Draft draft = parse("2026-12-31至2027-01-02，从杭州到上海，参加客户验收会议，预算2000元");
        assertThat(policy.issues(draft)).isEmpty();
        Draft emptyBudget = policy.merge(draft, extractor.extract(draft, "清空预算").patch());
        assertThat(emptyBudget.budgetCents()).isNull();
        assertThat(emptyBudget.destination()).isEqualTo("上海");
    }
}

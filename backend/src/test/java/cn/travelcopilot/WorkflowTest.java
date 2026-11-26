package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

/** HTTP 级集成验证，使用独立内存库，不改动演示数据。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:workflow;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO"
        })
@AutoConfigureMockMvc
class WorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    String employee, manager, finance, colleague;

    @BeforeEach
    void accounts() throws Exception {
        employee = login("employee");
        manager = login("manager");
        finance = login("finance");
        colleague = login("colleague");
    }

    private String login(String username) throws Exception {
        return send(
                        post("/api/auth/login"),
                        null,
                        Map.of("username", username, "password", "Travel@2026"),
                        200)
                .path("token")
                .asText();
    }

    private JsonNode send(
            MockHttpServletRequestBuilder request, String token, Object body, int expected)
            throws Exception {
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null)
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        var response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus())
                .withFailMessage("HTTP %s: %s", response.getStatus(), response.getContentAsString())
                .isEqualTo(expected);
        return json.readTree(response.getContentAsByteArray());
    }

    private Map<String, Object> input(long budget) {
        return Map.of(
                "origin",
                "杭州",
                "destination",
                "上海",
                "startDate",
                LocalDate.now().plusDays(3).toString(),
                "endDate",
                LocalDate.now().plusDays(5).toString(),
                "purpose",
                "客户项目验收与交付沟通",
                "budgetCents",
                budget,
                "preferences",
                "住宿经济优先");
    }

    private JsonNode create() throws Exception {
        return send(post("/api/trips"), employee, input(200000), 201);
    }

    private String path(JsonNode trip, String action) {
        return "/api/trips/" + trip.path("id").asText() + action;
    }

    private Map<String, Object> version(JsonNode trip) {
        return Map.of("version", trip.path("version").asInt());
    }

    private JsonNode planned() throws Exception {
        JsonNode trip = create();
        trip = send(post(path(trip, "/plan")), employee, version(trip), 200);
        assertThat(trip.path("planning").path("mode").asText()).isEqualTo("DEMO");
        assertThat(trip.path("plans").size()).isEqualTo(2);
        return send(
                post(path(trip, "/select")),
                employee,
                Map.of("version", trip.path("version").asInt(), "planId", "plan-0"),
                200);
    }

    private JsonNode approved() throws Exception {
        JsonNode trip = planned();
        trip = send(post(path(trip, "/submit")), employee, version(trip), 200);
        return send(
                post(path(trip, "/approval")),
                manager,
                Map.of(
                        "version",
                        trip.path("version").asInt(),
                        "approved",
                        true,
                        "note",
                        "事由明确，预算合理"),
                200);
    }

    private JsonNode booked() throws Exception {
        JsonNode trip = approved();
        return send(
                post(path(trip, "/booking")),
                employee,
                Map.of("version", trip.path("version").asInt(), "mode", "NORMAL"),
                200);
    }

    private Map<String, Object> expense(JsonNode trip, String receipt, long amount) {
        return Map.of(
                "version",
                trip.path("version").asInt(),
                "items",
                List.of(
                        Map.of(
                                "category",
                                "TRANSPORT",
                                "date",
                                trip.path("request").path("startDate").asText(),
                                "receiptNo",
                                receipt,
                                "amountCents",
                                amount,
                                "description",
                                "往返高铁费用")));
    }

    @Test
    void fullWorkflowCompletesWithAuditAndServerAmounts() throws Exception {
        JsonNode trip = booked();
        assertThat(trip.path("booking").path("amountCents").asLong()).isEqualTo(81600);
        trip =
                send(
                        post(path(trip, "/expense")),
                        employee,
                        expense(trip, UUID.randomUUID().toString(), 24000),
                        200);
        trip =
                send(
                        post(path(trip, "/expense/review")),
                        finance,
                        Map.of(
                                "version",
                                trip.path("version").asInt(),
                                "approved",
                                true,
                                "note",
                                "票据与费用核对一致"),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(trip.path("events").size()).isEqualTo(8);
        assertThat(trip.path("expense").path("totalCents").asLong()).isEqualTo(24000);
    }

    @Test
    void unauthorizedAndCrossOwnerAccessAreRejected() throws Exception {
        JsonNode trip = create();
        send(get(path(trip, "")), null, null, 401);
        send(get(path(trip, "")), colleague, null, 404);
        send(post(path(trip, "/plan")), colleague, version(trip), 404);
        send(
                post(path(trip, "/approval")),
                employee,
                Map.of("version", 0, "approved", true, "note", "尝试越权"),
                403);
        send(post("/api/trips"), manager, input(200000), 403);
        assertThat(send(get("/api/trips"), colleague, null, 200)).isEmpty();
    }

    @Test
    void workflowCannotSkipApprovalOrPlanning() throws Exception {
        JsonNode trip = create();
        send(post(path(trip, "/submit")), employee, version(trip), 422);
        send(post(path(trip, "/booking")), employee, Map.of("version", 0, "mode", "NORMAL"), 409);
        send(post(path(trip, "/expense")), employee, expense(trip, "skip", 100), 409);
    }

    @Test
    void planOverBudgetCannotBeSelected() throws Exception {
        JsonNode trip = send(post("/api/trips"), employee, input(10000), 201);
        trip = send(post(path(trip, "/plan")), employee, version(trip), 200);
        assertThat(trip.path("plans").get(0).path("compliant").asBoolean()).isFalse();
        send(
                post(path(trip, "/select")),
                employee,
                Map.of("version", trip.path("version").asInt(), "planId", "plan-0"),
                422);
    }

    @Test
    void editingApprovedTripInvalidatesApprovalAndOldVersion() throws Exception {
        JsonNode trip = approved();
        int old = trip.path("version").asInt();
        JsonNode edited = send(put(path(trip, "?version=" + old)), employee, input(300000), 200);
        assertThat(edited.path("status").asText()).isEqualTo("DRAFT");
        assertThat(edited.path("approvedPlan").isNull()).isTrue();
        send(post(path(trip, "/booking")), employee, Map.of("version", old, "mode", "NORMAL"), 409);
        send(
                post(path(edited, "/booking")),
                employee,
                Map.of("version", edited.path("version").asInt(), "mode", "NORMAL"),
                409);
    }

    @Test
    void timeoutIsReconciledWithoutDuplicateSupplierOrder() throws Exception {
        JsonNode trip = approved();
        Object body =
                Map.of("version", trip.path("version").asInt(), "mode", "TIMEOUT_AFTER_SUCCESS");
        JsonNode unknown = send(post(path(trip, "/booking")), employee, body, 200);
        assertThat(unknown.path("status").asText()).isEqualTo("BOOKING_UNKNOWN");
        assertThat(send(post(path(trip, "/booking")), employee, body, 200).path("version").asInt())
                .isEqualTo(unknown.path("version").asInt());
        JsonNode confirmed = send(post(path(trip, "/booking/reconcile")), employee, null, 200);
        assertThat(confirmed.path("status").asText()).isEqualTo("BOOKED");
        assertThat(
                        send(post(path(trip, "/booking/reconcile")), employee, null, 200)
                                .path("version"))
                .isEqualTo(confirmed.path("version"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM booking_supplier_order WHERE trip_id=?",
                                Integer.class,
                                trip.path("id").asText()))
                .isEqualTo(1);
    }

    @Test
    void concurrentBookingCreatesOneOrder() throws Exception {
        JsonNode trip = approved();
        Object body = Map.of("version", trip.path("version").asInt(), "mode", "NORMAL");
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first =
                    executor.submit(() -> send(post(path(trip, "/booking")), employee, body, 200));
            var second =
                    executor.submit(() -> send(post(path(trip, "/booking")), employee, body, 200));
            assertThat(first.get().path("booking").path("orderNo"))
                    .isEqualTo(second.get().path("booking").path("orderNo"));
        }
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM booking_supplier_order WHERE trip_id=?",
                                Integer.class,
                                trip.path("id").asText()))
                .isEqualTo(1);
    }

    @Test
    void soldOutCanRetryWithoutFalseSuccess() throws Exception {
        JsonNode trip = approved();
        trip =
                send(
                        post(path(trip, "/booking")),
                        employee,
                        Map.of("version", trip.path("version").asInt(), "mode", "SOLD_OUT"),
                        200);
        assertThat(trip.path("booking").path("status").asText()).isEqualTo("FAILED");
        assertThat(trip.path("status").asText()).isEqualTo("APPROVED");
        trip =
                send(
                        post(path(trip, "/booking")),
                        employee,
                        Map.of("version", trip.path("version").asInt(), "mode", "NORMAL"),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("BOOKED");
    }

    @Test
    void expenseRejectionCanBeAmendedAndDuplicateReceiptIsAtomic() throws Exception {
        String receipt = UUID.randomUUID().toString();
        JsonNode first = booked();
        first = send(post(path(first, "/expense")), employee, expense(first, receipt, 20000), 200);
        first =
                send(
                        post(path(first, "/expense/review")),
                        finance,
                        Map.of(
                                "version",
                                first.path("version").asInt(),
                                "approved",
                                false,
                                "note",
                                "请核对金额"),
                        200);
        first = send(post(path(first, "/expense")), employee, expense(first, receipt, 24000), 200);
        assertThat(first.path("expense").path("totalCents").asLong()).isEqualTo(24000);
        JsonNode second = booked();
        send(post(path(second, "/expense")), employee, expense(second, receipt, 10000), 409);
        assertThat(send(get(path(second, "")), employee, null, 200).path("status").asText())
                .isEqualTo("BOOKED");
        send(
                post(path(second, "/expense")),
                employee,
                expense(second, UUID.randomUUID().toString(), 200001),
                422);
    }

    @Test
    void managerRejectionAllowsEditingAndResubmission() throws Exception {
        JsonNode trip = planned();
        trip = send(post(path(trip, "/submit")), employee, version(trip), 200);
        int submittedVersion = trip.path("version").asInt();
        trip =
                send(
                        post(path(trip, "/approval")),
                        manager,
                        Map.of("version", submittedVersion, "approved", false, "note", "调整预算说明"),
                        200);
        send(
                post(path(trip, "/approval")),
                manager,
                Map.of("version", submittedVersion, "approved", true, "note", "旧页面提交"),
                409);
        trip =
                send(
                        put(path(trip, "?version=" + trip.path("version").asInt())),
                        employee,
                        input(250000),
                        200);
        assertThat(trip.path("status").asText()).isEqualTo("DRAFT");
    }

    @Test
    void missingDecisionAndVersionCannotImplicitlyRejectOrMutate() throws Exception {
        JsonNode trip = planned();
        trip = send(post(path(trip, "/submit")), employee, version(trip), 200);
        send(
                post(path(trip, "/approval")),
                manager,
                Map.of("version", trip.path("version").asInt(), "note", "未传决定"),
                400);
        send(post(path(trip, "/approval")), manager, Map.of("approved", true, "note", "未传版本"), 400);
        assertThat(send(get(path(trip, "")), employee, null, 200).path("status").asText())
                .isEqualTo("SUBMITTED");
        send(get("/api/trips?page=invalid"), employee, null, 400);
    }

    @Test
    void invalidBodyAndRevokedSessionCannotMutateState() throws Exception {
        send(post("/api/trips"), employee, Map.of("role", "MANAGER"), 400);
        send(post("/api/auth/logout"), employee, null, 200);
        send(get("/api/trips"), employee, null, 401);
    }

    private String partnerLogin(String username) throws Exception {
        return send(
                        post("/api/auth/login"),
                        null,
                        Map.of(
                                "username",
                                username + "_b",
                                "password",
                                "Travel@2026",
                                "organizationCode",
                                "partner"),
                        200)
                .path("token")
                .asText();
    }

    @Test
    void crossOrganizationReadsAuditPlansAndAllWorkflowWritesAreRejected() throws Exception {
        JsonNode trip = booked();
        String otherEmployee = partnerLogin("employee");
        String otherManager = partnerLogin("manager");
        String otherFinance = partnerLogin("finance");
        for (String token : List.of(otherEmployee, otherManager, otherFinance)) {
            send(get(path(trip, "")), token, null, 404);
            send(get(path(trip, "/audit")), token, null, 404);
            send(get(path(trip, "/plans/history")), token, null, 404);
            var rows = send(get("/api/trips"), token, null, 200);
            for (JsonNode row : rows)
                assertThat(row.path("organizationId").asText()).isEqualTo("org-partner");
        }
        send(
                put(path(trip, "?version=" + trip.path("version").asInt())),
                otherEmployee,
                input(200000),
                404);
        send(post(path(trip, "/plan")), otherEmployee, version(trip), 404);
        send(
                post(path(trip, "/select")),
                otherEmployee,
                Map.of("version", trip.path("version").asInt(), "planId", "plan-0"),
                404);
        send(post(path(trip, "/submit")), otherEmployee, version(trip), 404);
        send(
                post(path(trip, "/approval")),
                otherManager,
                Map.of("version", trip.path("version").asInt(), "approved", true, "note", "跨组织审核"),
                404);
        send(
                post(path(trip, "/booking")),
                otherEmployee,
                Map.of("version", trip.path("version").asInt(), "mode", "NORMAL"),
                404);
        send(post(path(trip, "/booking/reconcile")), otherEmployee, null, 404);
        send(post(path(trip, "/expense")), otherEmployee, expense(trip, "foreign", 100), 404);
        send(
                post(path(trip, "/expense/review")),
                otherFinance,
                Map.of("version", trip.path("version").asInt(), "approved", true, "note", "跨组织财审"),
                404);
        assertThat(send(get(path(trip, "")), employee, null, 200).path("version"))
                .isEqualTo(trip.path("version"));
    }

    @Test
    void forgedIdentityCannotChangeOrganizationOrAuditActor() throws Exception {
        JsonNode trip =
                send(
                        post("/api/trips")
                                .header("X-Organization-Id", "org-partner")
                                .header("X-User-Id", "forged"),
                        employee,
                        input(200000),
                        201);
        assertThat(trip.path("organizationId").asText()).isEqualTo("org-demo");
        var body = new java.util.HashMap<>(input(200000));
        body.put("organizationId", "org-partner");
        send(post("/api/trips"), employee, body, 400);
        JsonNode me = send(get("/api/auth/me"), employee, null, 200);
        assertThat(trip.path("events").get(0).path("actorId")).isEqualTo(me.path("id"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT actor_id FROM audit_event WHERE trip_id=?",
                                String.class,
                                trip.path("id").asText()))
                .isEqualTo(me.path("id").asText());
        send(
                post("/api/auth/login"),
                null,
                Map.of(
                        "username",
                        "employee",
                        "password",
                        "Travel@2026",
                        "organizationCode",
                        "partner"),
                401);
    }

    @Test
    void managerCannotReadAnotherDepartmentButFinanceCan() throws Exception {
        JsonNode trip = create();
        String departmentId = UUID.randomUUID().toString();
        jdbc.update(
                "INSERT INTO department(id,organization_id,name) VALUES(?,?,?)",
                departmentId,
                "org-demo",
                "隔离部门-" + departmentId);
        jdbc.update(
                "UPDATE travel_application SET department_id=? WHERE id=?",
                departmentId,
                trip.path("id").asText());
        send(get(path(trip, "")), manager, null, 404);
        send(get(path(trip, "/audit")), manager, null, 404);
        send(get(path(trip, "")), finance, null, 200);
        send(get(path(trip, "")), employee, null, 200);
    }

    @Test
    void organizationAdminSeesOnlyOwnDirectoryAndHasNoApprovalPrivilege() throws Exception {
        String admin = login("admin");
        var own = send(get("/api/organization"), admin, null, 200);
        assertThat(own.path("code").asText()).isEqualTo("demo");
        for (JsonNode member : own.path("members"))
            assertThat(member.path("username").asText()).doesNotEndWith("_b");
        assertThat(own.toString()).doesNotContain("password", "token_hash");
        var other = send(get("/api/organization"), partnerLogin("admin"), null, 200);
        assertThat(other.path("code").asText()).isEqualTo("partner");
        send(get("/api/organization"), employee, null, 403);
        send(get("/api/trips"), admin, null, 403);
        JsonNode trip = create();
        send(
                post(path(trip, "/approval")),
                admin,
                Map.of("version", 0, "approved", true, "note", "管理员代审批"),
                403);
    }

    @Test
    void historicalPlansAndApprovalsSurviveEditingAndReplanning() throws Exception {
        JsonNode trip = approved();
        String id = trip.path("id").asText();
        assertThat(send(get(path(trip, "/plans/history")), employee, null, 200)).hasSize(2);
        trip =
                send(
                        put(path(trip, "?version=" + trip.path("version").asInt())),
                        employee,
                        input(300000),
                        200);
        JsonNode reloaded = send(get(path(trip, "")), employee, null, 200);
        assertThat(reloaded.path("plans")).isEmpty();
        assertThat(reloaded.path("approvedPlan").isNull()).isTrue();
        trip = send(post(path(trip, "/plan")), employee, version(trip), 200);
        assertThat(send(get(path(trip, "/plans/history")), employee, null, 200)).hasSize(4);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM approval_record WHERE trip_id=? AND"
                                    + " stage='TRAVEL'",
                                Integer.class,
                                id))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM trip WHERE id=?", Integer.class, id))
                .isZero();
    }

    @Test
    void receiptUniquenessIsOrganizationScopedAndSameOrganizationRollbackPreservesAudit()
            throws Exception {
        String receipt = UUID.randomUUID().toString();
        JsonNode first = booked();
        send(post(path(first, "/expense")), employee, expense(first, receipt, 24000), 200);
        String originalEmployee = employee, originalManager = manager, originalFinance = finance;
        employee = partnerLogin("employee");
        manager = partnerLogin("manager");
        finance = partnerLogin("finance");
        JsonNode other = booked();
        send(post(path(other, "/expense")), employee, expense(other, receipt, 24000), 200);
        employee = originalEmployee;
        manager = originalManager;
        finance = originalFinance;
        JsonNode duplicate = booked();
        send(post(path(duplicate, "/expense")), employee, expense(duplicate, receipt, 24000), 409);
        JsonNode unchanged = send(get(path(duplicate, "")), employee, null, 200);
        assertThat(unchanged.path("events")).isEqualTo(duplicate.path("events"));
        assertThat(unchanged.path("version")).isEqualTo(duplicate.path("version"));
        assertThat(
                        jdbc.queryForObject(
                                "SELECT COUNT(*) FROM expense_claim_line WHERE receipt_no=?",
                                Integer.class,
                                receipt))
                .isEqualTo(2);
    }

    @Test
    void databaseRejectsCrossOrganizationOwnerAndDepartmentReferences() {
        String employeeId =
                jdbc.queryForObject(
                        "SELECT id FROM app_user WHERE username='employee'", String.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                jdbc.update(
                                        "UPDATE app_user SET department_id='dept-partner' WHERE"
                                            + " id=?",
                                        employeeId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
}

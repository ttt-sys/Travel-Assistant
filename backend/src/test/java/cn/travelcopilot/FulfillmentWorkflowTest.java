package cn.travelcopilot;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import cn.travelcopilot.FulfillmentModels.*;
import cn.travelcopilot.Models.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** 真数据库事务验证；只替换外部供应商边界，独立进程另由 verify-fulfillment.mjs 验证。 */
@SpringBootTest(
        properties = {
            "spring.datasource.url=${TEST_DB_URL:jdbc:h2:mem:fulfillment;MODE=MySQL;DB_CLOSE_DELAY=-1}",
            "spring.datasource.username=${TEST_DB_USERNAME:sa}",
            "spring.datasource.password=${TEST_DB_PASSWORD:}",
            "travel.ai.mode=DEMO",
            "travel.agent.worker-enabled=false",
            "travel.fulfillment.worker-enabled=false"
        })
@AutoConfigureMockMvc
class FulfillmentWorkflowTest {
    @Autowired AuthService auth;
    @Autowired TripService trips;
    @Autowired FulfillmentService service;
    @Autowired FulfillmentRepository repository;
    @Autowired TripRepository tripRepository;
    @Autowired TransactionTemplate transaction;
    @Autowired AttachmentService attachments;
    @Autowired ExpenseService expenses;
    @Autowired BookingService legacyBooking;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @MockitoBean SupplierGateway supplier;
    Actor employee, manager, finance, colleague, outsider;
    String employeeToken;
    List<String> taskIds = new ArrayList<>();
    Map<String, Order> orders = new ConcurrentHashMap<>();

    @BeforeEach
    void prepare() {
        reset(supplier);
        employeeToken = token("employee", "demo");
        employee = auth.actor(employeeToken);
        manager = auth.actor(token("manager", "demo"));
        finance = auth.actor(token("finance", "demo"));
        colleague = auth.actor(token("colleague", "demo"));
        outsider = auth.actor(token("employee_b", "partner"));
        when(supplier.quotes(any()))
                .thenAnswer(
                        call -> {
                            Task task = call.getArgument(0);
                            List<Quote> result = new ArrayList<>();
                            for (var offer : task.plan.offers())
                                result.add(
                                        new Quote(
                                                UUID.randomUUID().toString(),
                                                offer.id(),
                                                offer.kind(),
                                                offer.totalCents()
                                                        + (task.mode == Mode.PRICE_CHANGED
                                                                ? 1000
                                                                : 0),
                                                System.currentTimeMillis()
                                                        + (task.mode == Mode.QUOTE_EXPIRED
                                                                ? -1
                                                                : 600000),
                                                20));
                            return result;
                        });
        when(supplier.order(any(), any(), anyString()))
                .thenAnswer(
                        call -> {
                            Task task = call.getArgument(0);
                            Item item = call.getArgument(1);
                            String operation = call.getArgument(2);
                            Order old = orders.get(item.key);
                            if (operation.equals("query"))
                                return old == null
                                        ? new Order(item.key, "NOT_FOUND", null, 0)
                                        : old;
                            if (operation.equals("cancel")) {
                                if (task.mode == Mode.CANCEL_FAILURE && !task.operatorRetry)
                                    return new Order(
                                            item.key,
                                            "CANCEL_REJECTED",
                                            old.orderNo(),
                                            old.amountCents());
                                Order cancelled =
                                        new Order(
                                                item.key,
                                                "CANCELLED",
                                                old.orderNo(),
                                                old.amountCents());
                                orders.put(item.key, cancelled);
                                return cancelled;
                            }
                            if (old != null) return old;
                            boolean failed =
                                    Set.of(Mode.HOTEL_SOLD_OUT, Mode.CANCEL_FAILURE)
                                                    .contains(task.mode)
                                            && item.quote.kind().equals("HOTEL");
                            Order created =
                                    new Order(
                                            item.key,
                                            failed ? "REJECTED" : "CONFIRMED",
                                            failed ? null : "SIM-" + UUID.randomUUID(),
                                            item.quote.amountCents());
                            orders.put(item.key, created);
                            if (task.mode == Mode.RESPONSE_LOST)
                                throw new BusinessException(
                                        503, "SUPPLIER_UNKNOWN", "response lost");
                            return created;
                        });
    }

    @AfterEach
    void pauseOnlyTestTasks() {
        for (String id : taskIds)
            jdbc.update(
                    "UPDATE travel_fulfillment SET next_attempt_ms=? WHERE id=?",
                    Long.MAX_VALUE,
                    id);
    }

    @Test
    void approvalWaitCannotBeBypassedAndNormalBookingCompletes() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        advance(task, 2);
        assertThat(current(task).status).isEqualTo(State.WAITING_APPROVAL);
        verifyNoInteractions(supplier);
        assertThatThrownBy(
                        () ->
                                legacyBooking.book(
                                        employee,
                                        trip.id,
                                        new BookingInput(reload(trip).version, BookingMode.NORMAL)))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("分项预订");
        approve(trip);
        advance(task, 6);
        assertThat(current(task).status).isEqualTo(State.SUCCEEDED);
        assertThat(reload(trip).status).isEqualTo(Status.BOOKED);
        assertThat(orders).hasSize(3);
        assertThat(service.start(employee, trip.id, new StartInput(0, Mode.NORMAL)).id)
                .isEqualTo(task.id);
    }

    @Test
    void employeeCannotForgeApprovalAndOtherOwnersCannotReadTask() throws Exception {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        assertThat(
                        mvc.perform(
                                        post("/api/trips/" + trip.id + "/approval")
                                                .header("Authorization", employeeToken)
                                                .contentType("application/json")
                                                .content(
                                                        mapper.writeValueAsString(
                                                                new Decision(
                                                                        reload(trip).version,
                                                                        true,
                                                                        "伪造审批"))))
                                .andReturn()
                                .getResponse()
                                .getStatus())
                .isEqualTo(403);
        assertThatThrownBy(() -> service.get(colleague, trip.id))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.get(outsider, trip.id))
                .isInstanceOf(BusinessException.class);
        advance(task, 1);
        verifyNoInteractions(supplier);
    }

    @Test
    void approvalRejectionCancelsWithoutCallingSupplier() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        trips.approve(manager, trip.id, new Decision(reload(trip).version, false, "行程需修改"));
        advance(task, 1);
        assertThat(current(task).status).isEqualTo(State.CANCELLED);
        verifyNoInteractions(supplier);
    }

    @Test
    void changedApprovedApplicationInvalidatesOriginalAuthorization() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        trips.edit(employee, trip.id, reload(trip).version, trip.request);
        advance(task, 1);
        String status =
                jdbc.queryForObject(
                        "SELECT status FROM travel_fulfillment WHERE id=?", String.class, task.id);
        assertThat(status).isEqualTo("CANCELLED");
        assertThat(reload(trip).status).isEqualTo(Status.DRAFT);
        verifyNoInteractions(supplier);
    }

    @Test
    void lostResponseQueriesOriginalOrderWithoutDuplicateCreates() {
        Trip trip = submitted();
        Task task = start(trip, Mode.RESPONSE_LOST);
        approve(trip);
        advance(task, 10);
        assertThat(current(task).status).isEqualTo(State.SUCCEEDED);
        assertThat(orders).hasSize(3);
        verify(supplier, times(3)).order(any(), any(), eq("create"));
        verify(supplier, times(3)).order(any(), any(), eq("query"));
    }

    @Test
    void hotelFailureCompensatesTransportAndCannotSubmitExpense() {
        Trip trip = submitted();
        Task task = start(trip, Mode.HOTEL_SOLD_OUT);
        approve(trip);
        advance(task, 10);
        assertThat(current(task).status).isEqualTo(State.COMPENSATED);
        assertThat(orders.values())
                .filteredOn(o -> o.orderNo() != null)
                .allMatch(o -> o.status().equals("CANCELLED"));
        assertThatThrownBy(
                        () -> expenses.submit(employee, trip.id, expense(reload(trip), "receipt")))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void failedCancellationNeedsManagerAndResumesWithOriginalOrders() {
        Trip trip = submitted();
        Task task = start(trip, Mode.CANCEL_FAILURE);
        approve(trip);
        advance(task, 8);
        assertThat(current(task).status).isEqualTo(State.MANUAL_REQUIRED);
        assertThatThrownBy(() -> service.retry(employee, trip.id))
                .isInstanceOf(BusinessException.class);
        Set<String> keys = Set.copyOf(orders.keySet());
        service.retry(manager, trip.id);
        advance(task, 8);
        assertThat(current(task).status).isEqualTo(State.COMPENSATED);
        assertThat(orders.keySet()).isEqualTo(keys);
    }

    @Test
    void priceChangeAndExpiredQuoteNeverProduceOrders() {
        for (Mode mode : List.of(Mode.PRICE_CHANGED, Mode.QUOTE_EXPIRED)) {
            Trip trip = submitted();
            Task task = start(trip, mode);
            approve(trip);
            advance(task, 2);
            assertThat(current(task).status)
                    .isEqualTo(mode == Mode.PRICE_CHANGED ? State.PRICE_CHANGED : State.EXPIRED);
            assertThat(reload(trip).booking).isNull();
            assertThat(reload(trip).status).isEqualTo(Status.APPROVED);
        }
        assertThat(orders).isEmpty();
        verify(supplier, never()).order(any(), any(), anyString());
    }

    @Test
    void expiredInFlightLeaseRecoversByQueryingOriginalKey() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        advance(task, 1);
        transaction.executeWithoutResult(
                tx -> {
                    Trip locked = tripRepository.get(trip.id, employee, true);
                    Task stored = repository.find(locked, true);
                    Item item = stored.items.getFirst();
                    item.status = "SENDING";
                    orders.put(
                            item.key,
                            new Order(
                                    item.key,
                                    "CONFIRMED",
                                    "SIM-" + UUID.randomUUID(),
                                    item.quote.amountCents()));
                    repository.save(stored, "expired-token", System.currentTimeMillis() - 1);
                });
        FulfillmentService recovered =
                new FulfillmentService(tripRepository, repository, transaction, auth, supplier);
        recovered.tick();
        advance(task, 5);
        assertThat(current(task).status).isEqualTo(State.SUCCEEDED);
        verify(supplier, times(2)).order(any(), any(), eq("create"));
        verify(supplier).order(any(), any(), eq("query"));
    }

    @Test
    void concurrentStartsReturnOneDurableTask() throws Exception {
        Trip trip = submitted();
        CountDownLatch gate = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Callable<Task> action =
                    () -> {
                        gate.await();
                        return service.start(
                                employee, trip.id, new StartInput(trip.version, Mode.NORMAL));
                    };
            var first = executor.submit(action);
            var second = executor.submit(action);
            gate.countDown();
            Task a = first.get(10, TimeUnit.SECONDS);
            Task b = second.get(10, TimeUnit.SECONDS);
            taskIds.add(a.id);
            assertThat(a.id).isEqualTo(b.id);
            assertThat(
                            jdbc.queryForObject(
                                    "SELECT COUNT(*) FROM travel_fulfillment WHERE trip_id=?",
                                    Integer.class,
                                    trip.id))
                    .isEqualTo(1);
        }
    }

    @Test
    void editDuringHttpQuoteCannotCreateAnyOrder() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        doAnswer(
                        call -> {
                            Task input = call.getArgument(0);
                            trips.edit(employee, trip.id, reload(trip).version, trip.request);
                            return input.plan.offers().stream()
                                    .map(
                                            o ->
                                                    new Quote(
                                                            UUID.randomUUID().toString(),
                                                            o.id(),
                                                            o.kind(),
                                                            o.totalCents(),
                                                            System.currentTimeMillis() + 600000,
                                                            20))
                                    .toList();
                        })
                .when(supplier)
                .quotes(any());
        advance(task, 1);
        assertThat(
                        jdbc.queryForObject(
                                "SELECT status FROM travel_fulfillment WHERE id=?",
                                String.class,
                                task.id))
                .isEqualTo("CANCELLED");
        assertThat(reload(trip).booking).isNull();
        verify(supplier, never()).order(any(), any(), anyString());
    }

    @Test
    void repeatedUnknownResultsStopForManualHandlingInsteadOfRebooking() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        doThrow(new BusinessException(503, "SUPPLIER_UNKNOWN", "offline"))
                .when(supplier)
                .order(any(), any(), anyString());
        advance(task, 5);
        assertThat(current(task).status).isEqualTo(State.MANUAL_REQUIRED);
        assertThat(current(task).items.getFirst().status).isEqualTo("UNKNOWN");
        verify(supplier, times(1)).order(any(), any(), eq("create"));
        verify(supplier, times(2)).order(any(), any(), eq("query"));
    }

    @Test
    void concurrentWorkersRespectCommittedLease() throws Exception {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            Task input = call.getArgument(0);
                            entered.countDown();
                            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                            return input.plan.offers().stream()
                                    .map(
                                            o ->
                                                    new Quote(
                                                            UUID.randomUUID().toString(),
                                                            o.id(),
                                                            o.kind(),
                                                            o.totalCents(),
                                                            System.currentTimeMillis() + 600000,
                                                            20))
                                    .toList();
                        })
                .when(supplier)
                .quotes(any());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> service.tick());
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> service.tick());
            second.get(10, TimeUnit.SECONDS);
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
        }
        verify(supplier, times(1)).quotes(any());
        advance(task, 5);
        int version = reload(trip).version;
        advance(task, 2);
        assertThat(reload(trip).version).isEqualTo(version);
    }

    @Test
    void attachmentContentSurvivesAndPermissionsFreezeOnSubmission() throws Exception {
        Trip trip = booked();
        String receipt = UUID.randomUUID().toString();
        byte[] bytes = "%PDF-1.7\nDemo receipt\n%%EOF".getBytes();
        var attachment =
                attachments.upload(
                        employee,
                        trip.id,
                        receipt,
                        new MockMultipartFile("file", "演示.pdf", "application/pdf", bytes));
        assertThat(attachments.download(finance, trip.id, attachment.id()).content())
                .isEqualTo(bytes);
        assertThatThrownBy(() -> attachments.download(colleague, trip.id, attachment.id()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attachments.download(outsider, trip.id, attachment.id()))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () ->
                                expenses.submit(
                                        employee, trip.id, expense(reload(trip), "wrong-receipt")))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("关联");
        expenses.submit(employee, trip.id, expense(reload(trip), receipt));
        assertThatThrownBy(() -> attachments.delete(employee, trip.id, attachment.id()))
                .isInstanceOf(BusinessException.class);
        expenses.review(finance, trip.id, new Decision(reload(trip).version, true, "凭证核对通过"));
        assertThat(reload(trip).status).isEqualTo(Status.COMPLETED);
        assertThat(
                        mvc.perform(
                                        get("/api/trips/"
                                                        + trip.id
                                                        + "/attachments/"
                                                        + attachment.id())
                                                .header("Authorization", employeeToken))
                                .andReturn()
                                .getResponse()
                                .getHeader("Cache-Control"))
                .isEqualTo("no-store");
    }

    @Test
    void attachmentRejectsDisguisedTypeAndOversizeAndSupportsChunks() {
        Trip trip = booked();
        assertThatThrownBy(
                        () ->
                                attachments.upload(
                                        employee,
                                        trip.id,
                                        "one",
                                        new MockMultipartFile(
                                                "file",
                                                "fake.pdf",
                                                "application/pdf",
                                                "<script>bad</script>".getBytes())))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(
                        () ->
                                attachments.upload(
                                        employee,
                                        trip.id,
                                        "one",
                                        new MockMultipartFile(
                                                "file",
                                                "big.pdf",
                                                "application/pdf",
                                                new byte[1048577])))
                .isInstanceOf(BusinessException.class);
        byte[] content = new byte[100000];
        System.arraycopy("%PDF-1.7".getBytes(), 0, content, 0, 8);
        var attachment =
                attachments.upload(
                        employee,
                        trip.id,
                        "chunks",
                        new MockMultipartFile("file", "chunks.pdf", "application/pdf", content));
        assertThat(attachments.download(employee, trip.id, attachment.id()).content())
                .isEqualTo(content);
        attachments.delete(employee, trip.id, attachment.id());
        assertThat(attachments.list(employee, trip.id)).isEmpty();
    }

    private String token(String username, String organization) {
        return "Bearer "
                + auth.login(new Login(username, "Travel@2026", organization)).get("token");
    }

    private Trip submitted() {
        LocalDate date = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(10);
        Trip trip =
                trips.create(
                        employee,
                        new TripInput("杭州", "上海", date, date.plusDays(2), "第四阶段集成测试", 200000, ""));
        trip = trips.plan(employee, trip.id, trip.version);
        trip =
                trips.select(
                        employee, trip.id, new Selection(trip.version, trip.plans.getFirst().id()));
        return trips.submit(employee, trip.id, trip.version);
    }

    private Task start(Trip trip, Mode mode) {
        Task task = service.start(employee, trip.id, new StartInput(trip.version, mode));
        taskIds.add(task.id);
        return task;
    }

    private Trip reload(Trip trip) {
        return trips.get(employee, trip.id);
    }

    private void approve(Trip trip) {
        trips.approve(manager, trip.id, new Decision(reload(trip).version, true, "预算与行程符合要求"));
    }

    private Task current(Task task) {
        return service.get(employee, task.tripId);
    }

    private void advance(Task task, int count) {
        for (int i = 0; i < count; i++) {
            jdbc.update("UPDATE travel_fulfillment SET next_attempt_ms=0 WHERE id=?", task.id);
            transaction.executeWithoutResult(
                    tx -> {
                        Trip trip = tripRepository.get(task.tripId, employee, true);
                        Task stored = repository.findById(trip, task.id);
                        stored.nextAttemptMs = 0;
                        repository.save(stored, null, 0);
                    });
            service.tick();
        }
    }

    private Trip booked() {
        Trip trip = submitted();
        Task task = start(trip, Mode.NORMAL);
        approve(trip);
        advance(task, 6);
        return reload(trip);
    }

    private ExpenseInput expense(Trip trip, String receipt) {
        return new ExpenseInput(
                trip.version,
                List.of(
                        new ExpenseLine(
                                "TRANSPORT", trip.request.startDate(), receipt, 12000, "模拟高铁费用")));
    }
}

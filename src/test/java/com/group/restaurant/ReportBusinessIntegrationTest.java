package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.enums.CategoryStatus;
import com.group.restaurant.enums.DiningTableStatus;
import com.group.restaurant.enums.DishStatus;
import com.group.restaurant.enums.InvoiceStatus;
import com.group.restaurant.enums.OrderDetailStatus;
import com.group.restaurant.enums.RoleScope;
import com.group.restaurant.enums.TableSessionStatus;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.Category;
import com.group.restaurant.models.DiningTable;
import com.group.restaurant.models.Dish;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.Order;
import com.group.restaurant.models.OrderDetail;
import com.group.restaurant.models.Restaurant;
import com.group.restaurant.models.Role;
import com.group.restaurant.models.StaffNotification;
import com.group.restaurant.models.TableSession;
import com.group.restaurant.repositories.OrderDetailRepository;
import com.group.restaurant.repositories.OrderRepository;
import com.group.restaurant.repositories.TableSessionRepository;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class ReportBusinessIntegrationTest {
    private static final String DISCOUNTS = "/api/v1/manual-discounts/invoice/{id}";
    private static final String NOTICES = "/api/v1/staff-notifications/branch/{branchId}";
    private static final BigDecimal MEAL_PRICE = BigDecimal.valueOf(100_000);

    @Autowired private MockMvc mvc;
    @Autowired private EntityManager entities;
    @Autowired private ObjectMapper json;
    @Autowired private OrderRepository orders;
    @Autowired private OrderDetailRepository details;
    @Autowired private TableSessionRepository sessions;

    private Branch branch;
    private Dish dish;
    private TableSession session;
    private Invoice invoice;
    private UsernamePasswordAuthenticationToken cashier;
    private UsernamePasswordAuthenticationToken manager;

    @BeforeEach
    void preparePaidLaterTable() {
        var restaurant = new Restaurant();
        restaurant.setCode("REPORT-TEST");
        restaurant.setName("Report test restaurant");
        entities.persist(restaurant);

        branch = new Branch();
        branch.setRestaurant(restaurant);
        branch.setCode("TEST");
        branch.setName("Report test branch");
        entities.persist(branch);

        var table = DiningTable.builder().branch(branch).name("Bàn 5").build();
        entities.persist(table);
        session =
                TableSession.builder()
                        .table(table)
                        .branch(branch)
                        .status(TableSessionStatus.WAITING_FOR_PAY)
                        .build();
        entities.persist(session);
        var order = Order.builder().tableSession(session).build();
        entities.persist(order);

        var category =
                Category.builder()
                        .restaurant(restaurant)
                        .name("Món chính")
                        .status(CategoryStatus.ACTIVE)
                        .build();
        entities.persist(category);
        dish =
                Dish.builder()
                        .restaurant(restaurant)
                        .category(category)
                        .name("Phở")
                        .basePrice(MEAL_PRICE)
                        .soldByWeight(false)
                        .status(DishStatus.ACTIVE)
                        .build();
        entities.persist(dish);
        entities.persist(
                OrderDetail.builder()
                        .order(order)
                        .tableSession(session)
                        .dish(dish)
                        .quantity(1)
                        .priceAtOrderTime(MEAL_PRICE)
                        .price(MEAL_PRICE)
                        .status(OrderDetailStatus.SERVED)
                        .build());
        invoice =
                Invoice.builder()
                        .order(order)
                        .branch(branch)
                        .tableSession(session)
                        .invoiceNumber("REPORT-001")
                        .subTotalBeforeDiscount(MEAL_PRICE)
                        .totalPromotionDiscount(BigDecimal.ZERO)
                        .totalManualDiscount(BigDecimal.ZERO)
                        .grandTotal(MEAL_PRICE)
                        .status(InvoiceStatus.PENDING)
                        .build();
        entities.persist(invoice);

        cashier = staff(restaurant, "CASHIER");
        manager = staff(restaurant, "BRANCH_MANAGER");
        entities.flush();
    }

    @Test
    @DisplayName("TC27 Tải bản xem trước qua API")
    void readsBillPreview() throws Exception {
        mvc.perform(
                        get("/api/v1/table-sessions/{id}/bill-preview", session.getId())
                                .with(authentication(cashier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grandTotal").value(100000));
    }

    @Test
    @DisplayName("TC28 Chia sẻ khi số tiền khớp")
    void sharesCurrentQuote() throws Exception {
        share(100000).andExpect(status().isNoContent());
        assertThat(invoice.getQuoteSharedAt()).isNotNull();
    }

    @Test
    @DisplayName("TC29 Từ chối số tiền đã thay đổi")
    void rejectsStaleQuote() throws Exception {
        share(90000).andExpect(status().isConflict());
        assertThat(invoice.getQuoteSharedAt()).isNull();
    }

    @Test
    @DisplayName("TC30 Chặn khi phiên chưa chờ thanh toán")
    void rejectsSharingServingSession() throws Exception {
        session.setStatus(TableSessionStatus.SERVING);
        share(100000).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("TC31 Lặp yêu cầu chia sẻ cùng số tiền")
    void preservesFirstQuoteShareTime() throws Exception {
        share(100000).andExpect(status().isNoContent());
        var first = invoice.getQuoteSharedAt();
        assertThat(first).isNotNull();
        share(100000).andExpect(status().isNoContent());
        assertThat(invoice.getQuoteSharedAt()).isEqualTo(first);
    }

    @Test
    @DisplayName("TC32 Quản lý áp dụng giảm tay trực tiếp")
    void managerAppliesDiscountDirectly() throws Exception {
        putDiscount(manager, 10000)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountApprovalPending").value(false))
                .andExpect(jsonPath("$.data.grandTotal").value(90000));
    }

    @Test
    @DisplayName("TC33 Thu ngân gửi yêu cầu duyệt")
    void cashierRequestsApproval() throws Exception {
        putDiscount(cashier, 10000)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountApprovalPending").value(true))
                .andExpect(jsonPath("$.data.grandTotal").value(100000));
    }

    @Test
    @DisplayName("TC34 Tra số tiền đang chờ duyệt")
    void readsCurrentApprovalRequest() throws Exception {
        putDiscount(cashier, 10000).andExpect(status().isOk());
        mvc.perform(get(DISCOUNTS + "/approval", invoice.getId()).with(authentication(manager)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.value").value(10000))
                .andExpect(jsonPath("$.data.quotedTotal").value(100000));
    }

    @Test
    @DisplayName("TC35 Quản lý duyệt yêu cầu")
    void approvesDiscountRequest() throws Exception {
        putDiscount(cashier, 10000).andExpect(status().isOk());
        decide(true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grandTotal").value(90000))
                .andExpect(jsonPath("$.data.discountApprovalPending").value(false));
    }

    @Test
    @DisplayName("TC36 Quản lý từ chối yêu cầu")
    void rejectsDiscountRequest() throws Exception {
        putDiscount(cashier, 10000).andExpect(status().isOk());
        decide(false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.grandTotal").value(100000))
                .andExpect(jsonPath("$.data.discountApprovalPending").value(false));
    }

    @Test
    @DisplayName("TC37 Thay khoản giảm cũ bằng khoản mới")
    void replacesDiscountWithoutAccumulating() throws Exception {
        putDiscount(manager, 10000).andExpect(status().isOk());
        putDiscount(manager, 15000)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalManualDiscount").value(15000))
                .andExpect(jsonPath("$.data.grandTotal").value(85000));
    }

    @Test
    @DisplayName("TC38 Quản lý bỏ chiết khấu")
    void managerClearsDiscount() throws Exception {
        putDiscount(manager, 10000).andExpect(status().isOk());
        mvc.perform(delete(DISCOUNTS, invoice.getId()).with(authentication(manager)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalManualDiscount").value(0))
                .andExpect(jsonPath("$.data.grandTotal").value(100000));
    }

    @Test
    @DisplayName("TC39 Thu ngân yêu cầu bỏ chiết khấu")
    void cashierRequestsDiscountRemoval() throws Exception {
        putDiscount(manager, 10000).andExpect(status().isOk());
        mvc.perform(delete(DISCOUNTS, invoice.getId()).with(authentication(cashier)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.discountApprovalPending").value(true))
                .andExpect(jsonPath("$.data.grandTotal").value(90000));
    }

    @Test
    @DisplayName("TC40 Thu đủ số tiền")
    void marksInvoicePaidOnFullPayment() throws Exception {
        pay(100000).andExpect(status().isCreated());
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PAID);
    }

    @Test
    @DisplayName("TC41 Thu một phần số tiền")
    void keepsInvoicePendingAfterPartialPayment() throws Exception {
        pay(40000).andExpect(status().isCreated());
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PENDING);
    }

    @Test
    @DisplayName("TC42 Thu nốt phần còn lại")
    void acceptsRemainingCashPayment() throws Exception {
        pay(40000).andExpect(status().isCreated());
        pay(60000).andExpect(status().isCreated());
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PAID);
    }

    @Test
    @DisplayName("TC43 Từ chối trả vượt số còn nợ")
    void rejectsCashPaymentAboveRemainingBalance() throws Exception {
        pay(40000).andExpect(status().isCreated());
        pay(65000).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("TC44 Chặn thanh toán trùng sau khi đã thu đủ")
    void preventsPaymentAfterFullCollection() throws Exception {
        pay(100000).andExpect(status().isCreated());
        pay(1000).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("TC45 Chặn thu tiền khi đang duyệt chiết khấu")
    void blocksPaymentWhileDiscountIsPending() throws Exception {
        putDiscount(cashier, 10000).andExpect(status().isOk());
        pay(100000).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("TC46 Kiểm tra số tiền tối thiểu")
    void validatesPositiveCashAmount() throws Exception {
        pay(0).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("TC47 Chặn phát hành trước khi thu đủ")
    void blocksIssuingUnpaidInvoice() throws Exception {
        mvc.perform(
                        post("/api/v1/invoices/{id}/issue", invoice.getId())
                                .with(authentication(cashier)))
                .andExpect(status().isConflict());
        assertThat(invoice.getStatus()).isEqualTo(InvoiceStatus.PENDING);
    }

    @Test
    @DisplayName("TC48 Đọc thông báo trong chi nhánh")
    void listsUnreadBranchNotification() throws Exception {
        notice(StaffNotification.Type.STAFF_CALL);
        inbox(cashier)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].tableName").value("Bàn 5"))
                .andExpect(jsonPath("$.data[0].read").value(false));
    }

    @Test
    @DisplayName("TC49 Đánh dấu đọc riêng theo tài khoản")
    void tracksReadStateSeparatelyForEachAccount() throws Exception {
        var n = notice(StaffNotification.Type.STAFF_CALL);
        mvc.perform(
                        put(NOTICES + "/{id}/read", branch.getId(), n.getId())
                                .with(authentication(cashier)))
                .andExpect(status().isNoContent());
        inbox(cashier).andExpect(jsonPath("$.data[0].read").value(true));
        inbox(manager).andExpect(jsonPath("$.data[0].read").value(false));
    }

    @Test
    @DisplayName("TC50 Chặn đánh dấu đã xử lý cho loại không hỗ trợ")
    void rejectsResolvingNewOrderNotification() throws Exception {
        var n = notice(StaffNotification.Type.NEW_ORDER);
        mvc.perform(
                        put(NOTICES + "/{id}/resolve", branch.getId(), n.getId())
                                .with(authentication(cashier)))
                .andExpect(status().isConflict());
        assertThat(n.getResolvedAt()).isNull();
    }

    @Test
    @DisplayName("TC51 Quét QR lấy thông tin bàn")
    void readsTableFromValidQr() throws Exception {
        var table = qrTable();
        lookupQr(table.getQrCode())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tableName").value("Bàn QR"))
                .andExpect(jsonPath("$.data.locationRequired").value(true));
    }

    @Test
    @DisplayName("TC52 Quét mã QR không tồn tại")
    void rejectsUnknownTableQr() throws Exception {
        lookupQr("QR-UNKNOWN").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("TC53 Khách tại quán yêu cầu mở bàn")
    void createsWaitingSessionForNearbyGuest() throws Exception {
        var table = qrTable();
        enterQr(table, 10)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.session.status").value("WAITING_FOR_OPEN"))
                .andExpect(jsonPath("$.data.token").isNotEmpty());
        inbox(cashier)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].type").value("TABLE_OPEN_REQUESTED"))
                .andExpect(jsonPath("$.data[0].tableName").value("Bàn QR"));
    }

    @Test
    @DisplayName("TC54 Quét lại cùng bàn khi phiên đang mở")
    void reusesExistingSessionOnSecondScan() throws Exception {
        var table = qrTable();
        var first = guestAt(table);
        confirmOpen(first.sessionId());
        enterQr(table, 10)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.session.id").value(first.sessionId()))
                .andExpect(jsonPath("$.data.session.status").value("SERVING"));
        assertThat(sessions.findByTableId(table.getId())).hasSize(1);
    }

    @Test
    @DisplayName("TC55 Khách ngoài phạm vi không tạo được phiên")
    void rejectsGuestOutsideBranchGeofence() throws Exception {
        var table = qrTable();
        enterQr(table, 11).andExpect(status().isForbidden());
        assertThat(sessions.findByTableId(table.getId())).isEmpty();
    }

    @Test
    @DisplayName("TC56 Phục vụ xác nhận mở bàn")
    void waiterConfirmsOpeningRequestedTable() throws Exception {
        var table = qrTable();
        var guest = guestAt(table);
        confirmOpen(guest.sessionId());
        entities.flush();
        entities.refresh(table);
        assertThat(table.getStatus()).isEqualTo(DiningTableStatus.OCCUPIED);
    }

    @Test
    @DisplayName("TC57 Khách gửi đơn sau khi bàn được mở")
    void guestOrdersAfterWaiterOpensTable() throws Exception {
        var guest = guestAt(qrTable());
        confirmOpen(guest.sessionId());
        submitGuestOrder(guest);
        var savedOrders = orders.findByTableSessionId(guest.sessionId());
        assertThat(savedOrders).hasSize(1);
        assertThat(details.findByTableSessionId(guest.sessionId()))
                .singleElement()
                .satisfies(
                        detail -> {
                            assertThat(detail.getDish().getId()).isEqualTo(dish.getId());
                            assertThat(detail.getQuantity()).isEqualTo(2);
                        });
    }

    @Test
    @DisplayName("TC58 Khách yêu cầu thanh toán sau khi gọi món")
    void guestRequestsPaymentForActiveTable() throws Exception {
        var guest = guestAt(qrTable());
        confirmOpen(guest.sessionId());
        submitGuestOrder(guest);
        details.findByTableSessionId(guest.sessionId())
                .forEach(detail -> detail.setStatus(OrderDetailStatus.SERVED));
        entities.flush();
        mvc.perform(
                        post("/api/v1/table-sessions/{id}/request-payment", guest.sessionId())
                                .header("X-Guest-Token", guest.token()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("WAITING_FOR_PAY"));
        inbox(cashier)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].type").value("PAYMENT_REQUESTED"));
    }

    private DiningTable qrTable() {
        branch.setGeofenceEnabled(true);
        branch.setLatitude(10d);
        branch.setLongitude(106d);
        var table = DiningTable.builder().branch(branch).name("Bàn QR").qrCode("QR-REPORT").build();
        entities.persist(table);
        entities.flush();
        return table;
    }

    private ResultActions lookupQr(String code) throws Exception {
        return mvc.perform(
                get("/api/v1/guest/table")
                        .param("branchId", branch.getId().toString())
                        .param("qrCode", code));
    }

    private ResultActions enterQr(DiningTable table, int latitude) throws Exception {
        return mvc.perform(
                post("/api/v1/guest/access")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                """
                        {"branchId":%d,"qrCode":"%s","guestCount":2,
                         "location":{"latitude":%d,"longitude":106,"accuracy":10,"timestamp":%d}}
                        """
                                        .formatted(
                                                branch.getId(),
                                                table.getQrCode(),
                                                latitude,
                                                System.currentTimeMillis())));
    }

    private GuestSession guestAt(DiningTable table) throws Exception {
        var result = enterQr(table, 10).andExpect(status().isOk()).andReturn();
        var data = json.readTree(result.getResponse().getContentAsString()).path("data");
        return new GuestSession(
                data.path("session").path("id").asLong(), data.path("token").asText());
    }

    private void confirmOpen(long sessionId) throws Exception {
        var waiter = staff(branch.getRestaurant(), "WAITER");
        mvc.perform(
                        post("/api/v1/table-sessions/{id}/confirm-open", sessionId)
                                .with(authentication(waiter))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"guestCount\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SERVING"));
    }

    private void submitGuestOrder(GuestSession guest) throws Exception {
        mvc.perform(
                        post("/api/v1/orders")
                                .header("X-Guest-Token", guest.token())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(
                                        """
                        {"tableSessionId":%d,"items":[{"dishId":%d,"quantity":2}]}
                        """
                                                .formatted(guest.sessionId(), dish.getId())))
                .andExpect(status().isCreated());
    }

    private record GuestSession(long sessionId, String token) {}

    private UsernamePasswordAuthenticationToken staff(Restaurant restaurant, String code) {
        var role =
                Role.builder()
                        .restaurant(restaurant)
                        .name(code)
                        .code(code)
                        .scope(RoleScope.BRANCH)
                        .build();
        entities.persist(role);
        var account =
                Account.builder()
                        .restaurant(restaurant)
                        .username("report-" + code)
                        .employeeCode("NV-" + code)
                        .fullName(code)
                        .passwordHash("test-only")
                        .build();
        entities.persist(account);
        var assignment = Assignment.builder().account(account).branch(branch).role(role).build();
        entities.persist(assignment);
        account.getAssignments().add(assignment);
        var principal = new AccountUserDetails(account);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }

    private ResultActions share(int expectedTotal) throws Exception {
        return mvc.perform(
                post("/api/v1/invoices/{id}/share-quote", invoice.getId())
                        .with(authentication(cashier))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedTotal\":%d}".formatted(expectedTotal)));
    }

    private ResultActions putDiscount(UsernamePasswordAuthenticationToken actor, int value)
            throws Exception {
        return mvc.perform(
                put(DISCOUNTS, invoice.getId())
                        .with(authentication(actor))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                """
                        {"type":"FIXED_AMOUNT","value":%d,"reason":"Điều chỉnh tại quầy"}
                        """
                                        .formatted(value)));
    }

    private ResultActions decide(boolean approved) throws Exception {
        String requestId = invoice.getDiscountApproval().getRequestId();
        return mvc.perform(
                post(DISCOUNTS + "/approval/{approved}", invoice.getId(), approved)
                        .with(authentication(manager))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestId\":\"%s\"}".formatted(requestId)));
    }

    private ResultActions pay(int amount) throws Exception {
        return mvc.perform(
                post("/api/v1/payments")
                        .with(authentication(cashier))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                                """
                        {"invoiceId":%d,"method":"CASH","amount":%d,"amountTendered":%d}
                        """
                                        .formatted(invoice.getId(), amount, amount)));
    }

    private StaffNotification notice(StaffNotification.Type type) {
        var notice =
                StaffNotification.builder()
                        .branchId(branch.getId())
                        .tableSessionId(session.getId())
                        .tableName("Bàn 5")
                        .type(type)
                        .createdAt(Instant.now())
                        .build();
        entities.persist(notice);
        entities.flush();
        return notice;
    }

    private ResultActions inbox(UsernamePasswordAuthenticationToken actor) throws Exception {
        return mvc.perform(get(NOTICES, branch.getId()).with(authentication(actor)));
    }
}

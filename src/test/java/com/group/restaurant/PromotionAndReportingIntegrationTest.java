package com.group.restaurant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.enums.InvoiceStatus;
import com.group.restaurant.enums.PaymentMethod;
import com.group.restaurant.enums.RoleScope;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.Invoice;
import com.group.restaurant.models.Order;
import com.group.restaurant.models.Payment;
import com.group.restaurant.models.Restaurant;
import com.group.restaurant.models.Role;
import com.group.restaurant.models.TableSession;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class PromotionAndReportingIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private EntityManager entities;

    private Restaurant restaurant;
    private Branch primary;
    private Branch secondary;
    private UsernamePasswordAuthenticationToken manager;

    @BeforeEach
    void createRestaurantWithTwoBranches() {
        restaurant = new Restaurant();
        restaurant.setCode("PROMO-REPORT");
        restaurant.setName("Nhà hàng kiểm thử báo cáo");
        entities.persist(restaurant);
        primary = createBranch(restaurant, "FIRST");
        secondary = createBranch(restaurant, "SECOND");
        manager = managerFor(restaurant, "report-manager");
    }

    @Test
    void activePromotionCanBeLookedUpAtAssignedBranch() throws Exception {
        createPromotion(promotionBody())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.code").value("SAVE10"));
        lookup(primary, "save10")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("SAVE10"));
    }

    @Test
    void promotionCannotBeUsedAtAnUnassignedBranch() throws Exception {
        createPromotion(promotionBody()).andExpect(status().isCreated());
        lookup(secondary, "SAVE10")
                .andExpect(status().isBadRequest())
                .andExpect(
                        jsonPath("$.message")
                                .value("Mã khuyến mãi không áp dụng cho chi nhánh này"));
    }

    @Test
    void promotionWithBackwardDatesIsRejected() throws Exception {
        var body = promotionBody();
        body.put("endDate", LocalDate.now().minusDays(2).toString());
        createPromotion(body)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Ngày kết thúc phải sau ngày bắt đầu"));
    }

    @Test
    void duplicatePromotionCodeIsRejectedWithinTheRestaurant() throws Exception {
        createPromotion(promotionBody()).andExpect(status().isCreated());
        createPromotion(promotionBody())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("SAVE10")));
    }

    @Test
    void exhaustedPromotionIsRejected() throws Exception {
        var body = promotionBody();
        body.put("usageLimit", 0);
        createPromotion(body).andExpect(status().isCreated());
        lookup(primary, "SAVE10")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Mã khuyến mãi đã hết lượt sử dụng"));
    }

    @Test
    void revenueReportForEmptyPeriodReturnsZeros() throws Exception {
        mvc.perform(report("/revenue", primary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRevenue").value(0))
                .andExpect(jsonPath("$.data.totalInvoices").value(0))
                .andExpect(jsonPath("$.data.totalGuests").value(0))
                .andExpect(jsonPath("$.data.trend").isEmpty());
    }

    @Test
    void revenueReportCountsOnlyPaidInvoicesInTheSelectedBranch() throws Exception {
        var paid = invoice(primary, "PAID", InvoiceStatus.PAID, 120000);
        invoice(primary, "PENDING", InvoiceStatus.PENDING, 50000);
        invoice(secondary, "SECOND", InvoiceStatus.PAID, 90000);
        entities.persist(
                Payment.builder()
                        .invoice(paid)
                        .method(PaymentMethod.CASH)
                        .amount(new BigDecimal("120000"))
                        .build());

        mvc.perform(report("/revenue", primary))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalRevenue").value(120000))
                .andExpect(jsonPath("$.data.totalInvoices").value(1))
                .andExpect(jsonPath("$.data.totalGuests").value(2))
                .andExpect(jsonPath("$.data.revenueByPaymentMethod.CASH").value(120000))
                .andExpect(jsonPath("$.data.trend[0].revenue").value(120000));
    }

    @Test
    void revenueReportRejectsUnsupportedGrouping() throws Exception {
        mvc.perform(report("/revenue", primary).param("groupBy", "WEEK"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("WEEK")));
    }

    @Test
    void reportCannotIncludeAnotherRestaurantsBranch() throws Exception {
        var other = new Restaurant();
        other.setCode("PROMO-REPORT-OTHER");
        other.setName("Nhà hàng thứ hai");
        entities.persist(other);
        var foreign = createBranch(other, "OTHER");
        mvc.perform(report("/revenue", foreign)).andExpect(status().isForbidden());
    }

    @Test
    void reportExportProducesReadableXlsxAttachment() throws Exception {
        String longNumber = "HOA-DON-CHI-NHANH-QUAN-1-POS-000000123";
        var longInvoice = invoice(primary, longNumber, InvoiceStatus.PAID, 150_000);
        longInvoice.setInvoiceNote("Ghi chú đối soát hóa đơn. ".repeat(5));
        var response =
                mvc.perform(report("/export", primary).param("format", "xlsx"))
                        .andExpect(status().isOk())
                        .andExpect(
                                header().string(
                                                HttpHeaders.CONTENT_DISPOSITION,
                                                "attachment; filename=\"bao-cao-doanh-thu-2026-11-01.xlsx\""))
                        .andReturn()
                        .getResponse();
        assertThat(response.getContentType())
                .startsWith("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        try (var workbook =
                WorkbookFactory.create(
                        new ByteArrayInputStream(response.getContentAsByteArray()))) {
            assertThat(workbook.getNumberOfSheets()).isPositive();
            var overview = workbook.getSheet("Tổng quan doanh thu");
            assertThat(overview.getRow(7).getLastCellNum()).isEqualTo((short) 2);
            assertThat(overview.getRow(13).getCell(0).getStringCellValue())
                    .isEqualTo("2. SO SÁNH DOANH THU");
            assertThat(overview.getRow(16).getCell(1).getNumericCellValue()).isZero();
            assertThat(overview.getRow(16).getCell(2).getStringCellValue())
                    .isEqualTo("31/10/2026 00:00:00 đến 31/10/2026 23:59:59");
            assertThat(overview.getRow(17).getCell(1).getNumericCellValue()).isEqualTo(150_000);
            assertThat(overview.getRow(18).getCell(1).getStringCellValue())
                    .isEqualTo("Không tính được vì doanh thu kỳ trước bằng 0");
            var details = workbook.getSheet("Chi tiết hóa đơn");
            assertThat(details.getColumnWidth(1)).isGreaterThan(30 * 256);
            assertThat(details.getColumnWidth(4)).isGreaterThan(19 * 256);
            assertThat(details.getColumnWidth(12)).isGreaterThan(20 * 256);
            assertThat(details.getRow(1).getCell(13).getCellStyle().getWrapText()).isTrue();
        }
    }

    @Test
    void reportExportShowsRevenueDifferenceAndGrowthForThePreviousDay() throws Exception {
        invoice(primary, "CURRENT-REVENUE", InvoiceStatus.PAID, 103_000);
        var previous = invoice(primary, "PREVIOUS-REVENUE", InvoiceStatus.PAID, 100_000);
        setInvoiceCreatedAt(previous, LocalDateTime.parse("2026-10-31T00:00:00"));

        byte[] file =
                mvc.perform(report("/export", primary).param("format", "xlsx"))
                        .andExpect(status().isOk())
                        .andReturn()
                        .getResponse()
                        .getContentAsByteArray();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(file))) {
            var overview = workbook.getSheet("Tổng quan doanh thu");
            assertThat(overview.getRow(15).getCell(1).getNumericCellValue()).isEqualTo(103_000);
            assertThat(overview.getRow(16).getCell(1).getNumericCellValue()).isEqualTo(100_000);
            assertThat(overview.getRow(17).getCell(1).getNumericCellValue()).isEqualTo(3_000);
            assertThat(overview.getRow(18).getCell(1).getNumericCellValue()).isEqualTo(0.03);
        }
    }

    private Branch createBranch(Restaurant owner, String code) {
        var branch = new Branch();
        branch.setRestaurant(owner);
        branch.setCode(code);
        branch.setName(code);
        entities.persist(branch);
        return branch;
    }

    private Invoice invoice(Branch branch, String number, InvoiceStatus status, long total) {
        var session = TableSession.builder().branch(branch).guestCount(2).build();
        entities.persist(session);
        var order = Order.builder().tableSession(session).build();
        entities.persist(order);
        var invoice =
                Invoice.builder()
                        .branch(branch)
                        .tableSession(session)
                        .order(order)
                        .invoiceNumber(number)
                        .status(status)
                        .grandTotal(BigDecimal.valueOf(total))
                        .build();
        entities.persist(invoice);
        setInvoiceCreatedAt(invoice, LocalDateTime.parse("2026-11-01T12:00:00"));
        return invoice;
    }

    private void setInvoiceCreatedAt(Invoice invoice, LocalDateTime createdAt) {
        entities.createNativeQuery("UPDATE invoice SET created_at = :at WHERE id = :id")
                .setParameter("at", createdAt)
                .setParameter("id", invoice.getId())
                .executeUpdate();
    }

    private UsernamePasswordAuthenticationToken managerFor(Restaurant owner, String username) {
        var account =
                Account.builder()
                        .restaurant(owner)
                        .username(username)
                        .fullName("Quản trị kiểm thử")
                        .employeeCode("RPT01")
                        .passwordHash("unused")
                        .build();
        entities.persist(account);
        var role =
                Role.builder()
                        .restaurant(owner)
                        .code("MANAGER")
                        .name("Quản trị")
                        .scope(RoleScope.RESTAURANT)
                        .build();
        entities.persist(role);
        var assignment = Assignment.builder().account(account).role(role).build();
        entities.persist(assignment);
        account.getAssignments().add(assignment);
        var principal = new AccountUserDetails(account);
        return new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities());
    }

    private Map<String, Object> promotionBody() {
        LocalDate today = LocalDate.now();
        return new HashMap<>(
                Map.of(
                        "restaurantId",
                        restaurant.getId(),
                        "name",
                        "Giảm giá kiểm thử",
                        "code",
                        "SAVE10",
                        "startDate",
                        today.minusDays(1).toString(),
                        "endDate",
                        today.plusDays(1).toString(),
                        "applyLevel",
                        "INVOICE",
                        "isActiveNow",
                        true,
                        "allBranches",
                        false,
                        "branchIds",
                        List.of(primary.getId())));
    }

    private ResultActions createPromotion(Map<String, Object> body) throws Exception {
        return mvc.perform(
                post("/api/v1/promotions")
                        .with(authentication(manager))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(body)));
    }

    private ResultActions lookup(Branch branch, String code) throws Exception {
        return mvc.perform(
                get("/api/v1/promotions/branch/{id}/code/{code}", branch.getId(), code)
                        .with(authentication(manager)));
    }

    private MockHttpServletRequestBuilder report(String path, Branch branch) {
        return get("/api/v1/reports" + path)
                .with(authentication(manager))
                .param("branchIds", branch.getId().toString())
                .param("from", "2026-11-01T00:00:00")
                .param("to", "2026-11-01T23:59:59");
    }
}

package com.group.restaurant.services.assistant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Promotion;
import com.group.restaurant.repositories.AccountRepository;
import com.group.restaurant.repositories.PromotionRepository;
import com.group.restaurant.services.DishOverrideService;
import com.group.restaurant.services.PromotionService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class AssistantActionsTest {
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final PromotionRepository promotions = mock(PromotionRepository.class);
    private final PromotionService service = mock(PromotionService.class);
    private final DishOverrideService dishOverrides = mock(DishOverrideService.class);
    private final Promotion promotion =
            Promotion.builder()
                    .id(7L)
                    .name("Happy Hour")
                    .code("HAPPY")
                    .endDate(LocalDate.now().plusDays(5))
                    .usageLimit(200)
                    .usageCount(187)
                    .version(4)
                    .build();
    private JdbcClient jdbc;
    private AssistantActions actions;

    @BeforeEach
    void setup() {
        jdbc =
                JdbcClient.create(
                        new DriverManagerDataSource(
                                "jdbc:h2:mem:"
                                        + UUID.randomUUID()
                                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                                "sa",
                                ""));
        jdbc.sql(
                        """
            create table ai_pending_action(id char(36) primary key, restaurant_id bigint, account_id bigint,
            action_type varchar(50), target_id bigint, payload_json varchar, preview_json varchar,
            status varchar(12), created_at timestamp, expires_at timestamp, resolved_at timestamp,
            result_message varchar(250))
            """)
                .update();
        actions =
                new AssistantActions(
                        jdbc, new ObjectMapper(), accounts, promotions, service, dishOverrides);
        ReflectionTestUtils.setField(actions, "maxLimit", 100000);
        ReflectionTestUtils.setField(actions, "maxIncrease", 10);
        ReflectionTestUtils.setField(actions, "ttl", 300L);
        when(accounts.findForNotificationUpdate(2L)).thenReturn(Optional.of(mock(Account.class)));
        when(promotions.findByIdAndRestaurantId(7L, 1L)).thenReturn(Optional.of(promotion));
    }

    @Test
    void onlyCreatorCanConfirmAndApplyingTwiceWritesOnce() {
        var card = propose(250);
        var preview = assertInstanceOf(AssistantActions.Preview.class, card.preview());
        assertEquals(187, preview.usageCount());
        assertEquals(200, preview.oldLimit());
        verifyNoInteractions(service);
        var id = UUID.fromString(card.id());
        assertThrows(ResponseStatusException.class, () -> actions.resolve(1, 99, id, true));
        when(service.updateUsageLimit(1L, 7L, 4, 200, 250)).thenReturn(true);
        assertEquals("CONFIRMED", actions.resolve(1, 2, id, true).status());
        assertEquals("CONFIRMED", actions.resolve(1, 2, id, true).status());
        verify(service).updateUsageLimit(1L, 7L, 4, 200, 250);
    }

    @Test
    void rejectsInvalidLimits() {
        assertThrows(IllegalArgumentException.class, () -> propose(186));
        assertThrows(IllegalArgumentException.class, () -> propose(2001));
        assertThrows(IllegalArgumentException.class, () -> propose(100001));
        promotion.setUsageLimit(null);
        assertThrows(IllegalArgumentException.class, () -> propose(250));
        verifyNoInteractions(service);
    }

    @Test
    void changedExpiredAndCancelledRequestsDoNotWrite() {
        var changed = UUID.fromString(propose(250).id());
        promotion.setVersion(5);
        assertEquals("FAILED", actions.resolve(1, 2, changed, true).status());
        var expired = propose(250).id();
        jdbc.sql(
                        "update ai_pending_action set expires_at=TIMESTAMP '2000-01-01 00:00:00' where id=:id")
                .param("id", expired)
                .update();
        assertEquals("EXPIRED", actions.resolve(1, 2, UUID.fromString(expired), true).status());
        var cancelled = UUID.fromString(propose(250).id());
        assertEquals("CANCELLED", actions.resolve(1, 2, cancelled, false).status());
        assertEquals("CANCELLED", actions.resolve(1, 2, cancelled, true).status());
        verifyNoInteractions(service);
    }

    private AssistantActions.Card propose(int limit) {
        return actions.propose(1, 2, 7, limit, List.of("Quận 1"));
    }

    @Test
    void confirmsBranchPriceOnlyOnceForTheCreator() {
        var oldPrice = BigDecimal.valueOf(2000);
        var newPrice = BigDecimal.valueOf(10_000);
        var card =
                actions.proposePrice(
                        1,
                        2,
                        6,
                        3,
                        new AssistantActions.PricePreview(
                                "Bánh canh cua", "Chi nhánh Quận 1", oldPrice, newPrice, false));
        assertEquals("BRANCH_DISH_PRICE", card.type());
        verifyNoInteractions(dishOverrides);
        var id = UUID.fromString(card.id());
        assertThrows(ResponseStatusException.class, () -> actions.resolve(1, 99, id, true));
        when(dishOverrides.changeBranchPrice(1L, 3L, 6L, oldPrice, newPrice)).thenReturn(true);
        assertEquals("CONFIRMED", actions.resolve(1, 2, id, true).status());
        assertEquals("CONFIRMED", actions.resolve(1, 2, id, true).status());
        verify(dishOverrides).changeBranchPrice(1L, 3L, 6L, oldPrice, newPrice);
        verifyNoInteractions(service);
    }
}

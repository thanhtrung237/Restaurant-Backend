package com.group.restaurant.services.assistant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.promotion.PromotionResponse;
import com.group.restaurant.enums.PromotionStatus;
import com.group.restaurant.models.Account;
import com.group.restaurant.models.Assignment;
import com.group.restaurant.models.Branch;
import com.group.restaurant.models.Role;
import com.group.restaurant.repositories.*;
import com.group.restaurant.services.*;
import com.group.restaurant.utils.TenantGuard;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

class AssistantToolsTest {
    private final TenantGuard guard = mock(TenantGuard.class);
    private final BranchRepository branches = mock(BranchRepository.class);
    private final PromotionService promotions = mock(PromotionService.class);
    private final AssistantTools tools =
            new AssistantTools(
                    guard,
                    branches,
                    mock(DishRepository.class),
                    mock(CategoryService.class),
                    mock(BranchMenuService.class),
                    mock(DishOptionGroupService.class),
                    promotions,
                    mock(PromotionRepository.class),
                    mock(PromotionBranchRepository.class));
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void scopesBranchManagersAndDeniesOtherRoles() {
        when(guard.currentRestaurantIdOrNull()).thenReturn(1L);
        when(guard.assignedBranchIdsOrNull("BRANCH_MANAGER")).thenReturn(List.of(2L));
        when(branches.findByRestaurantId(1L))
                .thenReturn(List.of(branch(2L, "Quận 1"), branch(3L, "Quận 3")));
        var scope = tools.scope(user("BRANCH_MANAGER"), 2L);
        assertEquals(Map.of(2L, "Quận 1"), scope.branches());
        var names = tools.declarations(scope).stream().map(tool -> tool.get("name")).toList();
        assertFalse(names.contains("search_dishes"));
        assertFalse(names.contains("list_categories"));
        assertFalse(names.contains(AssistantTools.PROPOSE));
        assertTrue(
                tools.declarations(tools.scope(user("MANAGER"), null)).stream()
                        .anyMatch(tool -> AssistantTools.PROPOSE.equals(tool.get("name"))));
        assertThrows(AccessDeniedException.class, () -> tools.scope(user("BRANCH_MANAGER"), 3L));
        assertThrows(AccessDeniedException.class, () -> tools.scope(user("CASHIER"), null));
        assertThrows(AccessDeniedException.class, () -> tools.scope(user("WAITER"), null));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        tools.read(
                                scope,
                                "get_branch_menu",
                                json.createObjectNode().put("branchId", 3)));
    }

    @Test
    void branchPromotionFiltersUseOnlyTheActiveBranchService() {
        var scope = new AssistantTools.Scope(1, 1, false, Map.of(2L, "Quận 1"), 2L);
        var today = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        var limited =
                PromotionResponse.builder()
                        .id(5L)
                        .name("Happy Hour")
                        .code("HAPPY")
                        .startDate(today.minusDays(2))
                        .endDate(today.plusDays(3))
                        .status(PromotionStatus.ACTIVE)
                        .usageLimit(200)
                        .usageCount(187)
                        .build();
        var unlimited =
                PromotionResponse.builder()
                        .id(6L)
                        .name("Ưu đãi")
                        .startDate(today.minusDays(1))
                        .endDate(today.plusDays(10))
                        .status(PromotionStatus.ACTIVE)
                        .usageCount(4)
                        .build();
        when(promotions.getActivePromotionsByBranch(2L)).thenReturn(List.of(limited, unlimited));
        var near =
                tools.listPromotions(
                        scope, json.createObjectNode().put("filter", "NEAR_USAGE_LIMIT"));
        assertEquals(1, near.size());
        assertEquals(13, near.getFirst().get("remaining"));
        assertEquals(93L, near.getFirst().get("usedPercent"));
        assertEquals(
                1,
                tools.listPromotions(scope, json.createObjectNode().put("filter", "EXPIRING_SOON"))
                        .size());
        assertEquals(
                2,
                tools.listPromotions(scope, json.createObjectNode().put("filter", "ACTIVE"))
                        .size());
        assertNull(tools.promotionRow(unlimited).get("remaining"));
        assertEquals(
                List.of(limited),
                tools.matches(scope, json.createObjectNode().put("code", "happy")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        tools.listPromotions(
                                scope, json.createObjectNode().put("filter", "EXPIRED")));
    }

    private Branch branch(long id, String name) {
        var branch = new Branch();
        branch.setId(id);
        branch.setName(name);
        return branch;
    }

    private AccountUserDetails user(String role) {
        return new AccountUserDetails(
                Account.builder()
                        .id(1L)
                        .assignments(
                                List.of(
                                        Assignment.builder()
                                                .role(Role.builder().code(role).build())
                                                .build()))
                        .build());
    }
}

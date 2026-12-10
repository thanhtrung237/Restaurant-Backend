package com.group.restaurant.services.assistant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.group.restaurant.mappers.DishOverrideMapper;
import com.group.restaurant.models.*;
import com.group.restaurant.repositories.*;
import com.group.restaurant.services.*;
import com.group.restaurant.services.impl.DishOverrideServiceImpl;
import com.group.restaurant.utils.TenantGuard;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BranchDishPriceTest {
    @Test
    void updatesOnlyTheSelectedOverrideAndRejectsAnOutdatedPrice() {
        var branch = new Branch();
        branch.setId(3L);
        var restaurant = new Restaurant();
        restaurant.setId(1L);
        branch.setRestaurant(restaurant);
        var dish =
                Dish.builder()
                        .id(6L)
                        .restaurant(restaurant)
                        .basePrice(BigDecimal.valueOf(2000))
                        .build();
        var override = DishOverride.builder().branch(branch).dish(dish).isHidden(true).build();
        var branches = mock(BranchRepository.class);
        var dishes = mock(DishRepository.class);
        var overrides = mock(DishOverrideRepository.class);
        var audit = mock(AuditLogService.class);
        var service =
                new DishOverrideServiceImpl(
                        overrides,
                        mock(OrderNotificationService.class),
                        branches,
                        dishes,
                        mock(DishOverrideMapper.class),
                        mock(TenantGuard.class),
                        audit);
        when(branches.findById(3L)).thenReturn(Optional.of(branch));
        when(dishes.findByIdForUpdate(6L)).thenReturn(Optional.of(dish));
        when(overrides.findIncludingDeletedForUpdate(3L, 6L)).thenReturn(Optional.of(override));
        assertTrue(
                service.changeBranchPrice(
                        1L, 3L, 6L, BigDecimal.valueOf(2000), BigDecimal.valueOf(10000)));
        assertFalse(
                service.changeBranchPrice(
                        1L, 3L, 6L, BigDecimal.valueOf(2000), BigDecimal.valueOf(12000)));
        assertEquals(BigDecimal.valueOf(2000), dish.getBasePrice());
        assertEquals(BigDecimal.valueOf(10000), override.getOverridePrice());
        assertTrue(override.getIsHidden());
        verify(audit).recordInTransaction(any());
    }
}

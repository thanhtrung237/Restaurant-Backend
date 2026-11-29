package com.group.restaurant.services;

import com.group.restaurant.enums.SelectionType;
import com.group.restaurant.exceptions.InvalidParamException;
import com.group.restaurant.exceptions.ResourceNotFoundException;
import com.group.restaurant.models.Dish;
import com.group.restaurant.models.DishOptionGroup;
import com.group.restaurant.models.OptionGroup;
import com.group.restaurant.models.OptionItem;
import com.group.restaurant.repositories.DishOptionGroupRepository;
import com.group.restaurant.repositories.OptionItemRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class OrderOptionSelections {
    private final DishOptionGroupRepository groups;
    private final OptionItemRepository items;

    public List<OptionItem> resolve(Dish dish, List<Long> selectedIds) {
        Map<Long, OptionGroup> allowedGroups =
                groups.findByDishId(dish.getId()).stream()
                        .map(DishOptionGroup::getOptionGroup)
                        .collect(Collectors.toMap(OptionGroup::getId, group -> group));
        List<OptionItem> selected = new ArrayList<>();
        Map<Long, Integer> counts = new HashMap<>();
        Set<Long> seen = new HashSet<>();
        for (Long id : selectedIds == null ? List.<Long>of() : selectedIds) {
            if (id == null || !seen.add(id)) {
                throw new InvalidParamException(
                        "Danh sách tùy chọn không hợp lệ cho món " + dish.getName() + ".");
            }
            OptionItem item =
                    items.findById(id)
                            .orElseThrow(
                                    () ->
                                            new ResourceNotFoundException(
                                                    "Không tìm thấy tùy chọn ID: " + id));
            Long groupId = item.getOptionGroup().getId();
            if (!allowedGroups.containsKey(groupId)) {
                throw new InvalidParamException(
                        "Tùy chọn đã chọn không thuộc món " + dish.getName() + ".");
            }
            counts.merge(groupId, 1, Integer::sum);
            selected.add(item);
        }
        for (OptionGroup group : allowedGroups.values()) {
            int count = counts.getOrDefault(group.getId(), 0);
            int minimum =
                    group.getSelectionType() == SelectionType.REQUIRED
                            ? Math.max(1, group.getMinSelect())
                            : group.getMinSelect();
            if (count < minimum) {
                throw new InvalidParamException(
                        "Món "
                                + dish.getName()
                                + " cần chọn ít nhất "
                                + minimum
                                + " tùy chọn trong nhóm "
                                + group.getName()
                                + ".");
            }
            if (count > group.getMaxSelect()) {
                throw new InvalidParamException(
                        "Món "
                                + dish.getName()
                                + " chỉ được chọn tối đa "
                                + group.getMaxSelect()
                                + " tùy chọn trong nhóm "
                                + group.getName()
                                + ".");
            }
        }
        return selected;
    }
}

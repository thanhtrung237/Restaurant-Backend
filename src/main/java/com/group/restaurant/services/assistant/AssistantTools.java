package com.group.restaurant.services.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.branch.BranchMenuItemResponse;
import com.group.restaurant.dtos.response.promotion.PromotionResponse;
import com.group.restaurant.enums.PromotionStatus;
import com.group.restaurant.enums.StockStatus;
import com.group.restaurant.repositories.BranchRepository;
import com.group.restaurant.repositories.DishRepository;
import com.group.restaurant.repositories.PromotionBranchRepository;
import com.group.restaurant.repositories.PromotionRepository;
import com.group.restaurant.services.BranchMenuService;
import com.group.restaurant.services.CategoryService;
import com.group.restaurant.services.DishOptionGroupService;
import com.group.restaurant.services.PromotionService;
import com.group.restaurant.utils.TenantGuard;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AssistantTools {
    static final String PROPOSE = "propose_promotion_usage_limit_change";
    static final String BRANCH_PRICE_SOURCE = "get_branch_menu";
    private final TenantGuard guard;
    private final BranchRepository branches;
    private final DishRepository dishes;
    private final CategoryService categories;
    private final BranchMenuService menus;
    private final DishOptionGroupService options;
    private final PromotionService promotions;
    private final PromotionRepository promotionRows;
    private final PromotionBranchRepository promotionBranches;

    record Scope(
            long restaurant,
            long account,
            boolean manager,
            Map<Long, String> branches,
            Long context) {
        long branch(Long requested) {
            Long selected = requested == null ? context : requested;
            if (selected == null && branches.size() == 1)
                selected = branches.keySet().iterator().next();
            if (selected == null) throw new IllegalArgumentException("Bạn cần chọn chi nhánh.");
            if (!branches.containsKey(selected))
                throw new IllegalArgumentException("Không có quyền xem chi nhánh này.");
            return selected;
        }
    }

    Scope scope(AccountUserDetails user, Long context) {
        Long restaurant = guard.currentRestaurantIdOrNull();
        if (user == null || restaurant == null)
            throw new AccessDeniedException("Không có quyền dùng Trợ lý AI.");
        boolean manager =
                user.getAuthorities().stream()
                        .anyMatch(a -> a.getAuthority().equals("ROLE_MANAGER"));
        if (!manager
                && user.getAuthorities().stream()
                        .noneMatch(a -> a.getAuthority().equals("ROLE_BRANCH_MANAGER")))
            throw new AccessDeniedException("Không có quyền dùng Trợ lý AI.");
        var assigned = manager ? List.<Long>of() : guard.assignedBranchIdsOrNull("BRANCH_MANAGER");
        Map<Long, String> allowed = new LinkedHashMap<>();
        branches.findByRestaurantId(restaurant).stream()
                .filter(b -> manager || assigned != null && assigned.contains(b.getId()))
                .forEach(b -> allowed.put(b.getId(), b.getName()));
        if (context != null && !allowed.containsKey(context))
            throw new AccessDeniedException("Không có quyền xem chi nhánh này.");
        return new Scope(restaurant, user.getAccountId(), manager, allowed, context);
    }

    List<Map<String, Object>> declarations(Scope scope) {
        var tools = new ArrayList<Map<String, Object>>();
        tools.add(tool("list_accessible_branches", "Danh sách chi nhánh được phép", Map.of()));
        tools.add(
                tool(
                        "get_branch_menu",
                        "Thực đơn theo chi nhánh, filter ALL, AVAILABLE, OUT_OF_STOCK, HIDDEN, PRICE_OVERRIDDEN, BRANCH_ONLY",
                        Map.of(
                                "branchId",
                                "integer",
                                "filter",
                                "string",
                                "categoryId",
                                "integer",
                                "limit",
                                "integer")));
        tools.add(
                tool(
                        "get_dish_details",
                        "Chi tiết món và nhóm tùy chọn",
                        Map.of("dishId", "integer", "branchId", "integer"),
                        "dishId"));
        tools.add(
                tool(
                        "list_promotions",
                        "Tra cứu khuyến mãi. filter ACTIVE, UPCOMING, EXPIRED, EXPIRING_SOON, NEAR_USAGE_LIMIT, ALL. Hỏi sắp hết thì gọi cả EXPIRING_SOON và NEAR_USAGE_LIMIT.",
                        Map.of(
                                "filter",
                                "string",
                                "expiringWithinDays",
                                "integer",
                                "nearLimitPercent",
                                "integer",
                                "branchId",
                                "integer",
                                "search",
                                "string",
                                "limit",
                                "integer")));
        tools.add(
                tool(
                        "get_promotion_details",
                        "Tra cứu khuyến mãi theo ID hoặc mã",
                        Map.of("promotionId", "integer", "code", "string", "branchId", "integer")));
        if (scope.manager()) {
            tools.add(tool("list_categories", "Danh mục nhà hàng", Map.of()));
            tools.add(
                    tool(
                            "search_dishes",
                            "Tìm món gốc của nhà hàng",
                            Map.of(
                                    "query",
                                    "string",
                                    "categoryId",
                                    "integer",
                                    "limit",
                                    "integer")));
            tools.add(
                    tool(
                            "get_dish_availability_across_branches",
                            "Tình trạng món qua các chi nhánh",
                            Map.of("dishId", "integer"),
                            "dishId"));
            tools.add(
                    tool(
                            PROPOSE,
                            "Chỉ đề xuất thẻ xác nhận khi người dùng yêu cầu đổi giới hạn. Cần ID hoặc mã và giới hạn mới.",
                            Map.of(
                                    "promotionId",
                                    "integer",
                                    "code",
                                    "string",
                                    "newLimit",
                                    "integer"),
                            "newLimit"));
        }
        return tools;
    }

    private Map<String, Object> tool(
            String name, String description, Map<String, String> fields, String... required) {
        Map<String, Object> properties = new LinkedHashMap<>();
        fields.forEach((key, type) -> properties.put(key, Map.of("type", type)));
        return Map.of(
                "name",
                name,
                "description",
                description,
                "parameters",
                Map.of("type", "object", "properties", properties, "required", List.of(required)));
    }

    Object read(Scope s, String name, JsonNode args) {
        Long branch = id(args, "branchId"),
                category = id(args, "categoryId"),
                dish = id(args, "dishId");
        return switch (name) {
            case "list_accessible_branches" -> s.branches();
            case "list_categories" -> {
                requireManager(s);
                yield categories.getCategoriesByRestaurant(s.restaurant()).stream()
                        .limit(50)
                        .map(
                                c ->
                                        Map.of(
                                                "id",
                                                c.getId(),
                                                "name",
                                                trim(c.getName(), 100),
                                                "status",
                                                c.getStatus()))
                        .toList();
            }
            case "search_dishes" -> {
                requireManager(s);
                String query = args.path("query").asText().toLowerCase(Locale.ROOT);
                yield dishes.findByRestaurantIdAndBranchIsNull(s.restaurant()).stream()
                        .filter(
                                d ->
                                        (category == null
                                                        || Objects.equals(
                                                                category, d.getCategory().getId()))
                                                && d.getName()
                                                        .toLowerCase(Locale.ROOT)
                                                        .contains(query))
                        .limit(bound(args, "limit", 20, 20))
                        .map(
                                d ->
                                        Map.of(
                                                "id",
                                                d.getId(),
                                                "name",
                                                trim(d.getName(), 100),
                                                "basePrice",
                                                d.getBasePrice(),
                                                "status",
                                                d.getStatus()))
                        .toList();
            }
            case "get_branch_menu" ->
                    menu(
                            s.branch(branch),
                            category,
                            filter(args, "ALL"),
                            bound(args, "limit", 30, 50));
            case "get_dish_details" -> dishDetails(s, dish, branch);
            case "get_dish_availability_across_branches" -> {
                requireManager(s);
                checkDish(s, dish);
                yield s.branches().entrySet().stream()
                        .limit(50)
                        .map(
                                b ->
                                        Map.of(
                                                "branch",
                                                b.getValue(),
                                                "items",
                                                menus.getMenuOverviewForAdmin(b.getKey()).stream()
                                                        .filter(
                                                                m ->
                                                                        Objects.equals(
                                                                                dish,
                                                                                m.getDishId()))
                                                        .map(this::menuRow)
                                                        .toList()))
                        .toList();
            }
            case "list_promotions" -> listPromotions(s, args);
            case "get_promotion_details" -> {
                var candidates = matches(s, args);
                if (candidates.size() != 1)
                    yield candidates.stream().limit(10).map(this::promotionRow).toList();
                var p = candidates.getFirst();
                var result = promotionRow(p);
                result.put("description", trim(p.getDescription(), 400));
                result.put("timeWindow", trim(p.getTimeWindow(), 100));
                result.put("daysOfWeek", trim(p.getDaysOfWeek(), 50));
                result.put("applyLevel", p.getApplyLevel());
                result.put("priority", p.getPriority());
                result.put("condition", trim(p.getCondition(), 500));
                result.put("action", trim(p.getAction(), 500));
                result.put(
                        "branches",
                        s.manager()
                                ? branchNames(s, p.getId(), Boolean.TRUE.equals(p.getAllBranches()))
                                : List.of(s.branches().get(s.branch(branch))));
                yield result;
            }
            default -> throw new IllegalArgumentException("Công cụ không khả dụng.");
        };
    }

    public List<Map<String, Object>> menu(long branch, Long category, String filter, int limit) {
        return menus.getMenuOverviewForAdmin(branch).stream()
                .filter(m -> category == null || category.equals(m.getCategoryId()))
                .filter(
                        m ->
                                switch (filter) {
                                    case "AVAILABLE" ->
                                            !m.isHidden()
                                                    && m.getStockStatus() == StockStatus.AVAILABLE;
                                    case "OUT_OF_STOCK" ->
                                            m.getStockStatus() == StockStatus.OUT_OF_STOCK;
                                    case "HIDDEN" -> m.isHidden();
                                    case "PRICE_OVERRIDDEN" -> m.getOverridePrice() != null;
                                    case "BRANCH_ONLY" -> m.isBranchSpecific();
                                    case "ALL" -> true;
                                    default ->
                                            throw new IllegalArgumentException(
                                                    "Bộ lọc thực đơn không hợp lệ.");
                                })
                .limit(limit)
                .map(this::menuRow)
                .toList();
    }

    private Map<String, Object> menuRow(BranchMenuItemResponse m) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", m.getDishId());
        row.put("name", trim(m.getDishName(), 100));
        row.put("category", trim(m.getCategoryName(), 100));
        row.put("effectivePrice", m.getEffectivePrice());
        row.put("basePrice", m.getBasePrice());
        row.put("hidden", m.isHidden());
        row.put("stock", m.getStockStatus());
        row.put("priceOverridden", m.getOverridePrice() != null);
        row.put("branchOnly", m.isBranchSpecific());
        return row;
    }

    private com.group.restaurant.models.Dish checkDish(Scope s, Long dish) {
        return Optional.ofNullable(dish)
                .flatMap(dishes::findById)
                .filter(d -> d.getRestaurant().getId().equals(s.restaurant()))
                .orElseThrow(
                        () ->
                                new IllegalArgumentException(
                                        "Không tìm thấy món trong phạm vi được phép."));
    }

    private Map<String, Object> dishDetails(Scope s, Long dish, Long branch) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (!s.manager() || branch != null) {
            var menu =
                    menus.getMenuOverviewForAdmin(s.branch(branch)).stream()
                            .filter(m -> Objects.equals(dish, m.getDishId()))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new IllegalArgumentException(
                                                    "Không tìm thấy món trong phạm vi được phép."));
            row.putAll(menuRow(menu));
            row.put("description", trim(menu.getDescription(), 400));
        } else {
            var entity = checkDish(s, dish);
            row.put("id", entity.getId());
            row.put("name", trim(entity.getName(), 100));
            row.put("basePrice", entity.getBasePrice());
            row.put("description", trim(entity.getDescription(), 400));
        }
        row.put(
                "options",
                options.getDishOptionGroupsByDish(dish).stream()
                        .limit(20)
                        .map(
                                group ->
                                        Map.of(
                                                "name",
                                                trim(group.getOptionGroupName(), 100),
                                                "minSelect",
                                                group.getMinSelect(),
                                                "maxSelect",
                                                group.getMaxSelect()))
                        .toList());
        return row;
    }

    private List<PromotionResponse> promotionPool(Scope s, Long branch) {
        if (!s.manager()) return promotions.getActivePromotionsByBranch(s.branch(branch));
        if (branch != null) s.branch(branch);
        return promotionRows.findByRestaurantId(s.restaurant()).stream()
                .map(p -> promotions.getPromotionById(p.getId()))
                .filter(
                        p ->
                                branch == null
                                        || Boolean.TRUE.equals(p.getAllBranches())
                                        || p.getBranchIds().contains(branch))
                .toList();
    }

    List<PromotionResponse> matches(Scope s, JsonNode args) {
        Long id = id(args, "promotionId");
        String code = args.path("code").asText().strip();
        if (id == null && code.isBlank())
            throw new IllegalArgumentException("Cần ID hoặc mã khuyến mãi.");
        if (s.manager() && id(args, "branchId") == null) {
            if (id != null)
                return promotionRows.findByIdAndRestaurantId(id, s.restaurant()).stream()
                        .filter(p -> code.isBlank() || code.equalsIgnoreCase(p.getCode()))
                        .map(p -> promotions.getPromotionById(p.getId()))
                        .toList();
            return promotionRows.findByRestaurantIdAndCodeIgnoreCase(s.restaurant(), code).stream()
                    .map(p -> promotions.getPromotionById(p.getId()))
                    .toList();
        }
        return promotionPool(s, id(args, "branchId")).stream()
                .filter(
                        p ->
                                (id == null || id.equals(p.getId()))
                                        && (code.isBlank() || code.equalsIgnoreCase(p.getCode())))
                .toList();
    }

    List<PromotionResponse> matchPromotionForProposal(Scope scope, String identifier) {
        String compact = identifier.replaceAll("\\s+", "");
        return promotionRows.findByRestaurantId(scope.restaurant()).stream()
                .filter(
                        p ->
                                identifier.equals(AiAssistantService.fold(p.getName()))
                                        || (p.getCode() != null
                                                && compact.equals(
                                                        AiAssistantService.fold(p.getCode())
                                                                .replaceAll("\\s+", ""))))
                .map(p -> promotions.getPromotionById(p.getId()))
                .toList();
    }

    List<Map<String, Object>> listPromotions(Scope s, JsonNode args) {
        String filter = filter(args, s.manager() ? "ALL" : "ACTIVE");
        if (!s.manager() && (filter.equals("UPCOMING") || filter.equals("EXPIRED")))
            throw new IllegalArgumentException(
                    "Quản lý chi nhánh chỉ được xem khuyến mãi đang áp dụng.");
        var today = today();
        int days = bound(args, "expiringWithinDays", 7, 365);
        int percent = bound(args, "nearLimitPercent", 80, 100);
        String search = args.path("search").asText().toLowerCase(Locale.ROOT);
        return promotionPool(s, id(args, "branchId")).stream()
                .filter(
                        p ->
                                (p.getName() + " " + Objects.toString(p.getCode(), ""))
                                        .toLowerCase(Locale.ROOT)
                                        .contains(search))
                .filter(
                        p -> {
                            boolean active =
                                    p.getStatus() == PromotionStatus.ACTIVE
                                            && !p.getStartDate().isAfter(today)
                                            && !p.getEndDate().isBefore(today);
                            return switch (filter) {
                                case "ACTIVE" -> active;
                                case "EXPIRING_SOON" ->
                                        active && !p.getEndDate().isAfter(today.plusDays(days));
                                case "NEAR_USAGE_LIMIT" ->
                                        active
                                                && p.getUsageLimit() != null
                                                && usedPercent(p) >= percent;
                                case "UPCOMING" -> p.getStartDate().isAfter(today);
                                case "EXPIRED" -> p.getEndDate().isBefore(today);
                                case "ALL" -> true;
                                default ->
                                        throw new IllegalArgumentException(
                                                "Bộ lọc khuyến mãi không hợp lệ.");
                            };
                        })
                .sorted(Comparator.comparing(PromotionResponse::getEndDate))
                .limit(bound(args, "limit", 20, 30))
                .map(this::promotionRow)
                .toList();
    }

    Map<String, Object> promotionRow(PromotionResponse p) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", p.getId());
        row.put("name", trim(p.getName(), 100));
        row.put("code", p.getCode());
        row.put("startDate", p.getStartDate());
        row.put("endDate", p.getEndDate());
        row.put("status", p.getStatus());
        row.put("usageLimit", p.getUsageLimit());
        row.put("usageCount", p.getUsageCount());
        row.put(
                "remaining",
                p.getUsageLimit() == null
                        ? null
                        : Math.max(0, p.getUsageLimit() - p.getUsageCount()));
        row.put("usedPercent", p.getUsageLimit() == null ? null : usedPercent(p));
        row.put("daysLeft", Math.max(0, ChronoUnit.DAYS.between(today(), p.getEndDate())));
        row.put("allBranches", p.getAllBranches());
        return row;
    }

    List<String> branchNames(Scope s, long id, boolean all) {
        if (all) return List.copyOf(s.branches().values());
        return promotionBranches.findByPromotionId(id).stream()
                .map(p -> p.getBranch().getId())
                .filter(s.branches()::containsKey)
                .map(s.branches()::get)
                .toList();
    }

    private static long usedPercent(PromotionResponse p) {
        return p.getUsageLimit() == 0 ? 100 : 100L * p.getUsageCount() / p.getUsageLimit();
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
    }

    private static String filter(JsonNode args, String fallback) {
        return args.path("filter").asText(fallback).toUpperCase(Locale.ROOT);
    }

    private static int bound(JsonNode args, String key, int fallback, int max) {
        return Math.clamp(args.path(key).asInt(fallback), 1, max);
    }

    private static Long id(JsonNode args, String key) {
        var value = args.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0)
            throw new IllegalArgumentException("ID không hợp lệ.");
        return value.longValue();
    }

    private static String trim(String value, int max) {
        return value == null
                ? ""
                : value.length() > max ? value.substring(0, max) + " (đã cắt)" : value;
    }

    private static void requireManager(Scope s) {
        if (!s.manager())
            throw new IllegalArgumentException("Chỉ Quản trị nhà hàng có quyền dùng công cụ này.");
    }

    List<BranchMenuItemResponse> priceMenu(Scope scope, long branch) {
        requireManager(scope);
        return menus.getMenuOverviewForAdmin(scope.branch(branch));
    }

    List<AiAssistantService.DishAttachment> attachments(
            Scope scope, List<AiAssistantService.DishReference> references) {
        var result = new ArrayList<AiAssistantService.DishAttachment>();
        Map<Long, List<BranchMenuItemResponse>> branchMenus = new HashMap<>();
        for (var reference : references) {
            var branch = reference.branchId();
            if (branch != null) {
                if (!scope.branches().containsKey(branch)) continue;
                branchMenus.computeIfAbsent(branch, menus::getMenuOverviewForAdmin).stream()
                        .filter(d -> d.getDishId().equals(reference.id()))
                        .findFirst()
                        .ifPresent(
                                d ->
                                        result.add(
                                                new AiAssistantService.DishAttachment(
                                                        reference.id(),
                                                        d.getDishName(),
                                                        d.getCategoryName(),
                                                        d.getImageUrl(),
                                                        Boolean.TRUE.equals(d.getAiImage()),
                                                        d.getEffectivePrice(),
                                                        Boolean.TRUE.equals(d.getSoldByWeight()),
                                                        branch)));
            } else if (scope.manager()) {
                dishes.findById(reference.id())
                        .filter(
                                d ->
                                        d.getRestaurant().getId().equals(scope.restaurant())
                                                && (d.getBranch() == null
                                                        || scope.branches()
                                                                .containsKey(
                                                                        d.getBranch().getId())))
                        .ifPresent(
                                d ->
                                        result.add(
                                                new AiAssistantService.DishAttachment(
                                                        reference.id(),
                                                        d.getName(),
                                                        d.getCategory() == null
                                                                ? null
                                                                : d.getCategory().getName(),
                                                        d.getImageUrl(),
                                                        d.isAiImage(),
                                                        d.getBasePrice(),
                                                        Boolean.TRUE.equals(d.getSoldByWeight()),
                                                        null)));
            }
        }
        return result;
    }
}

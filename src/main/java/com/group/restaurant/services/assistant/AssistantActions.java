package com.group.restaurant.services.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.models.Promotion;
import com.group.restaurant.repositories.AccountRepository;
import com.group.restaurant.repositories.PromotionRepository;
import com.group.restaurant.services.DishOverrideService;
import com.group.restaurant.services.PromotionService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class AssistantActions {
    private static final String TYPE = "PROMOTION_USAGE_LIMIT";
    private static final String PRICE = "BRANCH_DISH_PRICE";
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final AccountRepository accounts;
    private final PromotionRepository promotions;
    private final PromotionService service;
    private final DishOverrideService dishOverrides;

    @Value("${assistant.promotion.max-usage-limit:100000}")
    private int maxLimit;

    @Value("${assistant.promotion.max-increase-factor:10}")
    private int maxIncrease;

    @Value("${assistant.pending-ttl-seconds:300}")
    private long ttl;

    public record Preview(
            String name,
            String code,
            Integer oldLimit,
            int newLimit,
            int usageCount,
            boolean allBranches,
            List<String> branches,
            String endDate) {}

    public record PricePreview(
            String name,
            String branchName,
            BigDecimal oldPrice,
            BigDecimal newPrice,
            boolean soldByWeight) {}

    public record Card(
            String id,
            String type,
            String title,
            Object preview,
            Instant expiresAt,
            String status,
            String resultMessage) {
        public Card(String id, String type, String title, Object preview, Instant expiresAt) {
            this(id, type, title, preview, expiresAt, "PENDING", null);
        }
    }

    java.util.Optional<Card> findCard(long restaurant, long account, String id) {
        return jdbc.sql(
                        """
            select action_type, preview_json, expires_at, status, result_message
            from ai_pending_action where id=:id and restaurant_id=:r and account_id=:a
            and action_type in (:promotion,:price)
            """)
                .param("id", id)
                .param("r", restaurant)
                .param("a", account)
                .param("promotion", TYPE)
                .param("price", PRICE)
                .query(
                        (rs, n) -> {
                            var expires = rs.getTimestamp(3).toInstant();
                            String status = rs.getString(4);
                            if ("PENDING".equals(status) && !expires.isAfter(Instant.now()))
                                status = "EXPIRED";
                            String type = rs.getString(1);
                            return new Card(
                                    id,
                                    type,
                                    PRICE.equals(type)
                                            ? "Đổi giá món tại chi nhánh"
                                            : "Đổi giới hạn lượt sử dụng",
                                    read(rs.getString(2)),
                                    expires,
                                    status,
                                    rs.getString(5));
                        })
                .optional();
    }

    public record Result(String status, String message, Object promotion) {}

    private record Payload(int oldLimit, int newLimit, int promotionVersion) {}

    private record PricePayload(long branch, BigDecimal oldPrice, BigDecimal newPrice) {}

    private record Pending(
            long target, String status, Instant expiresAt, String payload, String type) {}

    @Transactional
    public Card propose(
            long restaurant, long account, long target, int limit, List<String> branches) {
        var row =
                promotions
                        .findByIdAndRestaurantId(target, restaurant)
                        .orElseThrow(
                                () -> new IllegalArgumentException("Không tìm thấy khuyến mãi."));
        validate(row, limit);
        var preview =
                new Preview(
                        row.getName(),
                        row.getCode(),
                        row.getUsageLimit(),
                        limit,
                        row.getUsageCount(),
                        row.isAllBranches(),
                        branches,
                        row.getEndDate().toString());
        return insert(
                restaurant,
                account,
                target,
                TYPE,
                "Đổi giới hạn lượt sử dụng",
                preview,
                new Payload(row.getUsageLimit(), limit, row.getVersion()));
    }

    @Transactional
    public Card proposePrice(
            long restaurant, long account, long target, long branch, PricePreview preview) {
        return insert(
                restaurant,
                account,
                target,
                PRICE,
                "Đổi giá món tại chi nhánh",
                preview,
                new PricePayload(branch, preview.oldPrice(), preview.newPrice()));
    }

    private Card insert(
            long restaurant,
            long account,
            long target,
            String type,
            String title,
            Object preview,
            Object payload) {
        accounts.findForNotificationUpdate(account).orElseThrow();
        var now = Instant.now();
        jdbc.sql(
                        """
            update ai_pending_action set status='EXPIRED', resolved_at=:now
            where restaurant_id=:r and account_id=:a and status='PENDING' and expires_at<=:now
            """)
                .param("now", java.sql.Timestamp.from(now))
                .param("r", restaurant)
                .param("a", account)
                .update();
        long count =
                jdbc.sql(
                                """
            select count(*) from ai_pending_action
            where restaurant_id=:r and account_id=:a and status='PENDING'
            """)
                        .param("r", restaurant)
                        .param("a", account)
                        .query(Long.class)
                        .single();
        if (count >= 5) throw new IllegalArgumentException("Bạn đã có 5 yêu cầu chờ xác nhận.");
        var id = UUID.randomUUID().toString();
        var expires = now.plusSeconds(ttl);
        jdbc.sql(
                        """
            insert into ai_pending_action(id, restaurant_id, account_id, action_type, target_id,
              payload_json, preview_json, status, created_at, expires_at)
            values (:id,:r,:a,:type,:target,:payload,:preview,'PENDING',:now,:expires)
            """)
                .param("id", id)
                .param("r", restaurant)
                .param("a", account)
                .param("type", type)
                .param("target", target)
                .param("payload", encode(payload))
                .param("preview", encode(preview))
                .param("now", java.sql.Timestamp.from(now))
                .param("expires", java.sql.Timestamp.from(expires))
                .update();
        return new Card(id, type, title, preview, expires);
    }

    private void validate(Promotion row, int limit) {
        Integer old = row.getUsageLimit();
        if (old == null)
            throw new IllegalArgumentException(
                    "Khuyến mãi không giới hạn lượt. Hãy sửa tại trang Khuyến mãi.");
        if (limit < 0
                || limit < row.getUsageCount()
                || limit > maxLimit
                || limit == old
                || (limit > old && limit > (long) old * maxIncrease))
            throw new IllegalArgumentException(
                    "Giới hạn mới phải khác giới hạn cũ, không nhỏ hơn lượt đã dùng và nằm trong mức cho phép.");
    }

    @Transactional
    public Result resolve(long restaurant, long account, UUID id, boolean confirm) {
        var row =
                jdbc.sql(
                                """
            select target_id,status,expires_at,payload_json,action_type from ai_pending_action
            where id=:id and restaurant_id=:r and account_id=:a and action_type in (:promotion,:price) for update
            """)
                        .param("id", id.toString())
                        .param("r", restaurant)
                        .param("a", account)
                        .param("promotion", TYPE)
                        .param("price", PRICE)
                        .query(
                                (rs, n) ->
                                        new Pending(
                                                rs.getLong(1),
                                                rs.getString(2),
                                                rs.getTimestamp(3).toInstant(),
                                                rs.getString(4),
                                                rs.getString(5)))
                        .optional()
                        .orElseThrow(
                                () ->
                                        new ResponseStatusException(
                                                HttpStatus.NOT_FOUND, "Không tìm thấy yêu cầu."));
        if (!row.status().equals("PENDING"))
            return new Result(row.status(), "Yêu cầu đã được xử lý.", null);
        Result result;
        if (!row.expiresAt().isAfter(Instant.now()))
            result = new Result("EXPIRED", "Yêu cầu đã hết hạn.", null);
        else if (!confirm) result = new Result("CANCELLED", "Đã hủy yêu cầu.", null);
        else result = apply(restaurant, row);
        jdbc.sql(
                        """
            update ai_pending_action set status=:status, result_message=:message, resolved_at=CURRENT_TIMESTAMP(6)
            where id=:id and restaurant_id=:r and account_id=:a and status='PENDING'
            """)
                .param("status", result.status())
                .param("message", result.message())
                .param("id", id.toString())
                .param("r", restaurant)
                .param("a", account)
                .update();
        return result;
    }

    private Result apply(long restaurant, Pending row) {
        var failed = new Result("FAILED", "Dữ liệu đã thay đổi, hãy yêu cầu lại.", null);
        if (PRICE.equals(row.type())) {
            var price = json.convertValue(read(row.payload()), PricePayload.class);
            return dishOverrides.changeBranchPrice(
                            restaurant,
                            price.branch(),
                            row.target(),
                            price.oldPrice(),
                            price.newPrice())
                    ? new Result("CONFIRMED", "Đã cập nhật giá bán tại chi nhánh.", null)
                    : failed;
        }
        var payload = json.convertValue(read(row.payload()), Payload.class);
        var current = promotions.findByIdAndRestaurantId(row.target(), restaurant).orElse(null);
        if (current == null
                || current.getVersion() != payload.promotionVersion()
                || !Objects.equals(current.getUsageLimit(), payload.oldLimit())) return failed;
        try {
            validate(current, payload.newLimit());
        } catch (IllegalArgumentException failure) {
            return failed;
        }
        if (!service.updateUsageLimit(
                restaurant,
                row.target(),
                payload.promotionVersion(),
                payload.oldLimit(),
                payload.newLimit())) return failed;
        return new Result(
                "CONFIRMED",
                "Đã cập nhật giới hạn lượt sử dụng.",
                java.util.Map.of(
                        "id",
                        row.target(),
                        "name",
                        current.getName(),
                        "usageLimit",
                        payload.newLimit()));
    }

    private com.fasterxml.jackson.databind.JsonNode read(String value) {
        try {
            return json.readTree(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Invalid action payload");
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Invalid action payload");
        }
    }
}

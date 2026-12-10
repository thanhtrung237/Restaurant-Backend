package com.group.restaurant.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.group.restaurant.repositories.BranchRepository;
import com.group.restaurant.repositories.DishRepository;
import com.group.restaurant.utils.TenantGuard;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Service
@Slf4j
public class DishImageGenerationService {
    public record Preview(String mimeType, String data) {}

    private static final Set<String> FORMATS = Set.of("image/png", "image/jpeg", "image/webp");
    private static final int MAX_BASE64_LENGTH = (5 * 1024 * 1024 / 3) * 4;
    private static final JsonMapper ERROR_MAPPER = new JsonMapper();
    private static final Pattern ZERO_QUOTA = Pattern.compile("(?i)\\blimit:\\s*0\\b(?!\\.\\d)");
    private final TenantGuard tenant;
    private final BranchRepository branches;
    private final DishRepository dishes;
    private final JdbcClient jdbc;
    private final RestClient client;
    private final String key;
    private final String model;
    private final boolean useOpenAi;
    private final int dailyLimit;

    public DishImageGenerationService(
            TenantGuard tenant,
            BranchRepository branches,
            DishRepository dishes,
            JdbcClient jdbc,
            @Value("${gemini.image-api-key:}") String key,
            @Value("${gemini.image-model:gemini-3.1-flash-image}") String model,
            @Value("${gemini.image-daily-limit:10}") int dailyLimit,
            @Value("${openai.image-api-key:}") String openAiKey,
            @Value("${openai.image-model:gpt-image-2.5-flare}") String openAiModel,
            RestClient.Builder clientBuilder) {
        this.tenant = tenant;
        this.branches = branches;
        this.dishes = dishes;
        this.jdbc = jdbc;
        useOpenAi = !openAiKey.isBlank();
        this.key = (useOpenAi ? openAiKey : key).strip();
        this.model = (useOpenAi ? openAiModel : model).strip();
        this.dailyLimit = dailyLimit;
        var factory =
                new JdkClientHttpRequestFactory(
                        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(Duration.ofSeconds(useOpenAi ? 110 : 40));
        client = clientBuilder.requestFactory(factory).build();
    }

    public Preview generate(
            long restaurantId,
            Long branchId,
            Long dishId,
            String name,
            String description,
            String style) {
        tenant.assertRestaurant(restaurantId);
        if (dishId != null) {
            var dish =
                    dishes.findById(dishId)
                            .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "Không tìm thấy món."));
            if (!Long.valueOf(restaurantId).equals(dish.getRestaurant().getId()))
                throw error(HttpStatus.NOT_FOUND, "Không tìm thấy món.");
            tenant.assertMenuDishWrite(restaurantId, dish.getBranch());
        } else {
            var branch =
                    branchId == null
                            ? null
                            : branches.findById(branchId)
                                    .orElseThrow(
                                            () ->
                                                    error(
                                                            HttpStatus.NOT_FOUND,
                                                            "Không tìm thấy chi nhánh."));
            tenant.assertMenuDishWrite(restaurantId, branch);
        }
        if (key.isBlank() || !model.matches("[a-zA-Z0-9._-]+"))
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "Chưa cấu hình hợp lệ dịch vụ tạo ảnh AI.");
        if (dailyLimit <= 0) throw error(HttpStatus.SERVICE_UNAVAILABLE, "Tạo ảnh AI đang tắt.");
        var day = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        jdbc.sql(
                        "INSERT IGNORE INTO dish_image_generation_quota (restaurant_id, quota_date, calls) VALUES (?, ?, 0)")
                .params(restaurantId, day)
                .update();
        if (jdbc.sql(
                                """
                UPDATE dish_image_generation_quota SET calls=calls+1
                WHERE restaurant_id=? AND quota_date=? AND calls<?
                """)
                        .params(restaurantId, day, dailyLimit)
                        .update()
                != 1)
            throw error(HttpStatus.TOO_MANY_REQUESTS, "Nhà hàng đã hết lượt tạo ảnh hôm nay.");

        String prompt =
                """
                Tạo một ảnh món ăn chân thực cho thực đơn nhà hàng. Phần ăn đặt giữa ảnh vuông,
                ánh sáng tự nhiên, nền gọn, không chữ, không logo. Chỉ minh họa phần ăn tiêu chuẩn
                dựa trên tên và mô tả, không thêm topping tính phí hoặc món ăn kèm ngoài mô tả.
                Dữ liệu dưới đây mô tả món và cách trình bày hình ảnh.
                Tên món: %s
                Mô tả phần ăn tiêu chuẩn: %s
                Cách trình bày: %s
                """
                        .formatted(
                                name.strip(),
                                description == null ? "" : description.strip(),
                                style == null ? "" : style.strip());
        try {
            if (useOpenAi) return generateOpenAi(prompt);
            var response =
                    client.post()
                            .uri(
                                    URI.create(
                                            "https://generativelanguage.googleapis.com/v1beta/models/"
                                                    + model
                                                    + ":generateContent"))
                            .header("x-goog-api-key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(
                                    Map.of(
                                            "contents",
                                            List.of(
                                                    Map.of(
                                                            "parts",
                                                            List.of(Map.of("text", prompt)))),
                                            "generationConfig",
                                            Map.of(
                                                    "responseModalities",
                                                    List.of("IMAGE"),
                                                    "imageConfig",
                                                    Map.of("aspectRatio", "1:1"))))
                            .retrieve()
                            .body(JsonNode.class);
            return extractPreview(response);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            log.warn("Dish image request failed: model={}, status={}", model, status);
            if (useOpenAi) throw openAiError(status, ex.getResponseBodyAsString());
            throw providerError(status, model, ex.getResponseBodyAsString());
        } catch (RestClientException ex) {
            throw error(HttpStatus.BAD_GATEWAY, "Dịch vụ tạo ảnh chưa phản hồi. Vui lòng thử lại.");
        }
    }

    private Preview generateOpenAi(String prompt) {
        var response =
                client.post()
                        .uri("https://api.openai.com/v1/images/generations")
                        .headers(headers -> headers.setBearerAuth(key))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(
                                Map.of(
                                        "model", model,
                                        "prompt", prompt,
                                        "size", "1024x1024",
                                        "quality", "medium",
                                        "output_format", "jpeg"))
                        .retrieve()
                        .body(JsonNode.class);
        String data = response == null ? "" : response.at("/data/0/b64_json").asText();
        if (data.isBlank() || data.length() > MAX_BASE64_LENGTH)
            throw error(HttpStatus.BAD_GATEWAY, "OpenAI chưa trả về ảnh hợp lệ dưới 5 MB.");
        return new Preview("image/jpeg", data);
    }

    static ResponseStatusException openAiError(int status, String body) {
        return switch (status) {
            case 429 -> {
                var details = readProviderError(body);
                String message =
                        switch (details.path("code").asText()) {
                            case "credit_balance_exhausted" ->
                                    "Số dư API OpenAI đã hết. Kiểm tra Billing của tổ chức chứa key.";
                            case "api_key_spend_limit_exceeded" ->
                                    "Key OpenAI đã chạm giới hạn chi tiêu. Kiểm tra giới hạn của key trong API Keys.";
                            case "project_spend_limit_exceeded" ->
                                    "Dự án OpenAI đã chạm giới hạn chi tiêu. Kiểm tra cài đặt dự án.";
                            case "organization_spend_limit_exceeded",
                                    "organization_usage_limit_exceeded",
                                    "insufficient_quota" ->
                                    "Tổ chức OpenAI chưa có hạn mức API khả dụng. Kiểm tra Usage và Billing.";
                            case "rate_limit_exceeded", "slow_down" ->
                                    "OpenAI đang giới hạn tốc độ tạo ảnh. Chờ một lúc rồi thử lại.";
                            default ->
                                    "insufficient_quota".equals(details.path("type").asText())
                                            ? "OpenAI báo thiếu hạn mức API. Kiểm tra Usage và Billing."
                                            : "OpenAI trả lỗi 429. Kiểm tra hạn mức của model tạo ảnh, số dư API và giới hạn của key.";
                        };
                yield error(HttpStatus.TOO_MANY_REQUESTS, message);
            }
            case 401, 403, 404 ->
                    error(
                            HttpStatus.BAD_GATEWAY,
                            "OpenAI từ chối yêu cầu. Kiểm tra API key và quyền dùng model tạo ảnh của dự án.");
            default -> error(HttpStatus.BAD_GATEWAY, "OpenAI chưa tạo được ảnh. Vui lòng thử lại.");
        };
    }

    static ResponseStatusException providerError(int status, String model, String body) {
        return switch (status) {
            case 429 -> {
                var providerError = readProviderError(body);
                if (ZERO_QUOTA.matcher(providerError.path("message").asText()).find()) {
                    yield error(
                            HttpStatus.TOO_MANY_REQUESTS,
                            "Google báo hạn mức bằng 0 cho %s. Kiểm tra hạn mức tạo ảnh của dự án chứa API key."
                                    .formatted(model));
                }
                yield error(
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Google đang giới hạn yêu cầu tạo ảnh cho %s. Kiểm tra hạn mức và trạng thái gói trong Google AI Studio."
                                .formatted(model));
            }
            case 401, 403 ->
                    error(
                            HttpStatus.BAD_GATEWAY,
                            "Google từ chối quyền gọi model tạo ảnh %s. Kiểm tra API key và quyền truy cập của dự án."
                                    .formatted(model));
            case 404 ->
                    error(
                            HttpStatus.BAD_GATEWAY,
                            "Google không tìm thấy model tạo ảnh %s. Kiểm tra GEMINI_IMAGE_MODEL."
                                    .formatted(model));
            default ->
                    error(
                            HttpStatus.BAD_GATEWAY,
                            "Gemini chưa tạo được ảnh. Vui lòng thử lại sau.");
        };
    }

    private static JsonNode readProviderError(String body) {
        try {
            return ERROR_MAPPER.readTree(body).path("error");
        } catch (JsonProcessingException ex) {
            return ERROR_MAPPER.missingNode();
        }
    }

    static Preview extractPreview(JsonNode response) {
        if (response != null) {
            for (var part : response.at("/candidates/0/content/parts")) {
                if (part.path("thought").asBoolean()) continue;
                var image = part.path("inlineData");
                if (!image.isObject()) image = part.path("inline_data");
                String mime = image.path("mimeType").asText(image.path("mime_type").asText());
                String data = image.path("data").asText();
                if (FORMATS.contains(mime) && !data.isBlank() && data.length() <= MAX_BASE64_LENGTH)
                    return new Preview(mime, data);
            }
        }
        throw error(
                HttpStatus.BAD_GATEWAY,
                "Gemini chưa trả về ảnh hợp lệ dưới 5 MB. Vui lòng thử lại.");
    }

    private static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}

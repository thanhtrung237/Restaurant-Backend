package com.group.restaurant.services;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.repositories.BranchRepository;
import com.group.restaurant.repositories.DishRepository;
import com.group.restaurant.utils.TenantGuard;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

class DishImageGenerationServiceTest {
    @Test
    void distinguishesOpenAiCreditsKeyLimitAndRequestRate() {
        assertThat(
                        DishImageGenerationService.openAiError(
                                        429, "{\"error\":{\"code\":\"credit_balance_exhausted\"}}")
                                .getReason())
                .contains("Số dư API OpenAI đã hết");
        assertThat(
                        DishImageGenerationService.openAiError(
                                        429,
                                        "{\"error\":{\"code\":\"api_key_spend_limit_exceeded\"}}")
                                .getReason())
                .contains("Key OpenAI đã chạm giới hạn");
        assertThat(
                        DishImageGenerationService.openAiError(
                                        429, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}")
                                .getReason())
                .contains("giới hạn tốc độ");
    }

    @Test
    void sendsImageRequestToOpenAiAndReturnsJpegPreview() {
        var jdbc = mock(JdbcClient.class);
        var statement = mock(JdbcClient.StatementSpec.class, RETURNS_SELF);
        when(jdbc.sql(anyString())).thenReturn(statement);
        when(statement.update()).thenReturn(1);
        var mockBuilder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(mockBuilder).build();
        var client = mock(RestClient.Builder.class, RETURNS_SELF);
        when(client.build()).thenReturn(mockBuilder.build());
        var service =
                new DishImageGenerationService(
                        mock(TenantGuard.class),
                        mock(BranchRepository.class),
                        mock(DishRepository.class),
                        jdbc,
                        "gemini-test-key",
                        "test-image",
                        10,
                        "openai-test-key",
                        "gpt-image-2.5-flare",
                        client);
        server.expect(requestTo("https://api.openai.com/v1/images/generations"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer openai-test-key"))
                .andExpect(jsonPath("$.model").value("gpt-image-2.5-flare"))
                .andExpect(jsonPath("$.output_format").value("jpeg"))
                .andRespond(
                        withSuccess(
                                "{\"data\":[{\"b64_json\":\"YWJj\"}]}",
                                MediaType.APPLICATION_JSON));

        assertThat(service.generate(1, null, null, "Phở bò", "", ""))
                .isEqualTo(new DishImageGenerationService.Preview("image/jpeg", "YWJj"));
        server.verify();
    }

    @Test
    void distinguishesZeroProviderQuotaFromOtherRateLimits() {
        var unavailable =
                DishImageGenerationService.providerError(
                        429,
                        "test-image",
                        """
                        {"error":{"message":"Quota exceeded, limit: 0, project: private-id"}}
                        """);
        assertThat(unavailable.getStatusCode().value()).isEqualTo(429);
        assertThat(unavailable.getReason()).contains("hạn mức bằng 0", "test-image");
        assertThat(unavailable.getReason()).doesNotContain("private-id");

        var rateLimited = DishImageGenerationService.providerError(429, "test-image", "");
        assertThat(rateLimited.getReason()).contains("đang giới hạn").doesNotContain("bằng 0");
    }

    @Test
    void returnsFinalImageAndSkipsThoughtParts() throws Exception {
        var response =
                new ObjectMapper()
                        .readTree(
                                """
                {"candidates":[{"content":{"parts":[
                  {"thought":true,"inlineData":{"mimeType":"image/png","data":"AAAA"}},
                  {"text":"Preview"},
                  {"inlineData":{"mimeType":"image/jpeg","data":"YWJj"}}
                ]}}]}
                """);
        assertThat(DishImageGenerationService.extractPreview(response))
                .isEqualTo(new DishImageGenerationService.Preview("image/jpeg", "YWJj"));
    }

    @Test
    void rejectsNonImageResponse() throws Exception {
        var response =
                new ObjectMapper()
                        .readTree(
                                """
                {"candidates":[{"content":{"parts":[{"text":"No image"}]}}]}
                """);
        assertThatThrownBy(() -> DishImageGenerationService.extractPreview(response))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectsOtherRestaurantBeforeQuotaAndProvider() {
        var tenant = mock(TenantGuard.class);
        var branches = mock(BranchRepository.class);
        var dishes = mock(DishRepository.class);
        var jdbc = mock(JdbcClient.class);
        doThrow(new AccessDeniedException("outside current restaurant"))
                .when(tenant)
                .assertRestaurant(2L);
        var service =
                new DishImageGenerationService(
                        tenant,
                        branches,
                        dishes,
                        jdbc,
                        "",
                        "test-image",
                        10,
                        "",
                        "",
                        RestClient.builder());

        assertThatThrownBy(() -> service.generate(2, null, null, "Cơm sườn", "", ""))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(branches, dishes, jdbc);
    }
}

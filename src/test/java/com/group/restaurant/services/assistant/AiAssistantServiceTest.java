package com.group.restaurant.services.assistant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.services.anomaly.LlmClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

class AiAssistantServiceTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AccountUserDetails user = mock(AccountUserDetails.class);
    private final AssistantTools tools = mock(AssistantTools.class);
    private final LlmClient llm = mock(LlmClient.class);
    private final AssistantActions actions = mock(AssistantActions.class);
    private final AiAssistantService service = new AiAssistantService(tools, actions, llm, json);
    private final AssistantTools.Scope scope =
            new AssistantTools.Scope(1, 1, true, Map.of(2L, "Quận 1"), 2L);

    @BeforeEach
    void configure() {
        ReflectionTestUtils.setField(service, "enabled", true);
        ReflectionTestUtils.setField(service, "model", "test");
        ReflectionTestUtils.setField(service, "maxSteps", 3);
        ReflectionTestUtils.setField(service, "maxCalls", 2);
        ReflectionTestUtils.setField(service, "timeout", 30);
        ReflectionTestUtils.setField(service, "rate", 8);
        ReflectionTestUtils.setField(service, "resultLimit", 1000);
        when(tools.scope(user, 2L)).thenReturn(scope);
        when(tools.declarations(scope))
                .thenReturn(
                        List.of(
                                Map.of("name", "list_accessible_branches"),
                                Map.of("name", AssistantTools.PROPOSE)));
    }

    @Test
    void readsBothMeaningsWithoutCallingGemini() {
        when(tools.read(eq(scope), eq("list_promotions"), any())).thenReturn(List.of());
        var reply = service.chat(user, request("Có khuyến mãi nào sắp hết?"));
        assertTrue(reply.answer().contains("Sắp hết hạn"));
        assertTrue(reply.answer().contains("Sắp hết lượt"));
        verify(tools, times(2)).read(eq(scope), eq("list_promotions"), any());
        verifyNoInteractions(llm, actions);
    }

    @Test
    void redirectsUnsupportedMenuAndPromotionCommandsWithoutCallingGemini() {
        assertTrue(
                service.chat(user, request("Hãy ẩn món bánh canh cua"))
                        .answer()
                        .contains("trang Thực đơn"));
        assertTrue(
                service.chat(user, request("Hãy xóa khuyến mãi đang chạy"))
                        .answer()
                        .contains("trang Khuyến mãi"));
        verifyNoInteractions(llm, actions);
    }

    @Test
    void preparesPromotionCardForChatCommandAndRequiresButtonConfirmation() {
        var promotion =
                com.group.restaurant.dtos.response.promotion.PromotionResponse.builder()
                        .id(12L)
                        .code("SUMMER2026")
                        .allBranches(true)
                        .build();
        var card =
                new AssistantActions.Card(
                        "preview",
                        "PROMOTION_USAGE_LIMIT",
                        "Đổi giới hạn",
                        Map.of(),
                        java.time.Instant.now());
        when(tools.matchPromotionForProposal(scope, "summer 2026")).thenReturn(List.of(promotion));
        when(tools.branchNames(scope, 12, true)).thenReturn(List.of("Quận 1"));
        when(actions.propose(1, 1, 12, 800, List.of("Quận 1"))).thenReturn(card);

        var reply = service.chat(user, request("Tăng mã SUMMER 2026 lên 800"));
        assertEquals(List.of(card), reply.pendingActions());
        assertTrue(reply.answer().contains("bấm **Xác nhận**"));
        assertTrue(service.chat(user, request("đúng")).answer().contains("bấm **Xác nhận**"));
        verify(actions).propose(1, 1, 12, 800, List.of("Quận 1"));
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(llm);
    }

    @Test
    void formatsNearlyExhaustedPromotionsFromActualUsage() {
        when(tools.read(eq(scope), eq("list_promotions"), any()))
                .thenReturn(
                        List.of(
                                Map.of(
                                        "name",
                                        "Happy Hour",
                                        "code",
                                        "HAPPY10",
                                        "remaining",
                                        13,
                                        "usageLimit",
                                        200,
                                        "usedPercent",
                                        93)));
        var reply = service.chat(user, request("Có khuyến mãi nào sắp hết lượt không?"));
        assertTrue(
                reply.answer().contains("**Happy Hour** (HAPPY10) · còn 13/200 lượt, đã dùng 93%"));
        verifyNoInteractions(llm, actions);
    }

    @Test
    void preservesModelPartsAndSkipsRepeatedCalls() throws Exception {
        JsonNode model =
                json.readTree(
                        """
            {"role":"model","parts":[{"functionCall":{"name":"list_accessible_branches","args":{}},"thoughtSignature":"signature"},{"functionCall":{"name":"list_accessible_branches","args":{}}}]}
            """);
        when(tools.read(eq(scope), eq("list_accessible_branches"), any()))
                .thenReturn(Map.of(2L, "Quận 1"));
        when(llm.assistantTurn(
                        anyString(),
                        anyList(),
                        anyList(),
                        eq(false),
                        any(Duration.class),
                        eq("test")))
                .thenReturn(model);
        when(llm.assistantTurn(
                        anyString(),
                        anyList(),
                        anyList(),
                        eq(true),
                        any(Duration.class),
                        eq("test")))
                .thenAnswer(
                        call -> {
                            List<JsonNode> history = call.getArgument(1);
                            assertEquals(model, history.get(1));
                            assertEquals(2, history.get(2).path("parts").size());
                            return json.readTree("{\"parts\":[{\"text\":\"Quận 1\"}]}");
                        });
        assertEquals("Quận 1", service.chat(user, request("Có chi nhánh nào?")).answer());
        verify(tools).read(eq(scope), eq("list_accessible_branches"), any());
    }

    @Test
    void ignoresProposalsWithoutAnExplicitRequestFromTheUser() throws Exception {
        var proposal =
                json.readTree(
                        """
            {"role":"model","parts":[{"functionCall":{"name":"propose_promotion_usage_limit_change","args":{"promotionId":3,"newLimit":999999}}}]}
            """);
        var answer = json.readTree("{\"parts\":[{\"text\":\"Chỉ tra cứu khuyến mãi.\"}]}");
        when(llm.assistantTurn(anyString(), anyList(), anyList(), anyBoolean(), any(), eq("test")))
                .thenReturn(proposal, answer);
        var reply = service.chat(user, request("Cho tôi xem khuyến mãi"));
        assertTrue(reply.pendingActions().isEmpty());
        verifyNoInteractions(actions);
    }

    @Test
    void upstreamFailureReturns503AndRateIsEnforced() throws Exception {
        ReflectionTestUtils.setField(service, "rate", 1);
        when(llm.assistantTurn(anyString(), anyList(), anyList(), anyBoolean(), any(), eq("test")))
                .thenThrow(new IllegalStateException("provider unavailable"));
        assertEquals(
                503,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.chat(user, request("Xem thực đơn")))
                        .getStatusCode()
                        .value());
        assertEquals(
                429,
                assertThrows(
                                ResponseStatusException.class,
                                () -> service.chat(user, request("Xem thực đơn")))
                        .getStatusCode()
                        .value());
    }

    @Test
    void usesPreviousDishQuestionAndVietnamesePriceForBranchProposal() throws Exception {
        when(tools.priceMenu(scope, 2))
                .thenReturn(
                        List.of(
                                com.group.restaurant.dtos.response.branch.BranchMenuItemResponse
                                        .builder()
                                        .dishId(6L)
                                        .dishName("Bánh canh cua")
                                        .effectivePrice(java.math.BigDecimal.valueOf(2000))
                                        .build()));
        var preview =
                new AssistantActions.PricePreview(
                        "Bánh canh cua",
                        "Quận 1",
                        java.math.BigDecimal.valueOf(2000),
                        java.math.BigDecimal.valueOf(10_000),
                        false);
        when(actions.proposePrice(1, 1, 6, 2, preview))
                .thenReturn(
                        new AssistantActions.Card(
                                "preview",
                                "BRANCH_DISH_PRICE",
                                "Đổi giá",
                                preview,
                                java.time.Instant.now()));
        var reply =
                service.chat(
                        user,
                        new AiAssistantService.Chat(
                                "bạn chỉnh giá bán lên thành 10.000 ở chi nhánh quận 1 giúp tôi",
                                List.of(
                                        new AiAssistantService.Message(
                                                "user", "Thông tin món bánh canh cua")),
                                new AiAssistantService.Context(2L),
                                null));
        assertEquals(preview, reply.pendingActions().getFirst().preview());
        verify(actions).proposePrice(1, 1, 6, 2, preview);
    }

    @Test
    void proposesPriceForTheMisspelledRequestWithNoSelectedBranch() {
        var allBranches =
                new AssistantTools.Scope(
                        1, 1, true, Map.of(2L, "Chi Nhánh Quận 1", 3L, "Bình Mỹ"), null);
        when(tools.scope(user, null)).thenReturn(allBranches);
        when(tools.priceMenu(allBranches, 2L))
                .thenReturn(
                        List.of(
                                com.group.restaurant.dtos.response.branch.BranchMenuItemResponse
                                        .builder()
                                        .dishId(6L)
                                        .dishName("bánh canh cua")
                                        .effectivePrice(java.math.BigDecimal.valueOf(30_000))
                                        .build(),
                                com.group.restaurant.dtos.response.branch.BranchMenuItemResponse
                                        .builder()
                                        .dishId(7L)
                                        .dishName("bánh canh")
                                        .effectivePrice(java.math.BigDecimal.valueOf(100_000))
                                        .build()));
        var preview =
                new AssistantActions.PricePreview(
                        "bánh canh cua",
                        "Chi Nhánh Quận 1",
                        java.math.BigDecimal.valueOf(30_000),
                        java.math.BigDecimal.valueOf(2_000),
                        false);
        var card =
                new AssistantActions.Card(
                        "preview",
                        "BRANCH_DISH_PRICE",
                        "Đổi giá",
                        preview,
                        java.time.Instant.now());
        when(actions.proposePrice(1, 1, 6, 2, preview)).thenReturn(card);
        String message = "tôi muốn chỉnh món ăn bánh canh cua của chi nhánh quận 1 thàn 2000";
        var reply = service.chat(user, new AiAssistantService.Chat(message, List.of(), null, null));
        assertEquals(List.of(card), reply.pendingActions());
        verify(actions).proposePrice(1, 1, 6, 2, preview);
        verifyNoMoreInteractions(actions);
        verifyNoInteractions(llm);
    }

    @Test
    void resumesPriceRequestWhenUserOnlySuppliesBranch() {
        when(tools.scope(user, null))
                .thenReturn(
                        new AssistantTools.Scope(1, 1, true, Map.of(2L, "Chi Nhánh Quận 1"), null));
        var noContext = new AssistantTools.Scope(1, 1, true, Map.of(2L, "Chi Nhánh Quận 1"), null);
        var dish =
                com.group.restaurant.dtos.response.branch.BranchMenuItemResponse.builder()
                        .dishId(6L)
                        .dishName("Bánh canh cua")
                        .effectivePrice(java.math.BigDecimal.valueOf(2000))
                        .build();
        when(tools.priceMenu(noContext, 2L)).thenReturn(List.of(dish));
        var preview =
                new AssistantActions.PricePreview(
                        "Bánh canh cua",
                        "Chi Nhánh Quận 1",
                        java.math.BigDecimal.valueOf(2000),
                        java.math.BigDecimal.valueOf(30000),
                        false);
        when(actions.proposePrice(1, 1, 6, 2, preview))
                .thenReturn(
                        new AssistantActions.Card(
                                "card",
                                "BRANCH_DISH_PRICE",
                                "Đổi giá",
                                preview,
                                java.time.Instant.now()));
        String initial = "chỉnh món bánh canh cua đó lên thành 30.000 được không";
        assertTrue(
                service.chat(user, new AiAssistantService.Chat(initial, List.of(), null, null))
                        .answer()
                        .contains("chi nhánh nào"));
        var followUp =
                new AiAssistantService.Chat(
                        "cho chi nhánh quận 1",
                        List.of(
                                new AiAssistantService.Message("user", initial),
                                new AiAssistantService.Message(
                                        "assistant", "Bạn muốn đổi giá tại chi nhánh nào?")),
                        null,
                        null);
        assertEquals(preview, service.chat(user, followUp).pendingActions().getFirst().preview());
        var full =
                new AiAssistantService.Chat(
                        "hãy chỉnh giá bán của món bánh cânh cua lên thành 30000 ở chi nhánh quận 1",
                        List.of(),
                        null,
                        null);
        assertEquals(preview, service.chat(user, full).pendingActions().getFirst().preview());
        verifyNoInteractions(llm);
    }

    private AiAssistantService.Chat request(String message) {
        return new AiAssistantService.Chat(
                message, List.of(), new AiAssistantService.Context(2L), null);
    }
}

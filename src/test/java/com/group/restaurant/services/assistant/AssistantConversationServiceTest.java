package com.group.restaurant.services.assistant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.models.Account;
import com.group.restaurant.repositories.AccountRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class AssistantConversationServiceTest {
    private final AccountUserDetails user = mock(AccountUserDetails.class);
    private final AccountUserDetails stranger = mock(AccountUserDetails.class);
    private final AssistantTools tools = mock(AssistantTools.class);
    private final AiAssistantService assistant = mock(AiAssistantService.class);
    private final AssistantActions actions = mock(AssistantActions.class);
    private AssistantConversationService history;
    private JdbcClient jdbc;

    @BeforeEach
    void setup() throws Exception {
        var dataSource =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        jdbc = JdbcClient.create(dataSource);
        for (String statement :
                Files.readString(Path.of("docs/sql/2026-12-09-ai-assistant-history.sql"))
                        .replace("meta_json JSON", "meta_json TEXT")
                        .split(";")) {
            if (!statement.isBlank()) jdbc.sql(statement).update();
        }
        var accounts = mock(AccountRepository.class);
        when(accounts.findForNotificationUpdate(anyLong()))
                .thenReturn(Optional.of(mock(Account.class)));
        when(tools.scope(user, null))
                .thenReturn(new AssistantTools.Scope(1, 2, true, Map.of(), null));
        when(tools.scope(stranger, null))
                .thenReturn(new AssistantTools.Scope(1, 3, true, Map.of(), null));
        history =
                new AssistantConversationService(
                        tools,
                        new AssistantConversationRepository(jdbc),
                        assistant,
                        actions,
                        accounts,
                        new ObjectMapper().findAndRegisterModules(),
                        new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
        ReflectionTestUtils.setField(history, "retentionDays", 90);
        ReflectionTestUtils.setField(history, "cleanup", true);
        ReflectionTestUtils.setField(history, "conversationLimit", 2);
        ReflectionTestUtils.setField(history, "messageLimit", 4);
        when(assistant.chat(eq(user), any())).thenReturn(reply());
    }

    @Test
    void createsLazilyRetainsContextAndIgnoresRetries() {
        assertTrue(history.list(user, null, 30).items().isEmpty());
        var request = send(null, "Một câu hỏi");
        var first = history.send(user, request);
        assertEquals(first, history.send(user, request));
        var id = UUID.fromString(first.conversationId());
        var follow = history.send(user, send(id, "Câu tiếp theo"));
        assertEquals(4, follow.assistantMessage().seq());
        verify(assistant)
                .chat(
                        eq(user),
                        argThat(
                                chat ->
                                        chat.history().size() == 2
                                                && chat.history()
                                                        .getFirst()
                                                        .content()
                                                        .equals("Một câu hỏi")));
        var newest = history.messages(user, id, null, 2);
        assertEquals(3, newest.nextBefore());
        assertEquals(1, history.messages(user, id, 3, 2).items().getFirst().seq());
        assertEquals(
                409,
                assertThrows(
                                ResponseStatusException.class,
                                () -> history.send(user, send(id, "Một câu nữa")))
                        .getStatusCode()
                        .value());
    }

    @Test
    void isolatesOwnerAndDeletesMessagesWithConversation() {
        var id = UUID.fromString(history.send(user, send(null, "Bí mật")).conversationId());
        assertTrue(history.list(stranger, null, 30).items().isEmpty());
        assertMissing(() -> history.messages(stranger, id, null, 50));
        assertMissing(() -> history.rename(stranger, id, "Đổi tên"));
        assertMissing(() -> history.delete(stranger, id));
        assertMissing(() -> history.send(stranger, send(id, "Gửi trái phép")));
        when(tools.scope(stranger, null))
                .thenReturn(new AssistantTools.Scope(4, 2, true, Map.of(), null));
        assertTrue(history.list(stranger, null, 30).items().isEmpty());
        assertMissing(() -> history.messages(stranger, id, null, 50));
        history.rename(user, id, "Tên mới");
        assertEquals("Tên mới", history.list(user, null, 50).items().getFirst().title());
        history.delete(user, id);
        assertEquals(0, jdbc.sql("select count(*) from ai_message").query(Integer.class).single());
    }

    @Test
    void savesErrorsAndExcludesFailedExchangeFromContext() {
        when(assistant.chat(eq(user), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Thử lại"))
                .thenReturn(reply());
        var error =
                assertThrows(
                        ResponseStatusException.class,
                        () -> history.send(user, send(null, "Câu lỗi")));
        assertEquals(503, error.getStatusCode().value());
        UUID id = UUID.fromString(history.list(user, null, 30).items().getFirst().id());
        assertEquals("ERROR", history.messages(user, id, null, 50).items().getLast().kind());
        history.send(user, send(id, "Câu mới"));
        verify(assistant, times(2)).chat(eq(user), argThat(chat -> chat.history().isEmpty()));
    }

    @Test
    void reloadsActionStatusAndSkipsMissingDishReferences() {
        var card = new AssistantActions.Card("action", "PRICE", "Đổi giá", Map.of(), Instant.now());
        var confirmed =
                new AssistantActions.Card(
                        card.id(),
                        card.type(),
                        card.title(),
                        card.preview(),
                        card.expiresAt(),
                        "CONFIRMED",
                        "Đã áp dụng");
        var reference = new AiAssistantService.DishReference(12, 5L);
        var attachment =
                new AiAssistantService.DishAttachment(
                        12, "Bánh canh cua", null, "/menu.png", false, null, false, 5L);
        when(assistant.chat(eq(user), any()))
                .thenReturn(
                        new AiAssistantService.Reply(
                                "Kết quả",
                                List.of(),
                                List.of(),
                                List.of(card),
                                List.of(reference),
                                List.of()));
        when(actions.findCard(1, 2, card.id()))
                .thenReturn(Optional.of(card), Optional.of(confirmed));
        when(tools.attachments(any(), eq(List.of(reference))))
                .thenReturn(List.of(attachment), List.of());

        var sent = history.send(user, send(null, "Đổi giá"));
        assertEquals(List.of(card), sent.assistantMessage().reply().pendingActions());
        assertEquals(List.of(attachment), sent.assistantMessage().reply().dishAttachments());
        var reloaded =
                history.messages(user, UUID.fromString(sent.conversationId()), null, 50)
                        .items()
                        .getLast()
                        .reply();
        assertEquals(List.of(confirmed), reloaded.pendingActions());
        assertTrue(reloaded.dishAttachments().isEmpty());
        verify(assistant).chat(eq(user), any());
    }

    @Test
    void prunesOldConversationsAndExpiresHistory() {
        history.send(user, send(null, "Một"));
        history.send(user, send(null, "Hai"));
        history.send(user, send(null, "Ba"));
        var page = history.list(user, null, 1);
        assertEquals("Ba", page.items().getFirst().title());
        assertEquals(
                "Hai",
                history.list(user, UUID.fromString(page.nextCursor()), 1)
                        .items()
                        .getFirst()
                        .title());
        jdbc.sql("update ai_conversation set last_message_at=TIMESTAMP '2000-01-01 00:00:00'")
                .update();
        history.expire();
        assertTrue(history.list(user, null, 30).items().isEmpty());
        assertEquals(0, jdbc.sql("select count(*) from ai_message").query(Integer.class).single());
    }

    private void assertMissing(org.junit.jupiter.api.function.Executable action) {
        assertEquals(
                404, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }

    private AssistantConversationService.Send send(UUID id, String text) {
        return new AssistantConversationService.Send(id, UUID.randomUUID(), text, null, null);
    }

    private AiAssistantService.Reply reply() {
        return new AiAssistantService.Reply("Kết quả", List.of(), List.of(), List.of());
    }
}

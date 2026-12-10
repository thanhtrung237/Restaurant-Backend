package com.group.restaurant.services.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.repositories.AccountRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class AssistantConversationService {
    private final AssistantTools tools;
    private final AssistantConversationRepository repository;
    private final AiAssistantService assistant;
    private final AssistantActions actions;
    private final AccountRepository accounts;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;

    @Value("${ai.assistant.history-retention-days:90}")
    private int retentionDays;

    @Value("${ai.assistant.history-cleanup-enabled:true}")
    private boolean cleanup;

    @Value("${ai.assistant.max-conversations-per-account:200}")
    private int conversationLimit;

    @Value("${ai.assistant.max-messages-per-conversation:200}")
    private int messageLimit;

    public record Send(
            UUID conversationId,
            @NotNull UUID clientMessageId,
            @NotBlank @Size(max = 500) String message,
            @Valid AiAssistantService.Context context,
            AiAssistantService.Quick quick) {}

    public record Summary(String id, String title, Instant lastMessageAt, int messageCount) {}

    public record History(
            List<Summary> items, String nextCursor, int retentionDays, int messageLimit) {}

    public record Message(
            String id,
            int seq,
            String role,
            String kind,
            String content,
            Instant createdAt,
            AiAssistantService.Reply reply,
            String quick) {}

    public record Timeline(
            Summary conversation, List<Message> items, Integer nextBefore, int messageLimit) {}

    public record Sent(
            String conversationId, String title, Message userMessage, Message assistantMessage) {}

    private record Meta(
            List<AiAssistantService.Source> dataUsed,
            List<String> followUps,
            List<String> actionIds,
            List<AiAssistantService.DishReference> dishReferences,
            Integer errorStatus,
            String quick) {}

    private record Started(
            AssistantConversationRepository.Conversation conversation,
            AssistantConversationRepository.Message user,
            List<AiAssistantService.Message> history,
            AssistantConversationRepository.Message existing) {}

    public History list(AccountUserDetails user, UUID cursor, int limit) {
        var scope = tools.scope(user, null);
        int size = Math.clamp(limit, 1, 100);
        var rows =
                repository.list(
                        scope, cursor == null ? null : owned(scope, cursor, false), size + 1);
        var items = rows.stream().limit(size).map(this::summary).toList();
        return new History(
                items,
                rows.size() > size ? items.getLast().id() : null,
                retentionDays,
                messageLimit);
    }

    public Timeline messages(AccountUserDetails user, UUID id, Integer before, int limit) {
        var scope = tools.scope(user, null);
        var conversation = owned(scope, id, false);
        int size = Math.clamp(limit, 1, 100);
        var rows = repository.messages(id, before, size + 1, false);
        var items = rows.stream().limit(size).map(row -> display(scope, row)).toList().reversed();
        return new Timeline(
                summary(conversation),
                items,
                rows.size() > size ? items.getFirst().seq() : null,
                messageLimit);
    }

    public void rename(AccountUserDetails user, UUID id, String title) {
        var scope = tools.scope(user, null);
        transaction.executeWithoutResult(
                status -> {
                    owned(scope, id, true);
                    repository.rename(scope, id, title.strip());
                });
    }

    public void delete(AccountUserDetails user, UUID id) {
        var scope = tools.scope(user, null);
        if (repository.delete(scope, id) == 0 && id != null) throw missing();
    }

    public Sent send(AccountUserDetails user, Send request) {
        var scope =
                tools.scope(user, request.context() == null ? null : request.context().branchId());
        UUID id =
                request.conversationId() != null
                        ? request.conversationId()
                        : UUID.nameUUIDFromBytes(
                                (scope.restaurant()
                                                + ":"
                                                + scope.account()
                                                + ":"
                                                + request.clientMessageId())
                                        .getBytes(StandardCharsets.UTF_8));
        var started =
                Objects.requireNonNull(transaction.execute(status -> begin(scope, id, request)));
        var saved = started.existing();
        if (saved == null) {
            AiAssistantService.Reply reply = null;
            ResponseStatusException error = null;
            try {
                reply =
                        assistant.chat(
                                user,
                                new AiAssistantService.Chat(
                                        request.message(),
                                        started.history(),
                                        request.context(),
                                        request.quick()));
            } catch (ResponseStatusException failure) {
                error = failure;
            } catch (RuntimeException failure) {
                error =
                        new ResponseStatusException(
                                HttpStatus.SERVICE_UNAVAILABLE,
                                "Trợ lý AI tạm thời không khả dụng. Hãy thử lại.");
            }
            var result = reply;
            var failure = error;
            saved =
                    transaction.execute(
                            status -> {
                                var conversation = owned(scope, id, true);
                                if (conversation.messageCount() != started.user().seq())
                                    return repository
                                            .messages(id, started.user().seq() + 2, 1, false)
                                            .stream()
                                            .filter(row -> row.seq() == started.user().seq() + 1)
                                            .findFirst()
                                            .orElseThrow(this::busy);
                                String content =
                                        failure == null
                                                ? clip(result.answer(), 8000)
                                                : failure.getReason();
                                var meta =
                                        failure == null
                                                ? new Meta(
                                                        result.dataUsed(),
                                                        result.followUps(),
                                                        result.pendingActions().stream()
                                                                .map(AssistantActions.Card::id)
                                                                .toList(),
                                                        result.dishReferences(),
                                                        null,
                                                        null)
                                                : new Meta(
                                                        List.of(),
                                                        List.of(),
                                                        List.of(),
                                                        List.of(),
                                                        failure.getStatusCode().value(),
                                                        null);
                                return repository.append(
                                        id,
                                        conversation.messageCount() + 1,
                                        "ASSISTANT",
                                        failure == null ? "NORMAL" : "ERROR",
                                        content,
                                        encode(meta),
                                        null);
                            });
            if (error != null) {
                error.getBody().setProperty("conversationId", id.toString());
                throw error;
            }
        }
        if (saved.kind().equals("ERROR")) {
            var error =
                    new ResponseStatusException(
                            HttpStatus.valueOf(meta(saved).errorStatus()), saved.content());
            error.getBody().setProperty("conversationId", id.toString());
            throw error;
        }
        return new Sent(
                id.toString(),
                started.conversation().title(),
                display(scope, started.user()),
                display(scope, saved));
    }

    private Started begin(AssistantTools.Scope scope, UUID id, Send request) {
        accounts.findForNotificationUpdate(scope.account()).orElseThrow(this::missing);
        var conversation = repository.find(scope, id, true).orElse(null);
        if (conversation == null) {
            if (request.conversationId() != null) throw missing();
            var recent = repository.list(scope, null, conversationLimit);
            if (recent.size() >= conversationLimit)
                repository.delete(scope, UUID.fromString(recent.getLast().id()));
            repository.create(
                    scope,
                    id,
                    clip(request.message().strip().replaceAll("\\s+", " "), 60),
                    Instant.now());
            conversation = owned(scope, id, true);
        }
        var existing = repository.client(id, request.clientMessageId()).orElse(null);
        var history = repository.messages(id, null, 11, false);
        if (!history.isEmpty()
                && history.getFirst().role().equals("USER")
                && (existing == null || history.getFirst().seq() == existing.seq())) {
            var last = history.getFirst();
            if (last.createdAt().isAfter(Instant.now().minusSeconds(120))) throw busy();
            repository.append(
                    id,
                    conversation.messageCount() + 1,
                    "ASSISTANT",
                    "ERROR",
                    "Lượt trước bị gián đoạn. Bạn có thể gửi lại.",
                    encode(new Meta(List.of(), List.of(), List.of(), List.of(), 503, null)),
                    null);
            conversation = owned(scope, id, true);
            history = repository.messages(id, null, 11, false);
        }
        if (existing != null) {
            var next =
                    repository.messages(id, existing.seq() + 2, 1, false).stream()
                            .findFirst()
                            .filter(row -> row.seq() == existing.seq() + 1)
                            .orElseThrow(this::busy);
            return new Started(conversation, existing, List.of(), next);
        }
        if (conversation.messageCount() + 2 > messageLimit)
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "Hội thoại đã đầy. Hãy mở chat mới.");
        // Skip whole failed exchanges so a failed branch-price request cannot become context.
        var context = new ArrayList<AiAssistantService.Message>();
        boolean skipUser = false;
        for (var row : history) {
            if (row.kind().equals("ERROR")) {
                skipUser = true;
                continue;
            }
            if (skipUser && row.role().equals("USER")) {
                skipUser = false;
                continue;
            }
            context.add(
                    new AiAssistantService.Message(
                            row.role().toLowerCase(Locale.ROOT), row.content()));
            if (context.size() == 10) break;
        }
        var message =
                repository.append(
                        id,
                        conversation.messageCount() + 1,
                        "USER",
                        "NORMAL",
                        request.message().strip(),
                        encode(
                                new Meta(
                                        List.of(),
                                        List.of(),
                                        List.of(),
                                        List.of(),
                                        null,
                                        request.quick() == null ? null : request.quick().name())),
                        request.clientMessageId());
        return new Started(conversation, message, context.reversed(), null);
    }

    private Message display(
            AssistantTools.Scope scope, AssistantConversationRepository.Message row) {
        var meta = meta(row);
        var cards =
                scope.manager()
                        ? meta.actionIds().stream()
                                .map(
                                        id ->
                                                actions.findCard(
                                                        scope.restaurant(), scope.account(), id))
                                .flatMap(Optional::stream)
                                .toList()
                        : List.<AssistantActions.Card>of();
        var reply =
                row.role().equals("ASSISTANT") && row.kind().equals("NORMAL")
                        ? new AiAssistantService.Reply(
                                row.content(),
                                meta.dataUsed(),
                                meta.followUps(),
                                cards,
                                List.of(),
                                tools.attachments(
                                        scope,
                                        meta.dishReferences() == null
                                                ? List.of()
                                                : meta.dishReferences()))
                        : null;
        return new Message(
                row.id(),
                row.seq(),
                row.role().toLowerCase(Locale.ROOT),
                row.kind(),
                row.content(),
                row.createdAt(),
                reply,
                meta.quick());
    }

    @Scheduled(cron = "0 20 2 * * *", zone = "Asia/Ho_Chi_Minh")
    public void expire() {
        if (cleanup) repository.expire(Instant.now().minus(Duration.ofDays(retentionDays)));
    }

    private AssistantConversationRepository.Conversation owned(
            AssistantTools.Scope scope, UUID id, boolean lock) {
        return repository.find(scope, id, lock).orElseThrow(this::missing);
    }

    private Summary summary(AssistantConversationRepository.Conversation row) {
        return new Summary(row.id(), row.title(), row.lastMessageAt(), row.messageCount());
    }

    private ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Không tìm thấy hội thoại.");
    }

    private ResponseStatusException busy() {
        return new ResponseStatusException(
                HttpStatus.CONFLICT, "Hội thoại đang xử lý. Hãy thử lại sau.");
    }

    private String clip(String value, int max) {
        return value.substring(
                0,
                value.offsetByCodePoints(
                        0, Math.min(max, value.codePointCount(0, value.length()))));
    }

    private String encode(Meta meta) {
        try {
            return json.writeValueAsString(meta);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid history metadata");
        }
    }

    private Meta meta(AssistantConversationRepository.Message row) {
        if (row.meta() == null)
            return new Meta(List.of(), List.of(), List.of(), List.of(), null, null);
        try {
            return json.readValue(row.meta(), Meta.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new IllegalStateException("Invalid history metadata");
        }
    }
}

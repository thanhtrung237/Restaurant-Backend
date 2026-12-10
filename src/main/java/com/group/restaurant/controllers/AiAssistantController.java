package com.group.restaurant.controllers;

import com.group.restaurant.configurations.jwt.AccountUserDetails;
import com.group.restaurant.dtos.response.base.ResponseSuccess;
import com.group.restaurant.services.assistant.AiAssistantService;
import com.group.restaurant.services.assistant.AssistantActions;
import com.group.restaurant.services.assistant.AssistantConversationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("${api.prefix}/ai-assistant")
@PreAuthorize("hasAnyRole('MANAGER','BRANCH_MANAGER')")
public class AiAssistantController {
    private final AiAssistantService assistant;
    private final AssistantConversationService conversations;

    @PostMapping("/chat")
    @PreAuthorize("hasAnyRole('MANAGER','BRANCH_MANAGER')")
    public ResponseSuccess<AssistantConversationService.Sent> chat(
            @AuthenticationPrincipal AccountUserDetails user,
            @Valid @RequestBody AssistantConversationService.Send request) {
        return new ResponseSuccess<>(HttpStatus.OK, "Trợ lý AI", conversations.send(user, request));
    }

    @GetMapping("/conversations")
    public ResponseSuccess<AssistantConversationService.History> list(
            @AuthenticationPrincipal AccountUserDetails user,
            @RequestParam(required = false) UUID cursor,
            @RequestParam(defaultValue = "30") int limit) {
        return new ResponseSuccess<>(
                HttpStatus.OK, "Lịch sử", conversations.list(user, cursor, limit));
    }

    @GetMapping("/conversations/{id}/messages")
    public ResponseSuccess<AssistantConversationService.Timeline> messages(
            @AuthenticationPrincipal AccountUserDetails user,
            @PathVariable UUID id,
            @RequestParam(required = false) Integer before,
            @RequestParam(defaultValue = "50") int limit) {
        return new ResponseSuccess<>(
                HttpStatus.OK, "Hội thoại", conversations.messages(user, id, before, limit));
    }

    public record Rename(@NotBlank @Size(max = 120) String title) {}

    @PatchMapping("/conversations/{id}")
    public ResponseSuccess<Boolean> rename(
            @AuthenticationPrincipal AccountUserDetails user,
            @PathVariable UUID id,
            @Valid @RequestBody Rename input) {
        conversations.rename(user, id, input.title());
        return new ResponseSuccess<>(HttpStatus.OK, "Đã đổi tên", true);
    }

    @DeleteMapping({"/conversations", "/conversations/{id}"})
    public ResponseSuccess<Boolean> delete(
            @AuthenticationPrincipal AccountUserDetails user,
            @PathVariable(required = false) UUID id) {
        conversations.delete(user, id);
        return new ResponseSuccess<>(HttpStatus.OK, "Đã xóa hội thoại", true);
    }

    @PostMapping("/actions/{id}/confirm")
    @PreAuthorize("hasRole('MANAGER')")
    public ResponseSuccess<AssistantActions.Result> confirm(
            @AuthenticationPrincipal AccountUserDetails user, @PathVariable UUID id) {
        return result(assistant.resolve(user, id, true));
    }

    @PostMapping("/actions/{id}/cancel")
    @PreAuthorize("hasRole('MANAGER')")
    public ResponseSuccess<AssistantActions.Result> cancel(
            @AuthenticationPrincipal AccountUserDetails user, @PathVariable UUID id) {
        return result(assistant.resolve(user, id, false));
    }

    private ResponseSuccess<AssistantActions.Result> result(AssistantActions.Result result) {
        return new ResponseSuccess<>(HttpStatus.OK, result.message(), result);
    }
}

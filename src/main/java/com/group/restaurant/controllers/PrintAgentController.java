package com.group.restaurant.controllers;

import com.fasterxml.jackson.databind.JsonNode;
import com.group.restaurant.services.printing.PrintStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("${api.prefix}/print-agent")
public class PrintAgentController {
    private final PrintStore store;

    record Heartbeat(@NotBlank @Size(max = 24) String version, @NotNull JsonNode inventory) {}

    record Result(@NotBlank @Size(max = 24) String status, @Size(max = 240) String detail) {}

    @PostMapping("/heartbeat")
    public void heartbeat(
            @RequestHeader("X-Print-Agent-Token") String token,
            @Valid @RequestBody Heartbeat input) {
        store.report(store.authenticate(token), input.version(), input.inventory());
    }

    @PostMapping("/claim")
    public ResponseEntity<PrintStore.Work> claim(
            @RequestHeader("X-Print-Agent-Token") String token) {
        var job = store.claim(store.authenticate(token));
        return job == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(job);
    }

    @PostMapping("/result/{id}")
    public void result(
            @RequestHeader("X-Print-Agent-Token") String token,
            @PathVariable UUID id,
            @Valid @RequestBody Result input) {
        store.finish(store.authenticate(token), id, input.status(), input.detail());
    }
}

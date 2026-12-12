package com.group.restaurant.services.printing;

import jakarta.validation.constraints.*;
import java.util.UUID;

public record PrintConfiguration(
        @NotNull UUID deviceId,
        @NotBlank @Size(max = 120) String name,
        @NotNull Kind kind,
        @NotNull Transport transport,
        @NotBlank @Size(max = 240) String target,
        @Min(1) @Max(65535) int port,
        @Min(20) @Max(120) int widthMm,
        @Min(1) @Max(5) int copies,
        boolean enabled,
        boolean preferred,
        boolean autoBank,
        boolean autoCash,
        boolean autoKitchen,
        boolean cancelTicket,
        boolean transferTicket,
        @Positive Long categoryId,
        @Size(max = 50) String station,
        boolean separateItems,
        boolean cutPaper) {
    public enum Kind {
        RECEIPT,
        KITCHEN,
        LABEL
    }

    public enum Transport {
        WINDOWS,
        USB,
        LAN
    }
}

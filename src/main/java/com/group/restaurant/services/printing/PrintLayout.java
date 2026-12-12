package com.group.restaurant.services.printing;

import java.util.List;

public record PrintLayout(List<Row> rows, String qrImageUrl, int qrAfterRow) {
    public record Row(String style, List<String> cells) {}
}

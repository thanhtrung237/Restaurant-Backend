package com.group.restaurant.services.anomaly;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public interface LlmClient {
    boolean available();

    String model();

    JsonNode turn(
            String instruction,
            List<JsonNode> history,
            List<Map<String, Object>> tools,
            boolean finish,
            Duration remaining)
            throws Exception;
}

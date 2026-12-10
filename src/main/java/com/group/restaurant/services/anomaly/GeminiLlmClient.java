package com.group.restaurant.services.anomaly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class GeminiLlmClient implements LlmClient {
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final String key;
    private final String model;

    GeminiLlmClient(
            ObjectMapper json,
            @Value("${gemini.api.key:}") String key,
            @Value("${anomaly.agent.model}") String model) {
        this.json = json;
        this.key = key.strip();
        this.model = model.strip();
    }

    @Override
    public boolean available() {
        return !key.isBlank() && model.matches("[a-zA-Z0-9._-]+");
    }

    @Override
    public String model() {
        return model;
    }

    @Override
    public JsonNode turn(
            String instruction,
            List<JsonNode> history,
            List<Map<String, Object>> tools,
            boolean finish,
            Duration remaining)
            throws Exception {
        return generate(instruction, history, tools, finish, remaining, model, true);
    }

    @Override
    public JsonNode assistantTurn(
            String instruction,
            List<JsonNode> history,
            List<Map<String, Object>> tools,
            boolean finish,
            Duration remaining,
            String model)
            throws Exception {
        return generate(instruction, history, tools, finish, remaining, model, false);
    }

    private JsonNode generate(
            String instruction,
            List<JsonNode> history,
            List<Map<String, Object>> tools,
            boolean finish,
            Duration remaining,
            String model,
            boolean investigation)
            throws Exception {
        if (key.isBlank() || !model.matches("[a-zA-Z0-9._-]+"))
            throw new IllegalStateException("Gemini unavailable");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("systemInstruction", Map.of("parts", List.of(Map.of("text", instruction))));
        payload.put("contents", history);
        if (!tools.isEmpty()) {
            payload.put("tools", List.of(Map.of("functionDeclarations", tools)));
            payload.put(
                    "toolConfig",
                    Map.of("functionCallingConfig", Map.of("mode", finish ? "NONE" : "AUTO")));
        }
        var config = new LinkedHashMap<String, Object>();
        config.put("temperature", 0.1);
        config.put("maxOutputTokens", 2300);
        if (model.startsWith("gemini-2.5-flash"))
            config.put("thinkingConfig", Map.of("thinkingBudget", 0));
        else if (!investigation && model.equals("gemini-3.1-flash-lite"))
            config.put("thinkingConfig", Map.of("thinkingLevel", "LOW"));
        if (finish && investigation) {
            config.put("responseMimeType", "application/json");
            config.put("responseSchema", InvestigationAgent.resultSchema());
        }
        payload.put("generationConfig", config);
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(remaining);
        var response =
                RestClient.builder()
                        .requestFactory(factory)
                        .build()
                        .post()
                        .uri(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1beta/models/"
                                                + model
                                                + ":generateContent"))
                        .header("x-goog-api-key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(json.writeValueAsString(payload))
                        .exchange(
                                (request, upstream) -> {
                                    if (!upstream.getStatusCode().is2xxSuccessful())
                                        throw new IllegalStateException(
                                                "Gemini HTTP " + upstream.getStatusCode().value());
                                    return json.readTree(upstream.getBody());
                                });
        if (response == null) throw new IllegalStateException("Missing Gemini response");
        var content = response.at("/candidates/0/content");
        if (!content.path("parts").isArray())
            throw new IllegalStateException("Missing Gemini content");
        return content;
    }
}

package com.group.restaurant.services.anomaly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Translates database identifiers to per-investigation references at the model boundary. */
final class InvestigationAliases {
    private static final Set<String> ACTOR_FIELDS =
            Set.of("appliedBy", "approvedBy", "cancelledBy", "performedBy", "cancelledLine");
    private static final Pattern REF = Pattern.compile("([A-Za-z]+)#([0-9]+)");
    private final ObjectMapper json;
    private final Map<Long, Long> aliases = new HashMap<>();
    private final Map<Long, Long> ids = new HashMap<>();

    InvestigationAliases(ObjectMapper json) {
        this.json = json;
    }

    JsonNode encode(JsonNode input) {
        if (input.isArray()) {
            var result = json.createArrayNode();
            input.forEach(value -> result.add(encode(value)));
            return result;
        }
        if (!input.isObject()) return input;
        var result = json.createObjectNode();
        input.fields()
                .forEachRemaining(
                        field -> {
                            var key = field.getKey();
                            var value = field.getValue();
                            if (identifier(key) && value.isIntegralNumber()) {
                                result.put(key, alias(value.longValue()));
                            } else if (key.equals("entityRef") && value.isTextual()) {
                                result.put(key, rewriteRef(value.asText(), true));
                            } else {
                                result.set(key, encode(value));
                            }
                        });
        return result;
    }

    JsonNode toolArgs(JsonNode input) {
        if (!(input instanceof ObjectNode object)) return input;
        var result = object.deepCopy();
        input.fields()
                .forEachRemaining(
                        field -> {
                            if (identifier(field.getKey()) && field.getValue().isIntegralNumber()) {
                                result.put(
                                        field.getKey(),
                                        ids.getOrDefault(field.getValue().longValue(), 0L));
                            }
                        });
        return result;
    }

    String decodeRef(String value) {
        return rewriteRef(value, false);
    }

    private static boolean identifier(String key) {
        return key.endsWith("Id") || ACTOR_FIELDS.contains(key);
    }

    private String rewriteRef(String value, boolean encode) {
        var match = REF.matcher(value);
        if (!match.matches() || match.group(2).length() > 18) return "";
        long number = Long.parseLong(match.group(2));
        Long id = encode ? Long.valueOf(alias(number)) : ids.get(number);
        return id == null ? "" : match.group(1) + "#" + id;
    }

    private long alias(long id) {
        return aliases.computeIfAbsent(
                id,
                raw -> {
                    long alias = 1_000_001L + aliases.size();
                    ids.put(alias, raw);
                    return alias;
                });
    }
}

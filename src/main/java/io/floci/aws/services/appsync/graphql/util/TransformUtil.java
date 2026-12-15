package io.floci.aws.services.appsync.graphql.util;

import io.floci.aws.services.appsync.graphql.realtime.SubscriptionFilter;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class TransformUtil {

    private final ObjectMapper objectMapper;

    public TransformUtil(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> toDynamoDBFilterExpression(Object input) {
        Map<String, Object> source = parseInput(input);
        if (source.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, Object> result = new HashMap<>();
        if (source.containsKey("expression")) {
            result.put("FilterExpression", source.get("expression"));
        }
        if (source.containsKey("expressionNames")) {
            result.put("ExpressionAttributeNames", source.get("expressionNames"));
        }
        if (source.containsKey("expressionValues")) {
            result.put("ExpressionAttributeValues", source.get("expressionValues"));
        }
        return result;
    }

    public Map<String, Object> toElasticsearchQueryDSL(Object input) {
        return parseInput(input);
    }

    /** The enhanced subscription filter for a GraphQL filter input, or null when {@code input} is no filter object. */
    public Map<String, Object> toSubscriptionFilter(Object input) {
        return toSubscriptionFilter(input, null, null);
    }

    public Map<String, Object> toSubscriptionFilter(Object input, List<?> ignoredFields) {
        return toSubscriptionFilter(input, ignoredFields, null);
    }

    public Map<String, Object> toSubscriptionFilter(Object input, List<?> ignoredFields, Map<?, ?> rules) {
        return SubscriptionFilter.of(input, ignoredFields, rules);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseInput(Object input) {
        if (input == null) {
            return Collections.emptyMap();
        }
        if (input instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        if (input instanceof String s) {
            try {
                return objectMapper.readValue(s, Map.class);
            } catch (Exception e) {
                return Collections.emptyMap();
            }
        }
        return Collections.emptyMap();
    }
}

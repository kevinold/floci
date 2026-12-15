package io.floci.aws.services.appsync.graphql.util;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

class TransformUtilTest {

    private final TransformUtil transform = new TransformUtil(JacksonConfig.jsonMapper());

    @Test
    void toDynamoDBFilterExpression_null() {
        Map<String, Object> result = transform.toDynamoDBFilterExpression(null);
        assertThat(result, anEmptyMap());
    }

    @Test
    void toDynamoDBFilterExpression_simple() {
        Map<String, Object> input = new HashMap<>();
        input.put("expression", "#pk = :pk");
        input.put("expressionNames", Map.of("#pk", "id"));
        input.put("expressionValues", Map.of(":pk", Map.of("S", "123")));

        Map<String, Object> result = transform.toDynamoDBFilterExpression(input);
        assertThat(result, hasEntry("FilterExpression", "#pk = :pk"));
        assertThat(result, hasKey("ExpressionAttributeNames"));
        assertThat(result, hasKey("ExpressionAttributeValues"));
    }

    @Test
    void toDynamoDBFilterExpression_jsonString() {
        String json = "{\"expression\":\"#pk = :pk\"}";
        Map<String, Object> result = transform.toDynamoDBFilterExpression(json);
        assertThat(result, hasEntry("FilterExpression", "#pk = :pk"));
    }

    @Test
    void toDynamoDBFilterExpression_emptyMap() {
        Map<String, Object> result = transform.toDynamoDBFilterExpression(Map.of());
        assertThat(result, anEmptyMap());
    }

    @Test
    void toElasticsearchQueryDSL_null() {
        Map<String, Object> result = transform.toElasticsearchQueryDSL(null);
        assertThat(result, anEmptyMap());
    }

    @Test
    void toElasticsearchQueryDSL_map() {
        Map<String, Object> input = Map.of("query", Map.of("match_all", Map.of()));
        Map<String, Object> result = transform.toElasticsearchQueryDSL(input);
        assertThat(result, is(input));
    }

    @Test
    void toElasticsearchQueryDSL_jsonString() {
        String json = "{\"query\":{\"match_all\":{}}}";
        Map<String, Object> result = transform.toElasticsearchQueryDSL(json);
        assertThat(result, hasKey("query"));
    }

    @Test
    void toSubscriptionFilter_takesOnlyAnObject() {
        assertNull(transform.toSubscriptionFilter(null));
        assertNull(transform.toSubscriptionFilter("{\"a\":{\"eq\":\"x\"}}"));
    }

    @Test
    void toSubscriptionFilter_leavesOutIgnoredFields() {
        assertEquals(Map.of("filterGroup", List.of(Map.of("filters",
                        List.of(Map.of("fieldName", "a", "operator", "eq", "value", "x"))))),
                transform.toSubscriptionFilter(Map.of("a", Map.of("eq", "x"), "b", Map.of("eq", "y")), List.of("b")));
    }
}

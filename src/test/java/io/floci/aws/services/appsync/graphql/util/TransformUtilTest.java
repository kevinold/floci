package io.floci.aws.services.appsync.graphql.util;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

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
    void toDynamoDBFilterExpression_namesTheFieldAndItsValue() {
        Map<String, Object> result = transform.toDynamoDBFilterExpression(
                Map.of("title", Map.of("contains", "Hello World")));

        assertEquals("contains(#title, :title_contains)", result.get("expression"));
        assertEquals(Map.of("#title", "title"), result.get("expressionNames"));
        assertEquals(Map.of(":title_contains", Map.of("S", "Hello World")), result.get("expressionValues"));
    }

    @Test
    void toDynamoDBFilterExpression_jsonString() {
        Map<String, Object> result = transform.toDynamoDBFilterExpression("{\"pages\":{\"ge\":7}}");

        assertEquals("#pages >= :pages_ge", result.get("expression"));
        assertEquals(Map.of(":pages_ge", Map.of("N", "7")), result.get("expressionValues"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"a":{"eq":"x"}}                               | #a = :a_eq
            {"a":{"ne":"x"}}                               | #a <> :a_ne
            {"a":{"lt":1}}                                 | #a < :a_lt
            {"a":{"le":1}}                                 | #a <= :a_le
            {"a":{"gt":1}}                                 | #a > :a_gt
            {"a":{"between":[1,2]}}                        | #a BETWEEN :a_between_1 AND :a_between_2
            {"a":{"notContains":"x"}}                      | NOT contains(#a, :a_notContains)
            {"a":{"beginsWith":"x"}}                       | begins_with(#a, :a_beginsWith)
            {"a":{"in":["x"]}}                             | contains(:a_in, #a)
            {"a":{"attributeExists":true}}                 | attribute_exists(#a)
            {"a":{"attributeExists":false}}                | attribute_not_exists(#a)
            {"a":{"attributeType":"S"}}                    | attribute_type(#a, :a_attributeType)
            {"a":{"size":{"gt":3}}}                        | size(#a) > :a_size_gt
            {"a":{"ge":1,"le":2}}                          | #a >= :a_ge AND #a <= :a_le
            {"a":{"eq":1},"b":{"eq":2}}                    | #a = :a_eq AND #b = :b_eq
            {"and":[{"a":{"eq":1}}]}                       | #a = :and_0_a_eq
            {"or":[{"a":{"eq":1}},{"a":{"eq":2}}]}         | #a = :or_0_a_eq OR #a = :or_1_a_eq
            {"b":{"eq":1},"or":[{"a":{"eq":1}},{"a":{"eq":2}}]} | #b = :b_eq AND (#a = :or_0_a_eq OR #a = :or_1_a_eq)
            {"not":{"a":{"eq":1}}}                         | NOT (#a = :not_a_eq)
            {"and":[{"or":[{"a":{"eq":1}}]},{},{"not":{"b":{"eq":2}}}]} | #a = :and_0_or_0_a_eq AND NOT (#b = :and_2_not_b_eq)
            {"and":[]}                                     | ''
            """)
    void toDynamoDBFilterExpression_operatorsAndGroups(String filter, String expression) {
        Map<String, Object> result = transform.toDynamoDBFilterExpression(filter);

        assertEquals(expression, result.get("expression"));
        assertEquals(result, transform.toDynamoDBConditionExpression(filter));
    }

    @Test
    void toDynamoDBConditionExpression_aConditionWithoutValuesHasAnEmptyMapOfThem() {
        Map<String, Object> result = transform.toDynamoDBConditionExpression(
                Map.of("and", List.of(Map.of("id", Map.of("attributeExists", false)))));

        assertEquals("attribute_not_exists(#id)", result.get("expression"));
        assertEquals(Map.of("#id", "id"), result.get("expressionNames"));
        assertEquals(Map.of(), result.get("expressionValues"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":{\"like\":\"x\"}}", "{\"a\":\"x\"}", "{\"and\":[\"x\"]}",
            "{\"a\":{\"between\":[1]}}", "{\"a\":{\"size\":{\"contains\":1}}}"})
    void toDynamoDBFilterExpression_refusesAFilterItCannotExpress(String filter) {
        VtlErrorSignal refused = assertThrows(VtlErrorSignal.class,
                () -> transform.toDynamoDBFilterExpression(filter));
        assertEquals("MappingTemplate", refused.getErrorType());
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
    void toSubscriptionFilter_null() {
        Map<String, Object> result = transform.toSubscriptionFilter(null);
        assertThat(result, anEmptyMap());
    }

    @Test
    void toSubscriptionFilter_map() {
        Map<String, Object> input = Map.of("filter", Map.of("field", "value"));
        Map<String, Object> result = transform.toSubscriptionFilter(input);
        assertThat(result, is(input));
    }

    @Test
    void toSubscriptionFilter_jsonString() {
        String json = "{\"filter\":{\"field\":\"value\"}}";
        Map<String, Object> result = transform.toSubscriptionFilter(json);
        assertThat(result, hasKey("filter"));
    }

    @Test
    void toSubscriptionFilter_withFilterKeys() {
        Map<String, Object> input = Map.of("filter", Map.of("field", "value"));
        Map<String, Object> result = transform.toSubscriptionFilter(input, List.of("key1"));
        assertThat(result, hasKey("filterKeys"));
    }

    @Test
    void toSubscriptionFilter_withHeaderOverrides() {
        Map<String, Object> input = Map.of("filter", Map.of("field", "value"));
        Map<String, Object> result = transform.toSubscriptionFilter(
                input, List.of("key1"), Map.of("header", "value"));
        assertThat(result, hasKey("headerOverrides"));
    }
}

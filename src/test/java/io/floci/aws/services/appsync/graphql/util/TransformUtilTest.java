package io.floci.aws.services.appsync.graphql.util;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvFileSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

class TransformUtilTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final TransformUtil transform = new TransformUtil(mapper);

    @ParameterizedTest
    @CsvFileSource(resources = "/appsync/dynamodb-filter-expressions.tsv", delimiter = '\t', quoteCharacter = '`',
            nullValues = "null")
    void toDynamoDBFilterExpression_answersAsAws(String filter, String answer) {
        Map<?, ?> parsed = mapper.readValue(filter, Map.class);

        assertEquals(answer, transform.toDynamoDBFilterExpression(parsed));
        assertEquals(answer, transform.toDynamoDBConditionExpression(parsed));
    }

    @Test
    void toDynamoDBFilterExpression_takesOnlyAnObject() {
        assertNull(transform.toDynamoDBFilterExpression(null));
        assertNull(transform.toDynamoDBFilterExpression("{\"a\":{\"eq\":\"x\"}}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":\"x\"}", "{\"and\":[\"x\"]}", "{\"not\":null}", "{\"a\":{\"between\":[1]}}",
            "{\"a\":{\"in\":\"x\"}}", "{\"a\":{\"size\":{\"contains\":1}}}"})
    void toDynamoDBFilterExpression_isNullForAFilterItCannotExpress(String filter) {
        assertNull(transform.toDynamoDBFilterExpression(mapper.readValue(filter, Map.class)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"or":[{"a":{"eq":1},"b":{"eq":2}},{"c":{"eq":3}}]} | ((#a = :or_0_a_eq) AND (#b = :or_0_b_eq) OR (#c = :or_1_c_eq))
            {"and":[{"a":{"eq":1}},{},{"b":{"eq":2}}]}          | ((#a = :and_0_a_eq) AND (#b = :and_2_b_eq))
            {"a":{"size":{"gt":1,"lt":5}}}                      | ((size(#a) > :a_size_gt) AND (size(#a) < :a_size_lt))
            """)
    void toDynamoDBFilterExpression_combinesConditions(String filter, String expression) {
        String result = transform.toDynamoDBFilterExpression(mapper.readValue(filter, Map.class));
        assertEquals(expression, mapper.readTree(result).path("expression").asString());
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

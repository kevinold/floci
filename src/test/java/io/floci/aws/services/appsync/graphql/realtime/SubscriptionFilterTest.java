package io.floci.aws.services.appsync.graphql.realtime;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubscriptionFilterTest {

    private static final String EVENT = """
            {"id":"n-1","title":"Blue boat","size":3,"open":true,"tags":["sea","sun"],"owner":null,
             "place":{"city":"Lund"}}""";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @ParameterizedTest
    @CsvFileSource(resources = "/appsync/subscription-filters.tsv", delimiter = '\t', quoteCharacter = '`')
    void buildsTheFilterAwsDoes(String filter, String answer) {
        assertEquals(answer, mapper.writeValueAsString(SubscriptionFilter.of(read(filter), null, null)));
    }

    @Test
    void ignoredFieldsAndRulesAnswerAsAws() {
        Map<?, ?> filter = read("{\"a\":{\"eq\":\"x\"},\"b\":{\"eq\":\"y\"}}");
        assertEquals("{\"filterGroup\":[{\"filters\":[{\"fieldName\":\"a\",\"operator\":\"eq\",\"value\":\"x\"}]}]}",
                mapper.writeValueAsString(SubscriptionFilter.of(filter, List.of("b"), null)));

        String base = "{\"fieldName\":\"a\",\"operator\":\"eq\",\"value\":\"x\"},"
                + "{\"fieldName\":\"b\",\"operator\":\"eq\",\"value\":\"y\"},";
        assertEquals("{\"filterGroup\":[{\"filters\":[" + base
                        + "{\"fieldName\":\"owner\",\"operator\":\"eq\",\"value\":\"me\"}]},{\"filters\":[" + base
                        + "{\"fieldName\":\"team\",\"operator\":\"eq\",\"value\":\"t\"}]}]}",
                mapper.writeValueAsString(SubscriptionFilter.of(filter, List.of(),
                        read("{\"owner\":{\"eq\":\"me\"},\"team\":{\"eq\":\"t\"}}"))));
    }

    @Test
    void aFilterThatExpandsTooFarIsRefused() {
        String or = "{\"or\":[" + "{\"a\":{\"eq\":1}},".repeat(99) + "{\"a\":{\"eq\":1}}]}";
        Map<?, ?> filter = read("{\"and\":[" + or + "," + or + "]}");
        assertThrows(IllegalArgumentException.class, () -> SubscriptionFilter.of(filter, null, null));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"title":{"eq":"Blue boat"}}                     | true
            {"title":{"eq":"Red boat"}}                      | false
            {"size":{"eq":3.0}}                              | true
            {"size":{"ne":3}}                                | false
            {"open":{"eq":true}}                             | true
            {"owner":{"eq":null}}                            | true
            {"missing":{"ne":"x"}}                           | true
            {"missing":{"gt":1}}                             | false
            {"size":{"gt":2}}                                | true
            {"size":{"lt":3}}                                | false
            {"size":{"le":3}}                                | true
            {"size":{"ge":4}}                                | false
            {"size":{"gt":"2"}}                              | false
            {"title":{"lt":"C"}}                             | true
            {"size":{"between":[1,3]}}                       | true
            {"size":{"between":[4,9]}}                       | false
            {"title":{"beginsWith":"Blue"}}                  | true
            {"title":{"contains":"boat"}}                    | true
            {"tags":{"contains":"sea"}}                      | true
            {"tags":{"contains":"se"}}                       | false
            {"tags":{"notContains":"sea"}}                   | false
            {"tags":{"containsAny":["snow","sun"]}}          | true
            {"id":{"in":["n-1","n-2"]}}                      | true
            {"id":{"notIn":["n-1"]}}                         | false
            {"place.city":{"eq":"Lund"}}                     | true
            {"id":{"eq":"n-1"},"size":{"eq":9}}              | false
            {"or":[{"id":{"eq":"x"}},{"size":{"eq":3}}]}     | true
            {}                                               | true
            """)
    void holdsAnEventAgainstTheFilter(String filter, boolean passes) {
        Object built = SubscriptionFilter.of(read(filter), null, null);
        SubscriptionFilter.validate(built);
        assertEquals(passes, SubscriptionFilter.matches(built, read(EVENT)));
    }

    @Test
    void argumentsAreMatchedByTheFieldOfTheirName() {
        assertTrue(SubscriptionFilter.matchesArguments(Map.of(), read(EVENT)));
        assertTrue(SubscriptionFilter.matchesArguments(Map.of("id", "n-1", "size", 3), read(EVENT)));
        assertFalse(SubscriptionFilter.matchesArguments(Map.of("id", "n-2"), read(EVENT)));

        Map<String, Object> absent = new HashMap<>();
        absent.put("missing", null);
        assertTrue(SubscriptionFilter.matchesArguments(absent, read(EVENT)));
        absent.put("title", null);
        assertFalse(SubscriptionFilter.matchesArguments(absent, read(EVENT)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"filterGroup\":{}}", "{\"filterGroup\":[{}]}",
            "{\"filterGroup\":[{\"filters\":[{\"fieldName\":\"a\",\"operator\":\"nope\",\"value\":1}]}]}",
            "{\"filterGroup\":[{\"filters\":[{\"operator\":\"eq\",\"value\":1}]}]}"})
    void anUnusableFilterIsRefused(String filter) {
        assertThrows(IllegalArgumentException.class, () -> SubscriptionFilter.validate(read(filter)));
    }

    private Map<?, ?> read(String json) {
        return mapper.readValue(json, Map.class);
    }
}

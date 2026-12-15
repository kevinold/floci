package io.floci.aws.services.appsync.graphql;

import io.floci.aws.services.appsync.GraphqlSidecarClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SidecarSchemaCompilerTest {

    private final SidecarSchemaCompiler compiler = new SidecarSchemaCompiler(mock(GraphqlSidecarClient.class));

    @Test
    void customerAwsScalarDeclarationsAreNotDuplicated() {
        String sdl = "\"\"\"customer date scalar\"\"\"\n"
                + "scalar AWSDateTime\n"
                + "type Query { time: AWSDateTime }";

        String prepared = compiler.withDirectivesAndScalars(sdl);

        assertEquals(0, count(prepared.substring(0, prepared.lastIndexOf(sdl)), "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
        assertEquals(1, count(prepared, "scalar AWSDateTime"));
        assertEquals(1, count(prepared, "scalar AWSDate\n"));
    }

    @Test
    void scalarMentionsInCommentsAndDescriptionsDoNotSuppressInjection() {
        String sdl = "# scalar AWSDateTime\n"
                + "\"\"\"scalar AWSDateTime\"\"\"\n"
                + "type Query { description: String }";

        String prepared = compiler.withDirectivesAndScalars(sdl);

        assertEquals(1, count(prepared.substring(0, prepared.lastIndexOf(sdl)), "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
    }

    @Test
    void enumValuesNamedScalarAndAwsScalarDoNotSuppressInjection() {
        for (String scalarName : List.of("AWSDateTime", "AWSDate")) {
            String sdl = "enum Choice { scalar " + scalarName + " }\n"
                    + "type Query { value: " + scalarName + " }";

            String prepared = compiler.withDirectivesAndScalars(sdl);
            String injected = prepared.substring(0, prepared.lastIndexOf(sdl));

            assertEquals(1, count(injected, "scalar " + scalarName + "\n"));
            assertTrue(prepared.endsWith(sdl));
        }
    }

    @Test
    void theSubscriptionTypeIsTheOneTheSchemaDefinitionNames() {
        assertEquals("Subscription", compiler.subscriptionType("type Subscription { a: String }"));
        assertEquals("Subscription", compiler.subscriptionType("# schema { subscription: No }\nschema { query: Query }"));
        assertEquals("Events", compiler.subscriptionType(
                "type Query { schema: String }\nschema {\n  query: Query, subscription : Events\n}"));
        assertEquals("Events", compiler.subscriptionType("extend schema @a(b: {c: 1}) { subscription: Events }"));
    }

    @Test
    void aQueryRootReplacesEverySchemaDefinition() {
        String types = "type Query { schema(a: I = {b: 1}): String }\ntype Events { a: String }\n";

        assertEquals(types + "\nschema { query: Events }\n", compiler.withQueryRoot(types, "Events"));
        assertEquals(types + "\n\nschema { query: Events }\n", compiler.withQueryRoot(
                types + "schema { query: Query }\nextend schema { subscription: Events }", "Events"));
    }

    @Test
    void onlyTheOperationKeywordOfASubscriptionChanges() {
        String document = "# subscription\n%s subscription($f: F = {subscription: \"subscription {\"}) "
                + "{ subscription(a: $f) { ...subscription } }\nfragment subscription on Note { id }\n%s { b }";
        assertEquals(document.formatted("query", "query"), compiler.asQuery(document.formatted("subscription", "subscription")));
        assertEquals("mutation { a }", compiler.asQuery("mutation { a }"));
    }

    @Test
    void commaBetweenScalarKeywordAndNameIsIgnored() {
        String sdl = "scalar, AWSDateTime\ntype Query { time: AWSDateTime }";

        String prepared = compiler.withDirectivesAndScalars(sdl);
        String injected = prepared.substring(0, prepared.lastIndexOf(sdl));

        assertEquals(0, count(injected, "scalar AWSDateTime"));
        assertTrue(prepared.endsWith(sdl));
    }

    private static int count(String value, String literal) {
        Matcher matcher = Pattern.compile(Pattern.quote(literal)).matcher(value);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}

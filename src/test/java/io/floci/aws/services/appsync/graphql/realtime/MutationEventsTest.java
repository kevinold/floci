package io.floci.aws.services.appsync.graphql.realtime;

import io.floci.aws.services.appsync.GraphqlSidecarClient.DenyField;
import io.floci.aws.services.appsync.graphql.realtime.MutationEvents.Event;
import io.floci.aws.services.appsync.graphql.resolver.AppSyncResolverError;
import io.floci.aws.services.appsync.graphql.resolver.ResolverInvocation;
import io.floci.aws.services.appsync.graphql.resolver.ResolverOutcome;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MutationEventsTest {

    private static final Map<String, Object> NOTE = Map.of("__typename", "Note", "id", "n-1", "secret", "s",
            "meta", Map.of("any", Map.of("shape", 1)), "tags", List.of(Map.of("name", "a", "rank", 1), Map.of("name", "b", "rank", 2)));

    private final MutationEvents events = new MutationEvents();

    @Test
    void anEventHoldsOnlyWhatTheMutationSelected() {
        resolve(List.of("made"), "createNote", List.of("id", "meta", "tags", "tags/name"), NOTE);

        assertEquals(List.of(new Event("createNote", Map.of("__typename", "Note", "id", "n-1",
                        "meta", Map.of("any", Map.of("shape", 1)), "tags", List.of(Map.of("name", "a"), Map.of("name", "b"))))),
                events.events(List.of()));
    }

    @Test
    void nestedResolversFillTheObjectTheyBelongTo() {
        // Reported before their parent, and under the aliases of the document.
        resolve(List.of("made", "tags", 1, "who"), "by", List.of("name"), Map.of("name", "Ada", "age", 9));
        resolve(List.of("made", "more", 0, "text"), "body", List.of(), "hello");
        resolve(List.of("made", "more"), "comments", List.of("body"), List.of(Map.of("id", "c-1")));
        resolve(List.of("made"), "createNote", List.of("tags", "tags/name", "tags/by", "tags/by/name", "comments", "comments/body"), NOTE);

        assertEquals(List.of(new Event("createNote", Map.of("__typename", "Note",
                        "tags", List.of(Map.of("name", "a"), Map.of("name", "b", "by", Map.of("name", "Ada"))),
                        "comments", List.of(Map.of("body", "hello"))))),
                events.events(List.of()));
    }

    @Test
    void aFieldTheCallerMayNotReadIsLeftOut() {
        resolve(List.of("made"), "createNote", List.of("secret"), NOTE);

        assertEquals(List.of(new Event("createNote", Map.of("__typename", "Note"))),
                events.events(List.of(new DenyField("Note", "secret", "Unauthorized", "no"))));
    }

    @Test
    void aFieldThatFailedOrReturnedNothingIsNoEvent() {
        resolve(List.of("a"), "createNote", List.of("id"), null);
        events.answer(invocation(List.of("b"), "createNote", List.of("id")), () -> new ResolverOutcome(null,
                new AppSyncResolverError("no", "Unauthorized", null, null, null), List.of()));

        assertEquals(List.of(), events.events(List.of()));
    }

    private void resolve(List<Object> path, String fieldName, List<String> selection, Object value) {
        events.answer(invocation(path, fieldName, selection), () -> new ResolverOutcome(value, null, List.of()));
    }

    private static ResolverInvocation invocation(List<Object> path, String fieldName, List<String> selection) {
        return new ResolverInvocation("api-1", "Any", fieldName, Map.of(), null, path, Map.of(), selection, null, "API_KEY");
    }
}

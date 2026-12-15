package io.floci.aws.services.appsync.graphql.realtime;

import io.floci.aws.services.appsync.GraphqlSidecarClient.DenyField;
import io.floci.aws.services.appsync.graphql.resolver.ResolverCallbackSessions.FieldInterceptor;
import io.floci.aws.services.appsync.graphql.resolver.ResolverInvocation;
import io.floci.aws.services.appsync.graphql.resolver.ResolverOutcome;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Collects what the resolvers of one mutation returned, to send its subscribers. AppSync gives a subscriber only what
 * the mutation itself selected, so every value is cut down to that, under the fields' own names and not the aliases
 * the caller chose.
 */
public final class MutationEvents implements FieldInterceptor {

    /** One mutation field and its value. */
    public record Event(String mutationField, Object value) {
    }

    private record Resolved(List<Object> path, String fieldName, List<String> selection, Object value) {
    }

    private final Collection<Resolved> resolved = new ConcurrentLinkedQueue<>();

    @Override
    public ResolverOutcome answer(ResolverInvocation invocation, Supplier<ResolverOutcome> resolver) {
        ResolverOutcome outcome = resolver.get();
        if (!outcome.failed()) {
            resolved.add(new Resolved(invocation.path(), invocation.fieldName(), invocation.selectionSetList(), outcome.data()));
        }
        return outcome;
    }

    /**
     * The mutation's events, one for each of its fields that returned something.
     *
     * @param deniedFields fields the caller may not read, which are left out of the events too
     */
    public List<Event> events(List<DenyField> deniedFields) {
        // ponytail: by name alone, as a plain field's type is not known here. Leaves out a same-named field of
        // another type as well; have the sidecar report types if that ever matters.
        Set<String> denied = deniedFields.stream().map(DenyField::fieldName).collect(Collectors.toSet());
        Map<List<Object>, Object> roots = new LinkedHashMap<>();
        Map<List<Object>, String> names = new HashMap<>();
        List<Event> events = new ArrayList<>();
        // Parents before their children, so a child finds the object it belongs to.
        for (Resolved field : resolved.stream().sorted(Comparator.comparingInt(f -> f.path().size())).toList()) {
            names.put(field.path(), field.fieldName());
            Object value = select(field.value(), Selection.of(field.selection(), denied));
            if (field.path().size() == 1) {
                if (value != null) {
                    roots.put(field.path(), value);
                    events.add(new Event(field.fieldName(), value));
                }
            } else if (!denied.contains(field.fieldName())) {
                attach(roots, names, field, value);
            }
        }
        return events;
    }

    @SuppressWarnings("unchecked")
    private static void attach(Map<List<Object>, Object> roots, Map<List<Object>, String> names, Resolved field, Object value) {
        List<Object> path = field.path();
        Object parent = roots.get(path.subList(0, 1));
        for (int i = 1; i < path.size() - 1; i++) {
            Object segment = path.get(i);
            if (segment instanceof Number index) {
                parent = parent instanceof List<?> list && index.intValue() < list.size() ? list.get(index.intValue()) : null;
            } else {
                // An alias on a field without a resolver is not known here: its children then stay unset.
                String name = names.getOrDefault(path.subList(0, i + 1), String.valueOf(segment));
                parent = parent instanceof Map<?, ?> map ? map.get(name) : null;
            }
        }
        if (parent instanceof Map<?, ?> map) {
            ((Map<String, Object>) map).put(field.fieldName(), value);
        }
    }

    private static Object select(Object value, Selection selection) {
        if (value instanceof List<?> list) {
            List<Object> selected = new ArrayList<>(list.size());
            list.forEach(item -> selected.add(select(item, selection)));
            return selected;
        }
        // A field without a selection is a scalar, which an AWSJSON object is too.
        if (!(value instanceof Map<?, ?> map) || selection.fields().isEmpty()) {
            return value;
        }
        Map<String, Object> selected = new LinkedHashMap<>();
        map.forEach((key, item) -> {
            Selection nested = selection.fields().get(String.valueOf(key));
            if (nested != null) {
                selected.put(String.valueOf(key), select(item, nested));
            } else if ("__typename".equals(key)) {
                selected.put("__typename", item);
            }
        });
        return selected;
    }

    /** The slash-separated names of a {@code selectionSetList} as a tree. */
    private record Selection(Map<String, Selection> fields) {

        static Selection of(List<String> names, Set<String> denied) {
            Selection root = new Selection(new HashMap<>());
            for (String name : names) {
                Selection at = root;
                for (String part : name.split("/")) {
                    if (denied.contains(part)) {
                        // Named without a selection of its own, so select() drops it and still sees an object.
                        at.fields().put(part, null);
                        break;
                    }
                    at = at.fields().computeIfAbsent(part, ignored -> new Selection(new HashMap<>()));
                }
            }
            return root;
        }
    }
}

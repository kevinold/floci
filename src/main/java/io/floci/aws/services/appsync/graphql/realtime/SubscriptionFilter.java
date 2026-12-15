package io.floci.aws.services.appsync.graphql.realtime;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * AppSync's enhanced subscription filter: what {@code $util.transform.toSubscriptionFilter} builds, and what
 * {@code $extensions.setSubscriptionFilter} holds each event against.
 *
 * <p>A filter is {@code {"filterGroup":[{"filters":[{"fieldName","operator","value"}]}]}}. An event passes when every
 * filter of at least one group passes.
 */
public final class SubscriptionFilter {

    /** Bounds what a client's nested and/or filter can expand to. A limit of Floci, not of AppSync. */
    private static final int MAX_FILTERS = 10_000;

    private static final Set<String> OPERATORS = Set.of("eq", "ne", "le", "lt", "ge", "gt", "contains", "notContains",
            "beginsWith", "in", "notIn", "between", "containsAny");

    private SubscriptionFilter() {
    }

    /**
     * Builds the filter for a GraphQL filter input, or null when {@code input} is no filter. AppSync copies operators
     * and values unchecked, reads {@code not} as a field of that name, and gives each operator on a field a group of
     * its own.
     *
     * @param ignoredFields fields of {@code input} to leave out, or null
     * @param rules         field conditions each of which is combined with the whole filter, or null
     */
    public static Map<String, Object> of(Object input, Collection<?> ignoredFields, Map<?, ?> rules) {
        List<List<Map<String, Object>>> groups =
                expand(input, ignoredFields == null ? List.of() : ignoredFields);
        if (groups == null) {
            return null;
        }
        if (rules != null) {
            List<List<Map<String, Object>>> required = new ArrayList<>();
            rules.forEach((field, conditions) -> {
                if (conditions instanceof Map<?, ?> operators) {
                    required.addAll(conditions(field, operators));
                }
            });
            groups = combine(groups, required);
        }
        List<Map<String, Object>> filterGroup = new ArrayList<>();
        for (List<Map<String, Object>> filters : groups) {
            filterGroup.add(entry("filters", filters));
        }
        return entry("filterGroup", filterGroup);
    }

    /** The groups of one filter object; null when it, or a part of it, is not one. */
    private static List<List<Map<String, Object>>> expand(Object input, Collection<?> ignoredFields) {
        if (!(input instanceof Map<?, ?> filter)) {
            return null;
        }
        List<List<Map<String, Object>>> groups = List.of();
        for (Map.Entry<?, ?> entry : filter.entrySet()) {
            String field = String.valueOf(entry.getKey());
            if (ignoredFields.contains(field)) {
                continue;
            }
            List<List<Map<String, Object>>> alternatives = new ArrayList<>();
            if ("and".equals(field) || "or".equals(field)) {
                if (!(entry.getValue() instanceof List<?> parts)) {
                    return null;
                }
                for (Object part : parts) {
                    List<List<Map<String, Object>>> nested = expand(part, ignoredFields);
                    if (nested == null) {
                        return null;
                    }
                    if ("and".equals(field)) {
                        alternatives = combine(alternatives, nested);
                    } else {
                        alternatives.addAll(nested);
                    }
                }
            } else if (entry.getValue() instanceof Map<?, ?> operators) {
                alternatives = conditions(field, operators);
            } else {
                return null;
            }
            groups = combine(groups, alternatives);
        }
        return groups;
    }

    private static List<List<Map<String, Object>>> conditions(Object field, Map<?, ?> operators) {
        List<List<Map<String, Object>>> groups = new ArrayList<>();
        operators.forEach((operator, value) -> {
            Map<String, Object> condition = entry("fieldName", String.valueOf(field));
            condition.put("operator", String.valueOf(operator));
            condition.put("value", value);
            groups.add(List.of(condition));
        });
        return groups;
    }

    /** Every group of one side joined with every group of the other. A side without groups asks for nothing. */
    private static List<List<Map<String, Object>>> combine(List<List<Map<String, Object>>> left,
                                                           List<List<Map<String, Object>>> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return left.isEmpty() ? right : left;
        }
        long size = (long) size(left) * right.size() + (long) size(right) * left.size();
        if (size > MAX_FILTERS) {
            throw new IllegalArgumentException("subscription filter exceeds " + MAX_FILTERS + " filters");
        }
        List<List<Map<String, Object>>> joined = new ArrayList<>(left.size() * right.size());
        for (List<Map<String, Object>> base : left) {
            for (List<Map<String, Object>> branch : right) {
                List<Map<String, Object>> filters = new ArrayList<>(base);
                filters.addAll(branch);
                joined.add(filters);
            }
        }
        return joined;
    }

    private static int size(List<List<Map<String, Object>>> groups) {
        return groups.stream().mapToInt(List::size).sum();
    }

    private static Map<String, Object> entry(String name, Object value) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put(name, value);
        return map;
    }

    /** Refuses a filter no event could be held against, so the subscriber hears of it instead of waiting. */
    static void validate(Object filter) {
        if (!(filter instanceof Map<?, ?> map) || !(map.get("filterGroup") instanceof List<?> groups)) {
            throw new IllegalArgumentException("A subscription filter must be an object with a filterGroup list");
        }
        for (Object group : groups) {
            if (!(group instanceof Map<?, ?> entry) || !(entry.get("filters") instanceof List<?> filters)) {
                throw new IllegalArgumentException("A subscription filterGroup entry must have a filters list");
            }
            for (Object condition : filters) {
                if (!(condition instanceof Map<?, ?> fields) || !(fields.get("fieldName") instanceof String)
                        || !OPERATORS.contains(String.valueOf(fields.get("operator")))) {
                    throw new IllegalArgumentException("Unsupported subscription filter: " + condition);
                }
            }
        }
    }

    /** Whether {@code event} passes a {@link #validate valid} filter. One without groups lets every event pass. */
    static boolean matches(Object filter, Object event) {
        List<?> groups = (List<?>) ((Map<?, ?>) filter).get("filterGroup");
        return groups.isEmpty() || groups.stream()
                .map(group -> (List<?>) ((Map<?, ?>) group).get("filters"))
                .anyMatch(filters -> filters.stream().allMatch(condition -> passes((Map<?, ?>) condition, event)));
    }

    /**
     * Whether {@code event} carries each argument the subscriber gave, which is how AppSync filters when the resolver
     * set no filter. A null argument asks for events without that field.
     */
    static boolean matchesArguments(Map<String, Object> arguments, Object event) {
        return arguments.entrySet().stream().allMatch(argument -> same(read(event, argument.getKey()), argument.getValue()));
    }

    private static boolean passes(Map<?, ?> condition, Object event) {
        Object actual = read(event, String.valueOf(condition.get("fieldName")));
        Object expected = condition.get("value");
        return switch (String.valueOf(condition.get("operator"))) {
            case "eq" -> same(actual, expected);
            case "ne" -> !same(actual, expected);
            case "lt" -> comparable(actual, expected) && compare(actual, expected) < 0;
            case "le" -> comparable(actual, expected) && compare(actual, expected) <= 0;
            case "gt" -> comparable(actual, expected) && compare(actual, expected) > 0;
            case "ge" -> comparable(actual, expected) && compare(actual, expected) >= 0;
            case "between" -> expected instanceof List<?> range && range.size() == 2
                    && comparable(actual, range.get(0)) && compare(actual, range.get(0)) >= 0
                    && comparable(actual, range.get(1)) && compare(actual, range.get(1)) <= 0;
            case "beginsWith" -> actual instanceof String text && text.startsWith(String.valueOf(expected));
            case "contains" -> contains(actual, expected);
            case "notContains" -> !contains(actual, expected);
            case "containsAny" -> expected instanceof List<?> values
                    && values.stream().anyMatch(value -> contains(actual, value));
            case "in" -> expected instanceof List<?> values && values.stream().anyMatch(value -> same(actual, value));
            case "notIn" -> expected instanceof List<?> values && values.stream().noneMatch(value -> same(actual, value));
            default -> false;
        };
    }

    /** A dotted name reads nested fields. */
    private static Object read(Object event, String fieldName) {
        Object value = event;
        for (String part : fieldName.split("\\.")) {
            value = value instanceof Map<?, ?> map ? map.get(part) : null;
        }
        return value;
    }

    private static boolean contains(Object actual, Object expected) {
        return actual instanceof Collection<?> values ? values.stream().anyMatch(value -> same(value, expected))
                : actual instanceof String text && expected != null && text.contains(String.valueOf(expected));
    }

    private static boolean same(Object actual, Object expected) {
        if (actual instanceof Number && expected instanceof Number) {
            return compare(actual, expected) == 0;
        }
        // An id or enum a resolver returned as another scalar still reads as the text the client sees.
        return Objects.equals(actual, expected) || isScalar(actual) && isScalar(expected)
                && String.valueOf(actual).equals(String.valueOf(expected));
    }

    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    private static boolean comparable(Object actual, Object expected) {
        return actual instanceof Number && expected instanceof Number
                || actual instanceof String && expected instanceof String;
    }

    private static int compare(Object actual, Object expected) {
        return actual instanceof String text ? text.compareTo((String) expected)
                : new BigDecimal(actual.toString()).compareTo(new BigDecimal(expected.toString()));
    }
}

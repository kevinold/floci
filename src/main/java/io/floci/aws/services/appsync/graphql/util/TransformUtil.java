package io.floci.aws.services.appsync.graphql.util;

import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class TransformUtil {

    private final ObjectMapper objectMapper;

    public TransformUtil(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * The DynamoDB filter expression for a GraphQL filter such as {@code {"title": {"contains": "x"}}}:
     * {@code expression}, {@code expressionNames} and {@code expressionValues}, as a resolver's request
     * takes them.
     */
    public Map<String, Object> toDynamoDBFilterExpression(Object input) {
        return toDynamoDbExpression(input);
    }

    /** The same conversion for a write's condition. AppSync does not document it; Amplify's templates call it. */
    public Map<String, Object> toDynamoDBConditionExpression(Object input) {
        return toDynamoDbExpression(input);
    }

    private Map<String, Object> toDynamoDbExpression(Object input) {
        Map<String, Object> source = parseInput(input);
        return source.isEmpty() ? Collections.emptyMap() : new DynamoDbExpression().convert(source);
    }

    public Map<String, Object> toElasticsearchQueryDSL(Object input) {
        return parseInput(input);
    }

    public Map<String, Object> toSubscriptionFilter(Object input) {
        return parseInput(input);
    }

    public Map<String, Object> toSubscriptionFilter(Object input, List<String> filterKeys) {
        Map<String, Object> result = new HashMap<>(toSubscriptionFilter(input));
        if (filterKeys != null && !filterKeys.isEmpty()) {
            result.put("filterKeys", filterKeys);
        }
        return result;
    }

    public Map<String, Object> toSubscriptionFilter(Object input, List<String> filterKeys,
                                                     Map<String, String> headerOverrides) {
        Map<String, Object> result = new HashMap<>(toSubscriptionFilter(input, filterKeys));
        if (headerOverrides != null && !headerOverrides.isEmpty()) {
            result.put("headerOverrides", headerOverrides);
        }
        return result;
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

    private static VtlErrorSignal invalidFilter(String message) {
        return new VtlErrorSignal(message, "MappingTemplate", null, null);
    }

    /**
     * Templates print the result into a JSON request, hand it to {@code $util.toJson} and, as Amplify
     * does, to {@code $util.parseJson}, so it is a map that prints as JSON.
     */
    private final class JsonMap extends LinkedHashMap<String, Object> {
        @Override
        public String toString() {
            return objectMapper.writeValueAsString(this);
        }
    }

    /** A condition, and whether it is an AND or OR of several, which needs parentheses inside another. */
    private record Clause(String text, boolean compound) {
        static Clause join(List<Clause> clauses, String operator) {
            List<Clause> present = clauses.stream().filter(clause -> !clause.text.isEmpty()).toList();
            if (present.size() == 1) {
                return present.getFirst();
            }
            // DynamoDB refuses redundant parentheses, so only a compound condition gets them.
            return new Clause(present.stream()
                    .map(clause -> clause.compound ? "(" + clause.text + ")" : clause.text)
                    .collect(Collectors.joining(" " + operator + " ")), !present.isEmpty());
        }
    }

    private final class DynamoDbExpression {
        private final DynamoDbUtil dynamoDb = new DynamoDbUtil(objectMapper);
        private final Map<String, Object> names = new LinkedHashMap<>();
        private final Map<String, Object> values = new LinkedHashMap<>();

        Map<String, Object> convert(Map<String, Object> filter) {
            Map<String, Object> result = new JsonMap();
            result.put("expression", group(filter, "").text());
            result.put("expressionNames", names);
            result.put("expressionValues", values);
            return result;
        }

        /** Every entry of a filter holds at once; {@code prefix} keeps the value names of nested filters apart. */
        private Clause group(Object filter, String prefix) {
            if (!(filter instanceof Map<?, ?> entries)) {
                throw invalidFilter("A filter must be an object, got: " + filter);
            }
            List<Clause> clauses = new ArrayList<>();
            entries.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (value != null) {
                    switch (name) {
                        case "and" -> clauses.add(list(value, prefix + "and_", "AND"));
                        case "or" -> clauses.add(list(value, prefix + "or_", "OR"));
                        case "not" -> {
                            Clause negated = group(value, prefix + "not_");
                            clauses.add(negated.text().isEmpty() ? negated
                                    : new Clause("NOT (" + negated.text() + ")", false));
                        }
                        default -> clauses.add(field(name, value, prefix));
                    }
                }
            });
            return Clause.join(clauses, "AND");
        }

        private Clause list(Object filters, String prefix, String operator) {
            List<?> entries = filters instanceof List<?> list ? list : List.of(filters);
            List<Clause> clauses = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                clauses.add(group(entries.get(i), prefix + i + "_"));
            }
            return Clause.join(clauses, operator);
        }

        private Clause field(String field, Object conditions, String prefix) {
            if (!(conditions instanceof Map<?, ?> operators)) {
                throw invalidFilter("The filter on " + field + " must be an object of operators, got: " + conditions);
            }
            String name = "#" + field;
            String value = ":" + prefix + field + "_";
            List<Clause> clauses = new ArrayList<>();
            operators.forEach((operator, operand) -> clauses.add(new Clause(
                    "size".equals(operator) && operand instanceof Map<?, ?> sizes
                            ? size(field, name, sizes, value + "size_")
                            : condition(field, name, String.valueOf(operator), operand, value), false)));
            if (!clauses.isEmpty()) {
                names.put(name, field);
            }
            return Clause.join(clauses, "AND");
        }

        private String size(String field, String name, Map<?, ?> sizes, String value) {
            if (sizes.size() != 1) {
                throw invalidFilter("The size filter on " + field + " must have one operator");
            }
            Map.Entry<?, ?> size = sizes.entrySet().iterator().next();
            String operator = String.valueOf(size.getKey());
            return switch (operator) {
                case "eq", "ne", "lt", "le", "gt", "ge", "between" ->
                        condition(field, "size(" + name + ")", operator, size.getValue(), value);
                default -> throw invalidFilter("Unsupported size operator " + operator + " on " + field);
            };
        }

        private String condition(String field, String target, String operator, Object operand, String value) {
            return switch (operator) {
                case "eq" -> target + " = " + bind(value + operator, operand);
                case "ne" -> target + " <> " + bind(value + operator, operand);
                case "lt" -> target + " < " + bind(value + operator, operand);
                case "le" -> target + " <= " + bind(value + operator, operand);
                case "gt" -> target + " > " + bind(value + operator, operand);
                case "ge" -> target + " >= " + bind(value + operator, operand);
                case "between" -> {
                    if (!(operand instanceof List<?> bounds) || bounds.size() != 2) {
                        throw invalidFilter("The between filter on " + field + " must have two values");
                    }
                    yield target + " BETWEEN " + bind(value + "between_1", bounds.getFirst())
                            + " AND " + bind(value + "between_2", bounds.getLast());
                }
                case "contains" -> "contains(" + target + ", " + bind(value + operator, operand) + ")";
                case "notContains" -> "NOT contains(" + target + ", " + bind(value + operator, operand) + ")";
                case "beginsWith" -> "begins_with(" + target + ", " + bind(value + operator, operand) + ")";
                // The list is one value, so an empty one matches nothing instead of failing the request.
                case "in" -> "contains(" + bind(value + operator, operand) + ", " + target + ")";
                case "attributeExists" -> (Boolean.parseBoolean(String.valueOf(operand))
                        ? "attribute_exists(" : "attribute_not_exists(") + target + ")";
                case "attributeType" -> "attribute_type(" + target + ", " + bind(value + operator, operand) + ")";
                default -> throw invalidFilter("Unsupported filter operator " + operator + " on " + field);
            };
        }

        private String bind(String placeholder, Object operand) {
            values.put(placeholder, dynamoDb.toDynamoDB(operand));
            return placeholder;
        }
    }
}

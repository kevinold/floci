package io.floci.aws.services.appsync.graphql.util;

import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class TransformUtil {

    private static final Logger LOG = Logger.getLogger(TransformUtil.class);

    private final ObjectMapper objectMapper;

    public TransformUtil(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * The DynamoDB filter expression for a GraphQL filter such as {@code {"title": {"contains": "x"}}}, as the JSON
     * text AppSync gives: {@code expression}, {@code expressionNames} and {@code expressionValues}. Null, also as on
     * AppSync, for anything that is not such a filter.
     */
    public String toDynamoDBFilterExpression(Object filter) {
        try {
            return new DynamoDbExpression().convert(filter);
        } catch (InvalidFilterException e) {
            LOG.warnv("$util.transform returned null, as AppSync does, for a filter it cannot convert: {0}",
                    e.getMessage());
            return null;
        }
    }

    /** The same conversion for a write's condition. AppSync does not document it; Amplify's templates call it. */
    public String toDynamoDBConditionExpression(Object filter) {
        return toDynamoDBFilterExpression(filter);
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

    private static final class InvalidFilterException extends RuntimeException {
        private InvalidFilterException(String message) {
            super(message);
        }
    }

    private final class DynamoDbExpression {
        private final DynamoDbUtil dynamoDb = new DynamoDbUtil(objectMapper);
        // AppSync writes the placeholders in the order of a hash map that starts with four buckets.
        private final Map<String, Object> names = new HashMap<>(4);
        private final Map<String, Object> values = new HashMap<>(4);

        String convert(Object filter) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("expression", group(filter, ""));
            result.put("expressionNames", names);
            result.put("expressionValues", values);
            return objectMapper.writeValueAsString(result);
        }

        /** Every entry of a filter holds at once; {@code prefix} keeps the value names of nested filters apart. */
        private String group(Object filter, String prefix) {
            List<String> clauses = new ArrayList<>();
            object(filter, "A filter").forEach((key, value) -> {
                String name = String.valueOf(key);
                clauses.add(switch (name) {
                    case "and" -> list(value, prefix + "and_", " AND ");
                    case "or" -> list(value, prefix + "or_", " OR ");
                    case "not" -> not(group(value, prefix + "not_"));
                    default -> field(name, value, prefix);
                });
            });
            return join(clauses, " AND ");
        }

        // AppSync puts no parentheses around the group, so of several fields in it only the first is negated.
        private String not(String group) {
            return group.isEmpty() ? "" : "(NOT " + group + ")";
        }

        private String list(Object filters, String prefix, String operator) {
            if (!(filters instanceof List<?> entries)) {
                throw new InvalidFilterException("and and or take a list, got: " + filters);
            }
            List<String> clauses = new ArrayList<>();
            for (int i = 0; i < entries.size(); i++) {
                clauses.add(group(entries.get(i), prefix + i + "_"));
            }
            return joinInParentheses(clauses, operator);
        }

        private String field(String field, Object conditions, String prefix) {
            names.put("#" + field, field);
            List<String> clauses = new ArrayList<>();
            object(conditions, "The filter on " + field).forEach((key, operand) -> {
                String value = ":" + prefix + field + "_";
                if ("size".equals(key)) {
                    object(operand, "The size filter on " + field).forEach((sizeKey, size) -> clauses.add(
                            size("size(#" + field + ")", String.valueOf(sizeKey), size, value + "size_")));
                } else {
                    clauses.add(condition("#" + field, String.valueOf(key), operand, value));
                }
            });
            return joinInParentheses(clauses.stream().map(clause -> "(" + clause + ")").toList(), " AND ");
        }

        private String size(String target, String operator, Object operand, String value) {
            return switch (operator) {
                case "eq", "ne", "lt", "le", "gt", "ge", "between" -> condition(target, operator, operand, value);
                default -> throw new InvalidFilterException("unsupported size operator " + operator);
            };
        }

        private String condition(String target, String operator, Object operand, String value) {
            return switch (operator) {
                case "eq" -> target + " = " + bind(value + operator, operand);
                case "ne" -> target + " <> " + bind(value + operator, operand);
                case "lt" -> target + " < " + bind(value + operator, operand);
                case "le" -> target + " <= " + bind(value + operator, operand);
                case "gt" -> target + " > " + bind(value + operator, operand);
                case "ge" -> target + " >= " + bind(value + operator, operand);
                case "between" -> {
                    if (!(operand instanceof List<?> bounds) || bounds.size() != 2) {
                        throw new InvalidFilterException("between takes two values, got: " + operand);
                    }
                    yield target + " BETWEEN " + bind(value + "between_start", bounds.getFirst())
                            + " AND " + bind(value + "between_end", bounds.getLast());
                }
                case "contains" -> "contains(" + target + "," + bind(value + operator, operand) + ")";
                case "notContains" -> "NOT contains(" + target + "," + bind(value + operator, operand) + ")";
                case "beginsWith" -> "begins_with(" + target + "," + bind(value + operator, operand) + ")";
                case "in" -> in(target, operand, value + operator);
                case "attributeExists" -> (Boolean.parseBoolean(String.valueOf(operand))
                        ? "attribute_exists(" : "attribute_not_exists(") + target + ")";
                case "attributeType" -> "attribute_type(" + target + ","
                        + bind(value + operator, attributeType(operand)) + ")";
                default -> throw new InvalidFilterException("unsupported operator " + operator + " on " + target);
            };
        }

        private String in(String target, Object operand, String value) {
            if (!(operand instanceof List<?> options)) {
                throw new InvalidFilterException("in takes a list, got: " + operand);
            }
            if (options.isEmpty()) {
                return "null";
            }
            List<String> placeholders = new ArrayList<>();
            for (Object option : options) {
                placeholders.add(bind(value + "_" + placeholders.size(), option));
            }
            return target + " IN (" + String.join(", ", placeholders) + ")";
        }

        /** The operand is a name from Amplify's ModelAttributeTypes enum, not DynamoDB's own type letter. */
        private String attributeType(Object name) {
            return switch (String.valueOf(name)) {
                case "string" -> "S";
                case "number" -> "N";
                case "binary" -> "B";
                case "bool" -> "BOOL";
                case "list" -> "L";
                case "map" -> "M";
                case "stringSet" -> "SS";
                case "numberSet" -> "NS";
                case "binarySet" -> "BS";
                case "_null" -> "NULL";
                default -> throw new InvalidFilterException("unknown attributeType " + name);
            };
        }

        private String bind(String placeholder, Object operand) {
            values.put(placeholder, attributeValue(operand));
            return placeholder;
        }

        /** AppSync's text form: a number unquoted, and a null as {@code {"NULL": null}}. */
        private Map<String, Object> attributeValue(Object value) {
            return switch (value) {
                case null -> Collections.singletonMap("NULL", null);
                case Number number -> Map.of("N", number);
                case List<?> list -> Map.of("L", list.stream().map(this::attributeValue).toList());
                default -> dynamoDb.toDynamoDB(value);
            };
        }

        private static Map<?, ?> object(Object value, String what) {
            if (value instanceof Map<?, ?> map) {
                return map;
            }
            throw new InvalidFilterException(what + " must be an object, got: " + value);
        }

        private static String join(List<String> clauses, String operator) {
            return clauses.stream().filter(clause -> !clause.isEmpty()).collect(Collectors.joining(operator));
        }

        private static String joinInParentheses(List<String> clauses, String operator) {
            boolean several = clauses.stream().filter(clause -> !clause.isEmpty()).count() > 1;
            return several ? "(" + join(clauses, operator) + ")" : join(clauses, operator);
        }
    }
}

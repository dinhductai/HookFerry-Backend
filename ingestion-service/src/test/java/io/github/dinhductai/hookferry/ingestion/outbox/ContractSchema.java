package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Checks JSON against a schema from {@code contracts}. A deliberately small check, not a JSON Schema validator (none is
 * an approved dependency): it understands the keywords the message schemas use ({@code type}, {@code const},
 * {@code pattern}, {@code format} uuid and date-time, {@code minimum}, {@code required}, {@code properties},
 * {@code items}, {@code prefixItems}, {@code minItems}, {@code maxItems}) and ignores the others. It also refuses any
 * property the schema does not declare, so a producer sends exactly the documented fields.
 */
final class ContractSchema {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern UUID =
            Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

    private ContractSchema() {}

    /** A resource next to {@link EventAcceptedV1}, such as its schema or example. */
    static JsonNode eventAcceptedResource(String name) {
        try (InputStream in = EventAcceptedV1.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("No resource " + name + " next to EventAcceptedV1");
            }
            return JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode parse(byte[] json) {
        return JSON.readTree(json);
    }

    /** @return each place where {@code value} breaks {@code schema}, as {@code path: problem}; empty if none */
    static List<String> violations(JsonNode schema, JsonNode value) {
        List<String> problems = new ArrayList<>();
        check(schema, value, "$", problems);
        return problems;
    }

    private static void check(JsonNode schema, JsonNode value, String path, List<String> problems) {
        JsonNode type = schema.get("type");
        if (type != null && !hasType(type, value)) {
            problems.add(path + ": is not " + type);
            return;
        }
        JsonNode constant = schema.get("const");
        if (constant != null && !constant.equals(value)) {
            problems.add(path + ": is not " + constant);
        }
        if (value.isString()) {
            checkString(schema, value.stringValue(), path, problems);
        }
        JsonNode minimum = schema.get("minimum");
        if (minimum != null && value.isIntegralNumber() && value.longValue() < minimum.longValue()) {
            problems.add(path + ": is below " + minimum);
        }
        if (value.isObject()) {
            checkObject(schema, value, path, problems);
        }
        if (value.isArray()) {
            checkArray(schema, value, path, problems);
        }
    }

    private static void checkString(JsonNode schema, String value, String path, List<String> problems) {
        JsonNode pattern = schema.get("pattern");
        if (pattern != null
                && !Pattern.compile(pattern.stringValue()).matcher(value).find()) {
            problems.add(path + ": does not match " + pattern.stringValue());
        }
        JsonNode format = schema.get("format");
        if (format != null && !hasFormat(format.stringValue(), value)) {
            problems.add(path + ": is not a " + format.stringValue());
        }
    }

    private static void checkObject(JsonNode schema, JsonNode value, String path, List<String> problems) {
        JsonNode required = schema.get("required");
        if (required != null) {
            for (JsonNode name : required.values()) {
                if (!value.has(name.stringValue())) {
                    problems.add(path + ": misses " + name.stringValue());
                }
            }
        }
        JsonNode properties = schema.get("properties");
        for (String name : value.propertyNames()) {
            JsonNode propertySchema = properties == null ? null : properties.get(name);
            if (propertySchema == null) {
                problems.add(path + ": has the undeclared property " + name);
            } else {
                check(propertySchema, value.get(name), path + "." + name, problems);
            }
        }
    }

    private static void checkArray(JsonNode schema, JsonNode value, String path, List<String> problems) {
        JsonNode minItems = schema.get("minItems");
        if (minItems != null && value.size() < minItems.intValue()) {
            problems.add(path + ": has fewer than " + minItems + " items");
        }
        JsonNode maxItems = schema.get("maxItems");
        if (maxItems != null && value.size() > maxItems.intValue()) {
            problems.add(path + ": has more than " + maxItems + " items");
        }
        JsonNode prefixItems = schema.get("prefixItems");
        int prefixSize = prefixItems == null ? 0 : prefixItems.size();
        for (int i = 0; i < Math.min(prefixSize, value.size()); i++) {
            check(prefixItems.get(i), value.get(i), path + "[" + i + "]", problems);
        }
        JsonNode items = schema.get("items");
        for (int i = prefixSize; items != null && i < value.size(); i++) {
            check(items, value.get(i), path + "[" + i + "]", problems);
        }
    }

    private static boolean hasType(JsonNode type, JsonNode value) {
        if (type.isArray()) {
            return type.values().stream().anyMatch(one -> hasType(one, value));
        }
        return switch (type.stringValue()) {
            case "string" -> value.isString();
            case "integer" -> value.isIntegralNumber();
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "null" -> value.isNull();
            default -> throw new IllegalArgumentException("Unsupported type " + type);
        };
    }

    private static boolean hasFormat(String format, String value) {
        return switch (format) {
            case "uuid" -> UUID.matcher(value).matches();
            case "date-time" -> {
                try {
                    OffsetDateTime.parse(value);
                    yield true;
                } catch (DateTimeParseException e) {
                    yield false;
                }
            }
            default -> throw new IllegalArgumentException("Unsupported format " + format);
        };
    }
}

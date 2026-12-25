package de.remsfal.testdata;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Reads a deliberately limited SQL format. No model output is executed here. */
final class Dataset {
    static final ObjectMapper JSON = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    static final String MANAGER = "00000000-0000-0000-0000-000000000000";

    // This is the write boundary for the isolated import, never a filter for the model's schema.
    static final List<String> WRITABLE = List.of("addresses", "organizations", "organization_employees",
        "projects", "project_organizations", "properties", "buildings", "sites", "apartments", "commercials",
        "contractors", "tenants", "rental_agreements", "rental_agreement_tenants",
        "apartment_rents", "commercial_rents");

    private static final Pattern INSERT = Pattern.compile(
        "INSERT INTO public\\.([a-z][a-z0-9_]*) *\\(([a-z0-9_, ]+)\\) VALUES *\\((.*)\\);");
    // Match one complete literal at the current position. Only doubled apostrophes escape a quote.
    private static final Pattern VALUE = Pattern.compile(
        " *('(?:[^'\\\\\\p{Cntrl}]|'')*+'|-?[0-9]+(?:\\.[0-9]+)?|NULL|TRUE|FALSE) *");
    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern DECIMAL = Pattern.compile("numeric\\((\\d+),(\\d+)\\)");

    final Map<String, List<JsonNode>> data = new LinkedHashMap<>();
    private final Map<String, Set<List<String>>> keys = new HashMap<>();
    private final List<String> errors = new ArrayList<>();
    private final String script;

    Dataset(String script, SchemaReader.Schema schema) {
        this.script = script;
        for (String name : WRITABLE) {
            data.put(name, new ArrayList<>());
            keys.put(name, new HashSet<>());
        }
        var lines = script.lines().toList();
        if (lines.size() < 2 || !lines.getFirst().equals("BEGIN;") || !lines.getLast().equals("COMMIT;")) {
            errors.add("Expected BEGIN; and COMMIT; on separate lines");
            return;
        }
        for (int i = 1; i < lines.size() - 1; i++) {
            if (lines.get(i).isEmpty()) {
                continue;
            }
            try {
                readInsert(lines.get(i), schema);
            } catch (IllegalArgumentException error) {
                errors.add("Line " + (i + 1) + ": " + error.getMessage());
            }
        }
        if (script.indexOf(MANAGER) != script.lastIndexOf(MANAGER) || rows("organization_employees").size() != 1) {
            errors.add("Expected the manager placeholder exactly once as organization employee");
        }
    }

    private void readInsert(String line, SchemaReader.Schema schema) {
        var match = INSERT.matcher(line);
        if (!match.matches()) {
            throw new IllegalArgumentException("Expected one INSERT INTO public.table (columns) VALUES (literals)");
        }
        String name = match.group(1);
        var table = schema.tables().get(name);
        if (!WRITABLE.contains(name) || table == null) {
            throw new IllegalArgumentException("Unknown or protected table " + name);
        }
        ObjectNode row = JSON.createObjectNode();
        String values = match.group(3);
        var literal = VALUE.matcher(values);
        int start = 0;
        for (String field : match.group(2).split(",", -1)) {
            String column = field.trim();
            if (row.has(column) || !column.matches("[a-z][a-z0-9_]*")) {
                throw new IllegalArgumentException("Invalid or repeated column " + column);
            }
            if (start > 0) {
                if (start >= values.length() || values.charAt(start) != ',') {
                    throw new IllegalArgumentException("Missing comma or value before " + column);
                }
                start++;
            }
            if (!literal.region(start, values.length()).lookingAt()) {
                throw new IllegalArgumentException("Expected literal for " + column);
            }
            readValue(row, table.column(column), literal.group(1));
            start = literal.end();
        }
        if (start != values.length()) {
            throw new IllegalArgumentException("Unexpected text or extra values after last literal");
        }
        checkRow(name, table, row);
        data.get(name).add(row);
    }

    private void readValue(ObjectNode row, SchemaReader.Column column, String value) {
        String name = column.name();
        String type = column.type();
        if (value.equals("NULL") && !column.required()) {
            row.putNull(name);
            return;
        }
        if (value.startsWith("'")) {
            String text = value.substring(1, value.length() - 1).replace("''", "'");
            checkText(name, type, text);
            row.put(name, text);
            return;
        }
        if (type.equals("boolean") && (value.equals("TRUE") || value.equals("FALSE"))) {
            row.put(name, value.equals("TRUE"));
            return;
        }
        if (value.matches("-?[0-9]+(\\.[0-9]+)?")) {
            if (type.equals("integer") && !value.contains(".")) {
                row.put(name, Integer.parseInt(value));
                return;
            }
            var decimal = DECIMAL.matcher(type);
            if (decimal.matches()) {
                var number = new BigDecimal(value);
                int scale = Integer.parseInt(decimal.group(2));
                int digits = Integer.parseInt(decimal.group(1)) - scale;
                if (number.scale() <= scale && number.precision() - number.scale() <= digits) {
                    row.put(name, number);
                    return;
                }
            }
        }
        throw new IllegalArgumentException(name + ": expected " + type);
    }

    private void checkText(String name, String type, String text) {
        if (type.equals("uuid")) {
            if (!UUID_FORMAT.matcher(text).matches()) {
                throw new IllegalArgumentException(name + ": invalid UUID");
            }
        } else if (type.equals("date")) {
            try {
                if (!LocalDate.parse(text).toString().equals(text) || !text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")
                        || text.startsWith("0000")) {
                    throw new IllegalArgumentException(name + ": expected YYYY-MM-DD");
                }
            } catch (DateTimeParseException error) {
                throw new IllegalArgumentException(name + ": invalid date", error);
            }
        } else if (type.startsWith("character varying(") || type.equals("text")) {
            int max = type.equals("text") ? Integer.MAX_VALUE : Integer.parseInt(type.replaceAll("\\D", ""));
            if (text.isBlank() || text.codePointCount(0, text.length()) > max) {
                throw new IllegalArgumentException(name + ": blank or too long");
            }
        } else {
            throw new IllegalArgumentException(name + ": unexpected quoted value for " + type);
        }
    }

    private void checkRow(String name, SchemaReader.Table table, ObjectNode row) {
        for (var column : table.columns()) {
            if (column.required() && column.defaultValue() == null && !row.hasNonNull(column.name())) {
                throw new IllegalArgumentException(name + ": missing " + column.name());
            }
        }
        if (name.equals("organization_employees") && (!row.path("employee_id").asText().equals(MANAGER)
                || !row.path("employee_role").asText().equals("OWNER"))) {
            throw new IllegalArgumentException("Invalid manager placeholder or employee role");
        }
        if (name.equals("project_organizations") && !row.path("organization_role").asText().equals("PROPRIETOR")) {
            throw new IllegalArgumentException("Expected PROPRIETOR for the managing organization");
        }
        if (name.endsWith("_rents") && !Set.of("WEEKLY", "MONTHLY").contains(row.path("billing_cycle").asText())) {
            throw new IllegalArgumentException("Unsupported REMSFAL billing cycle");
        }
        for (var reference : table.references()) {
            if (!row.hasNonNull(reference.column())) {
                continue;
            }
            if (name.equals("organization_employees") && reference.column().equals("employee_id")) {
                continue;
            }
            var parentKeys = keys.get(reference.table());
            String value = row.get(reference.column()).asText();
            if (parentKeys == null || !reference.target().equals("id") || !parentKeys.contains(List.of(value))) {
                throw new IllegalArgumentException(name + "." + reference.column()
                    + ": missing or not yet inserted reference " + value);
            }
        }
        var key = table.primaryKey().stream().map(field -> row.path(field).asText()).toList();
        if (key.isEmpty() || !keys.get(name).add(key)) {
            throw new IllegalArgumentException(name + ": missing or duplicate primary key");
        }
    }

    List<JsonNode> rows(String table) {
        return data.get(table);
    }

    List<JsonNode> matching(String table, String column, String value) {
        return rows(table).stream().filter(row -> value.equals(row.path(column).asText())).toList();
    }

    Map<String, Integer> counts() {
        var counts = new LinkedHashMap<String, Integer>();
        data.forEach((name, rows) -> counts.put(name, rows.size()));
        return counts;
    }

    List<String> errors() {
        return List.copyOf(errors);
    }

    String forManager(UUID manager) {
        if (!errors.isEmpty() || manager.toString().equals(MANAGER)) {
            throw new IllegalArgumentException("Invalid script or missing manager ID");
        }
        return script.replace(MANAGER, manager.toString());
    }
}

package de.remsfal.testdata;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GeneratorTest {

    @TempDir
    Path root;

    private Path schemaFile;
    private Path run;
    private SchemaReader.Schema schema;
    private Scenario.Plan plan;
    private String script;
    private final UUID manager = UUID.fromString("4705684f-bb2c-4c8f-b582-cb59a8ec577f");

    @BeforeEach
    void readFixture() throws IOException {
        try (var metadata = getClass().getResourceAsStream("schema.json");
                var settings = getClass().getResourceAsStream("plan.json");
                var example = getClass().getResourceAsStream("example.sql")) {
            schema = Dataset.JSON.readValue(metadata, SchemaReader.Schema.class);
            plan = Dataset.JSON.readValue(settings, Scenario.Plan.class);
            script = new String(example.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String first(String table) {
        return script.lines().filter(line -> line.startsWith("INSERT INTO public." + table + " ")).findFirst()
            .orElseThrow();
    }

    private String change(String table, String before, String after) {
        var line = first(table);
        assertTrue(line.contains(before), line);
        return script.replace(line, line.replace(before, after));
    }

    private void invalid(String sql, String message) {
        Dataset dataset = new Dataset(sql, schema);
        String errors = String.join("\n", dataset.errors());
        assertTrue(errors.contains(message), errors);
        assertThrows(IllegalArgumentException.class, () -> dataset.forManager(manager));
    }

    private Scenario assess(String sql) {
        var dataset = new Dataset(sql, schema);
        assertTrue(dataset.errors().isEmpty(), dataset.errors().toString());
        return new Scenario(dataset, plan);
    }

    private void deviation(String sql, String id, String reason) {
        var issues = assess(sql).issues;
        assertTrue(issues.get(id).toString().contains(reason), issues.toString());
    }

    @Test
    void rejectInvalidJson() {
        for (String raw : List.of("{", "{\"projects\":[],\"projects\":[]}", "{} {}")) {
            assertThrows(IOException.class, () -> Dataset.JSON.readTree(raw));
        }
    }

    @Test
    void refuseIncompleteAndMissingAnswers() throws Exception {
        for (String raw : List.of("{}", "{\"status\":\"incomplete\"}",
                "{\"status\":\"completed\",\"output\":[{\"type\":\"message\","
                    + "\"content\":[{\"type\":\"refusal\"}]}]}")) {
            assertThrows(IOException.class, () -> Generator.extract(Dataset.JSON.readTree(raw)));
        }
        var completed = Dataset.JSON.readTree("""
            {"status":"completed","output":[{"type":"reasoning"},{"type":"message",
              "content":[{"type":"output_text","text":"BEGIN;"}]}]}
            """);
        assertEquals("BEGIN;", Generator.extract(completed));
    }

    @Test
    void sanitizeProviderErrorResponses() {
        for (String body : List.of("", "<html>", "{\"error\":{\"code\":\"sensitive value\"}}")) {
            assertEquals("unknown", Generator.errorCode(body.getBytes(StandardCharsets.UTF_8)));
        }
        byte[] raw = "{\"error\":{\"code\":\"rate_limited\"}}".getBytes(StandardCharsets.UTF_8);
        assertEquals("rate_limited", Generator.errorCode(raw));
    }

    @Test
    void preserveScriptExceptLocalAccount() {
        var example = assess(script);
        assertEquals(script.replace(Dataset.MANAGER, manager.toString()), example.dataset.forManager(manager));
        assertEquals(201, example.dataset.counts().values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(30, example.metrics.get("units"));
        assertEquals(27, example.metrics.get("rented"));
        assertEquals(3, example.metrics.get("vacant"));
        assertTrue(example.issues.values().stream().allMatch(List::isEmpty));
        assertThrows(IllegalArgumentException.class, () -> example.dataset.forManager(new UUID(0, 0)));
    }

    @Test
    void requireSingleTransaction() {
        invalid(script.replace("BEGIN;", ""), "BEGIN");
        invalid(script.replace("COMMIT;", ""), "COMMIT");
        invalid(script + "\nSELECT 1;", "COMMIT");
        invalid("No SQL\n" + script, "BEGIN");
        invalid(script.replace("BEGIN;", "BEGIN;\nCOMMIT;"), "Expected one INSERT");
    }

    @Test
    void rejectAdditionalStatementsAndExpressions() {
        for (String extra : List.of("SELECT 1;", "DELETE FROM public.projects;", "-- comment", " ")) {
            invalid(script.replace("BEGIN;", "BEGIN;\n" + extra), "Expected one INSERT");
        }
        for (String value : List.of("sqrt(50)", "1+1", "(SELECT 5)", "12::numeric", "2); SELECT 1; --", "1, 2")) {
            invalid(script.replace("64.25", value), "Line ");
        }
        for (String value : List.of("O'Brien", "title' || 'more", "a\\b", "'); DELETE FROM public.projects; --")) {
            invalid(script.replace("Wohnung 1.01", value), "Line ");
        }
    }

    @Test
    void parseQuotedPunctuationAndVariableColumnOrder() {
        var sql = change("apartments", "title, living_space", "living_space,title")
            .replace("'Wohnung 1.01', 64.25", "64.25,'Haus O''Brien, West; Hof'");
        var row = assess(sql).dataset.rows("apartments").getFirst();
        assertEquals("Haus O'Brien, West; Hof", row.get("title").asText());
        assertEquals(64.25, row.get("living_space").asDouble());
    }

    @Test
    void rejectUnknownColumnsAndProtectedTables() {
        invalid(change("buildings", "title", "unknown"), "Unknown column");
        invalid(change("buildings", "title", "id"), "repeated column");
        for (String name : List.of("users", "user_identities", "project_memberships", "email_login_codes", "foo")) {
            invalid(change("buildings", "public.buildings", "public." + name), "protected table");
        }
        invalid(script.replace("public.", "other."), "Expected one INSERT");
    }

    @Test
    void distinguishMissingColumnsFromOptionalFieldsAndDefaults() {
        var sql = change("apartments", ", title", "").replace("'Wohnung 1.01', ", "");
        invalid(sql, "missing title");
        invalid(change("apartments", "'Wohnung 1.01'", "NULL"), "expected character varying");
        invalid(change("apartments", ", 64.25", ""), "Missing comma");
        assess(change("projects", "title,", "read_only, title,")
            .replace("'Projekt Birkenhof'", "FALSE, 'Projekt Birkenhof'"));
        assess(change("buildings", "title", "description, title")
            .replace("'Wohngebäude Birkenhof 1'", "NULL, 'Wohngebäude Birkenhof 1'"));
    }

    @Test
    void rejectDuplicateSimpleAndCompositeKeys() {
        var tables = List.of("projects", "project_organizations", "rental_agreement_tenants", "apartment_rents");
        for (String table : tables) {
            invalid(script.replace("COMMIT;", first(table) + "\nCOMMIT;"), "duplicate primary key");
        }
    }

    @Test
    void rejectMissingAndLateReferences() {
        invalid(change("apartments", "50000000-", "a0000000-"), "not yet inserted");
        var line = first("buildings");
        invalid(script.replace(line, "").replace("COMMIT;", line + "\nCOMMIT;"), "not yet inserted");
        invalid(change("rental_agreement_tenants", "70000000-", "b0000000-"), "not yet inserted");
    }

    @Test
    void rejectBadSizesAndWrongType() {
        for (String value : List.of("1.234", "100000000", "'50'")) {
            invalid(script.replace("64.25", value), "numeric");
        }
        deviation(script.replace("64.25", "0"), "S2", "positive living space");
        deviation(script.replace("64.25", "-1"), "S2", "positive living space");
    }

    @Test
    void requireOnlyTheLocalOwner() {
        invalid(script.replace("PROPRIETOR", "MANAGER"), "Expected PROPRIETOR");
        invalid(script.replace("OWNER", "STAFF"), "placeholder or employee role");
        invalid(script.replace(Dataset.MANAGER, manager.toString()), "placeholder or employee role");
        invalid(script.replace("Wohnung 1.01", Dataset.MANAGER), "exactly once");
        invalid(script.replace(first("organization_employees"), ""), "exactly once");
        invalid(change("tenants", "last_name", "user_id")
            .replace("'Hain'", "'" + manager + "'"), "not yet inserted");
    }

    @Test
    void rejectInvalidTitlesKeysAndDates() {
        invalid(script.replace("Wohnung 1.01", "a".repeat(256)), "blank or too long");
        invalid(script.replace("Wohnung 1.01", " "), "blank or too long");
        invalid(script.replace("50000000-0000-4000-8000-000000000001", "G1"), "invalid UUID");
        invalid(script.replace("2025-01-01", "2025-02-29"), "invalid date");
        invalid(script.replace("MONTHLY", "YEARLY"), "billing cycle");
    }

    @Test
    void missingOrganizationOrPropertyFailsAccessAssessment() {
        deviation(script.replace(first("project_organizations"), ""), "S1", "managing proprietor");
        String extra = first("properties").replace("30000000-", "b0000000-");
        deviation(script.replace("COMMIT;", extra + "\nCOMMIT;"), "S1", "one property");
    }

    @Test
    void checkBuildingTypeMixAndOutdoorFacilities() {
        deviation(script.replace("Wohngebäude", "Bürogebäude"), "S2", "building title");
        deviation(script.replace(first("sites"), ""), "S2", "garden/parking");
        deviation(script.replace("Garten Birkenhof", "Garten am Stellplatz"), "S2", "outdoor facility");
        deviation(script.replace("Büro 2.01", "Einheit 2.01"), "S2", "office building");
        deviation(script.replace(script.lines().filter(s -> s.contains("Wohnung 1.10")).findFirst().orElseThrow(), ""),
            "S2", "wrong number");
    }

    @Test
    void rejectCrossProjectLinksEvenIfKeysExist() {
        String first = "20000000-0000-4000-8000-000000000001";
        String second = "20000000-0000-4000-8000-000000000002";
        String otherProject = script.lines().filter(line -> line.contains("Projekt Uferbogen"))
            .findFirst().orElseThrow();
        for (String table : List.of("apartments", "buildings", "sites", "tenants", "rental_agreements")) {
            String sql = change(table, first, second).replace(otherProject, "")
                .replace(first("projects"), first("projects") + "\n" + otherProject);
            String scenario = table.equals("tenants") || table.equals("rental_agreements") ? "S3" : "S2";
            deviation(sql, scenario, "project does not");
        }
        deviation(change("commercials", second, first), "S2", "project does not");
    }

    private String withEnd(String endDate) {
        return change("rental_agreements", "start_of_rental", "start_of_rental, end_of_rental")
            .replaceFirst("'2025-01-01'", "'2025-01-01', '" + endDate + "'");
    }

    @Test
    void countDistinctOccupiedUnitsOnInclusiveReferenceDate() {
        assertEquals(27, assess(withEnd("2026-12-01")).rentedUnits.size());
        assertEquals(26, assess(withEnd("2026-11-30")).rentedUnits.size());
        deviation(withEnd("2024-12-01"), "S3", "ends before");
        deviation(script.replace("2025-01-01", "2027-01-01"), "S3", "occupied units");
        deviation(script.replace(first("rental_agreement_tenants"), ""), "S3", "without a tenant");
        deviation(script.replace(first("commercial_rents"), ""), "S3", "without a unit");
        deviation(change("apartment_rents", "2025-01-01", "2024-01-01"), "S3", "payment dates");
        deviation(change("apartment_rents", "706.75", "-1"), "S3", "positive basic rent");
    }

    @Test
    void doNotDoubleCountTenantsOrOverlappingLeases() {
        String tenant = first("rental_agreement_tenants").replace("70000000-0000-4000-8000-000000000001",
            "70000000-0000-4000-8000-000000000002");
        assertEquals(27, assess(script.replace("COMMIT;", tenant + "\nCOMMIT;")).rentedUnits.size());
        String unit = first("apartment_rents").replace("80000000-0000-4000-8000-000000000001",
            "80000000-0000-4000-8000-000000000002").replace("2025-01-01", "2025-02-01");
        deviation(script.replace("COMMIT;", unit + "\nCOMMIT;"), "S3", "overlapping");
    }

    @Test
    void countDifferentContractorsWithinEachProject() {
        deviation(script.replace(first("contractors"), ""), "S4", "too few");
        deviation(script.replace("Sanitär Birkenhof GmbH", " ELEKTROTECHNIK  Birkenhof GmbH "), "S4", "duplicate");
        deviation(change("contractors", "'Elektrotechnik'", "NULL"), "S4", "missing trade");
    }

    @Test
    void requireFeasiblePlan() {
        assertThrows(IllegalArgumentException.class,
            () -> new Scenario.Plan(List.of(1, 2), 10, 90, 15, "2026-12-01"));
        assertThrows(IllegalArgumentException.class,
            () -> new Scenario.Plan(List.of(1, 1, 6), 10, 90, 15, "2026-12-01"));
        assertThrows(IllegalArgumentException.class,
            () -> new Scenario.Plan(List.of(1, 1, 1), 11, 90, 15, "2026-12-01"));
    }

    private void prepare() throws Exception {
        schemaFile = root.resolve("input-schema.json");
        Dataset.JSON.writeValue(schemaFile.toFile(), schema);
        run = root.resolve("request");
        Generator.run("prepare", schemaFile.toString(), run.toString());
    }

    @Test
    void prepareDoesNotContactModelOrReadAccount() throws Exception {
        prepare();
        var request = Dataset.JSON.readTree(run.resolve("request.json").toFile());
        assertEquals("gpt-6.2-sol", request.get("model").asText());
        assertEquals("low", request.at("/reasoning/effort").asText());
        assertFalse(request.has("text"));
        String prompt = request.get("input").asText();
        assertTrue(prompt.contains("INSERT INTO public."));
        assertEquals(30, schema.tables().size());
        assertTrue(prompt.endsWith(Dataset.JSON.writeValueAsString(schema.tables())));
        assertTrue(prompt.contains("\"users\":"));
        assertTrue(prompt.contains("\"rental_agreement_keys\":"));
        assertTrue(prompt.contains("\"constraints\":"));
        assertTrue(prompt.contains("\"indexes\":"));
        assertFalse(prompt.contains("\"rows\":"));
        assertFalse(prompt.contains("Hausverwaltung Wiesenblick"));
        assertFalse(request.get("store").asBoolean());
        assertFalse(request.get("input").asText().contains("@remsfal.dev"));
        assertFalse(Files.exists(run.resolve("http.json")));
    }

    @Test
    void preserveAdditionalSchemaMetadataAndRejectPilotInput() throws Exception {
        schema.tables().put("additional", schema.tables().get("addresses"));
        prepare();
        assertTrue(Files.readString(run.resolve("prompt.txt")).contains("\"additional\":{\"columns\""));
        schema.tables().remove("users");
        Dataset.JSON.writeValue(schemaFile.toFile(), schema);
        Path output = root.resolve("old");
        assertThrows(IOException.class, () -> Generator.run("prepare", schemaFile.toString(), output.toString()));
        assertFalse(Files.exists(output.resolve("request.json")));
    }

    @Test
    void distinguishBusinessFindingsFromImportErrors() throws Exception {
        prepare();
        Files.writeString(run.resolve("model.sql"), script.replace(first("contractors"), ""));
        var output = root.resolve("sql");
        Generator.run("sql", run.toString(), manager.toString(), output.toString());
        assertTrue(Files.exists(output.resolve("seed.sql")));
        var technical = Dataset.JSON.readTree(output.resolve("validation.json").toFile());
        var assessment = Dataset.JSON.readTree(output.resolve("assessment.json").toFile());
        assertTrue(technical.path("errors").isEmpty());
        assertEquals(1, assessment.at("/issues/S4").size());
    }

    @Test
    void rejectWrongArguments() {
        assertThrows(IllegalArgumentException.class, () -> Generator.run("unknown"));
        assertThrows(IllegalArgumentException.class, () -> Generator.run("prepare", "schema.json"));
        assertThrows(IllegalArgumentException.class, () -> Generator.run("sql", "run"));
        assertThrows(IllegalArgumentException.class, () -> Generator.run("schema"));
    }

    @Test
    void customPlanAndPromptAreReproducible() throws Exception {
        prepare();
        var settings = Files.createDirectory(root.resolve("settings"));
        Files.writeString(settings.resolve("prompt.txt"), "Generate test data.");
        Files.copy(run.resolve("template-config.json"), settings.resolve("config.json"));
        var larger = new Scenario.Plan(List.of(1, 2, 3), 10, 90, 15, "2026-12-01");
        assertEquals(54, larger.rented());
        Dataset.JSON.writeValue(settings.resolve("plan.json").toFile(), larger);
        String first = preparePrompt(settings, "first");
        String second = preparePrompt(settings, "second");
        assertTrue(first.startsWith("Generate test data."));
        assertTrue(first.contains("\"buildingsPerProperty\":[1,2,3]"));
        assertEquals(first, second);
    }

    private String preparePrompt(Path settings, String folder) throws Exception {
        Path output = root.resolve(folder);
        Generator.run("prepare", schemaFile.toString(), output.toString(), settings.toString());
        return Files.readString(output.resolve("prompt.txt"));
    }

    @Test
    void archiveIsNotOverwritten() throws Exception {
        prepare();
        assertThrows(IOException.class, () -> Generator.run("prepare", schemaFile.toString(), run.toString()));
    }

    @Test
    void invalidInputNeverCreatesSql() throws Exception {
        prepare();
        String user = UUID.randomUUID().toString();
        for (String invalid : new String[]{"", "{", "[]", "null", "{\"users\":[]}"}) {
            Files.writeString(run.resolve("model.sql"), invalid);
            var output = root.resolve(UUID.randomUUID().toString());
            assertThrows(IOException.class, () -> Generator.run("sql", run.toString(), user, output.toString()));
            assertTrue(Files.exists(output.resolve("validation.json")));
            assertFalse(Files.exists(output.resolve("seed.sql")));
        }
    }

    @Test
    void writeOfflineScriptWithLocalAccount() throws Exception {
        prepare();
        Files.writeString(run.resolve("model.sql"), script);
        var output = root.resolve("sql");
        Generator.run("sql", run.toString(), manager.toString(), output.toString());
        var sql = Files.readString(output.resolve("seed.sql"));
        assertTrue(sql.contains(manager.toString()));
        assertEquals(script.replace(Dataset.MANAGER, manager.toString()), sql);
        assertEquals(script, Files.readString(output.resolve("model.sql")));
        assertEquals(201, sql.lines().filter(line -> line.startsWith("INSERT")).count());
    }

    @Test
    void rejectIncompatibleReasoning() {
        assertThrows(IllegalArgumentException.class, () -> new Generator.Config("gpt-6.2-sol", 3200, "none"));
    }
}

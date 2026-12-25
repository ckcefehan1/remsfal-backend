package de.remsfal.testdata;

import com.fasterxml.jackson.databind.JsonNode;
import de.remsfal.service.control.DevDataSeedController;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(GeneratorScenarioIT.Profile.class)
class GeneratorScenarioIT {

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            if (System.getenv("QUARKUS_DATASOURCE_JDBC_URL") != null
                    || System.getProperty("quarkus.datasource.jdbc.url") != null) {
                throw new IllegalStateException("Use an isolated Dev Services database");
            }
            String name = "seed_" + UUID.randomUUID().toString().replace("-", "");
            return Map.of("quarkus.datasource.devservices.db-name", name,
                "quarkus.datasource.devservices.reuse", "false",
                "quarkus.datasource.devservices.image-name", "postgres:19.0",
                "de.remsfal.dev.seed.enabled", "true", "de.remsfal.auth.dev-login.enabled", "true",
                "quarkus.http.test-host", "127.0.0.1", "quarkus.http.host", "127.0.0.1",
                "quarkus.http.test-port", "0", "quarkus.otel.enabled", "false");
        }
    }

    @Inject
    DataSource dataSource;

    @ConfigProperty(name = "quarkus.datasource.devservices.db-name")
    String database;

    private Path output;

    private Scenario scenario;
    private Dataset data;
    private String token;
    private final Map<String, String> results = new LinkedHashMap<>();

    @Test
    void inspectAndVerify() throws Throwable {
        output = Files.createTempDirectory(Path.of("target"), "testdata-");
        System.out.println("Scenario output " + output.toAbsolutePath());
        for (String id : List.of("S1", "S2", "S3", "S4")) {
            results.put(id, "not run");
        }
        try (Connection db = dataSource.getConnection()) {
            assertTrue(database.matches("seed_[0-9a-f]{32}"));
            assertEquals(database, db.getCatalog());
            var schema = SchemaReader.read(db);
            save("input-schema.json", schema);
            assertEquals(24, schema.migrations().size());
            assertEquals(30, schema.tables().size());
            assertFalse(schema.tables().containsKey("databasechangelog"));
            assertFalse(schema.tables().containsKey("databasechangeloglock"));
            assertTrue(schema.tables().keySet().containsAll(Dataset.WRITABLE));
            assertTrue(schema.tables().get("rental_agreement_keys").primaryKey().isEmpty());

            UUID manager = manager(db);
            var baseline = countRows(db);
            assertEquals(1, baseline.get("projects"));
            save("baseline-counts.json", Map.of("database", database, "counts", baseline));
            UUID sample = checkBaseline();
            String run = System.getProperty("testdata.run");
            var plan = copyInput(run, schema);
            scenario = Generator.validate(output, schema, plan);
            data = scenario.dataset;
            importScript(db, data, manager);
            var added = countRows(db);
            added.replaceAll((table, count) -> count - baseline.get(table));
            save("import-counts.json", added);
            assertEquals(data.counts(), added);
            assertEquals(manager, manager(db));

            verify("S1", this::checkProjects);
            assertAll(() -> verify("S2", this::checkTrees),
                () -> verify("S3", this::checkAgreements),
                () -> verify("S4", this::checkContractors));
            if (Boolean.getBoolean("testdata.preview")) {
                waitForPreview();
            }
            if (run == null) {
                verifyCrossProjectReference(db, sample);
            }
        } finally {
            save("scenario-results.json", results);
        }
    }

    private void verify(String id, Executable check) throws Throwable {
        results.put(id, "failed");
        check.execute();
        var issues = scenario.issues.get(id);
        assertTrue(issues.isEmpty(), issues.toString());
        results.put(id, "passed");
    }

    private Map<String, Integer> countRows(Connection db) throws SQLException {
        var counts = new LinkedHashMap<String, Integer>();
        // Fixed identifiers, independent of any model output. Subtract the initial counts after import.
        for (String table : Dataset.WRITABLE) {
            try (var query = db.createStatement();
                    var result = query.executeQuery("SELECT count(*) FROM public." + table)) {
                assertTrue(result.next());
                counts.put(table, result.getInt(1));
            }
        }
        return counts;
    }

    private UUID checkBaseline() throws Exception {
        login();
        var projects = get("/api/v1/projects", "baseline-projects.json").path("projects");
        var sample = findUnique(projects, "name", "Musterhaus Berlin");
        String id = sample.get("id").asText();
        var tree = get("/api/v1/projects/" + id + "/properties", "baseline-tree.json");
        assertEquals("WE 01", tree.at("/properties/0/children/0/children/0/data/title").asText());
        return UUID.fromString(id);
    }

    private Scenario.Plan copyInput(String run, SchemaReader.Schema schema) throws Exception {
        Path folder = run == null ? null : Path.of(run);
        if (folder != null && Files.exists(folder.resolve("input-schema.json"))) {
            var original = Dataset.JSON.readValue(folder.resolve("input-schema.json").toFile(),
                SchemaReader.Schema.class);
            assertEquals(original.tables(), schema.tables(), "Schema changed since generation");
        }
        Generator.copyInput(folder, run == null ? "example.sql" : "model.sql", output.resolve("model.sql"));
        Generator.copyInput(folder, "plan.json", output.resolve("plan.json"));
        return Dataset.JSON.readValue(output.resolve("plan.json").toFile(), Scenario.Plan.class);
    }

    private void importScript(Connection db, Dataset dataset, UUID manager) throws Exception {
        long beforeScript = System.nanoTime();
        String script = Generator.saveScript(output, dataset, manager);
        long scriptTime = System.nanoTime() - beforeScript;
        long start = System.nanoTime();
        try (var command = db.createStatement()) {
            command.execute(script);
        } catch (SQLException error) {
            save("import-error.json", Map.of("state", error.getSQLState(), "message", error.getMessage()));
            throw error;
        }
        save("timings-ns.json", Map.of("script", scriptTime, "import", System.nanoTime() - start));
    }

    private void login() {
        var session = given().formParam("email", DevDataSeedController.MANAGER.email())
            .redirects().follow(false).post("/api/v1/authentication/dev-login");
        assertEquals(302, session.statusCode());
        token = session.cookie("remsfal_access_token");
        assertNotNull(token);
    }

    private JsonNode get(String path, String file) throws Exception {
        var response = given().cookie("remsfal_access_token", token).get(path);
        assertEquals(200, response.statusCode(), path);
        var body = Dataset.JSON.readTree(response.asByteArray());
        save(file, body);
        return body;
    }

    private void checkProjects() throws Exception {
        login();
        var list = get("/api/v1/projects", "imported-projects.json").path("projects");
        String organization = data.rows("organization_employees").getFirst().get("organization_id").asText();
        for (var project : data.rows("projects")) {
            String id = project.get("id").asText();
            var item = findUnique(list, "id", id);
            assertEquals(project.get("title"), item.get("name"));
            assertEquals("PROPRIETOR", item.path("memberRole").asText());
            var details = get("/api/v1/projects/" + id, "project-" + id + ".json");
            assertEquals(organization, details.path("managingOrganizationId").asText());
            assertTrue(details.path("members").isEmpty(), "Unexpected direct membership");
        }
    }

    private void checkTrees() throws Exception {
        for (var project : data.rows("projects")) {
            String id = project.get("id").asText();
            var tree = get("/api/v1/projects/" + id + "/properties", "tree-" + id + ".json");
            var properties = tree.path("properties");
            assertEquals(1, properties.size());
            var property = data.matching("properties", "project_id", id).getFirst();
            var children = checkNode(properties, property, "PROPERTY", null);
            var sites = data.matching("sites", "property_id", property.get("id").asText());
            var buildings = data.matching("buildings", "property_id", property.get("id").asText());
            assertEquals(sites.size() + buildings.size(), children.size());
            for (var site : sites) {
                checkNode(children, site, "SITE", "outdoor_area");
            }
            for (var building : buildings) {
                var units = checkNode(children, building, "BUILDING", null);
                String buildingId = building.get("id").asText();
                var homes = data.matching("apartments", "building_id", buildingId);
                var offices = data.matching("commercials", "building_id", buildingId);
                assertEquals(homes.size() + offices.size(), units.size());
                for (var home : homes) {
                    checkNode(units, home, "APARTMENT", "living_space");
                }
                for (var office : offices) {
                    checkNode(units, office, "COMMERCIAL", "net_floor_area");
                }
            }
        }
    }

    private JsonNode checkNode(JsonNode nodes, JsonNode row, String type, String area) {
        var node = findUnique(nodes, "key", row.get("id").asText());
        assertEquals(row.get("title"), node.at("/data/title"));
        assertEquals(type, node.at("/data/type").asText());
        if (area != null) {
            assertEquals(0, node.path("children").size());
            if (row.hasNonNull(area)) {
                assertEquals(row.get(area).asDouble(), node.at("/data/space").asDouble(), 0.001);
            }
        }
        return node.path("children");
    }

    private void checkAgreements() throws Exception {
        var occupied = new HashSet<String>();
        LocalDate day = LocalDate.parse(scenario.plan.referenceDate());
        for (var project : data.rows("projects")) {
            String id = project.get("id").asText();
            var response = get("/api/v1/projects/" + id + "/rental-agreements", "agreements-" + id + ".json");
            var list = response.path("rentalAgreements");
            var expected = data.matching("rental_agreements", "project_id", id);
            assertEquals(expected.size(), list.size());
            for (var agreement : expected) {
                String key = agreement.get("id").asText();
                var item = findUnique(list, "id", key);
                assertEquals(agreement.get("start_of_rental"), item.get("startOfRental"));
                assertEquals(agreement.path("end_of_rental").asText(null), item.path("endOfRental").asText(null));
                var links = data.matching("rental_agreement_tenants", "rental_agreement_id", key);
                var tenants = item.path("tenants");
                assertEquals(links.size(), tenants.size());
                for (var link : links) {
                    String tenantId = link.get("tenant_id").asText();
                    var actual = findUnique(tenants, "id", tenantId);
                    var tenant = data.matching("tenants", "id", tenantId).getFirst();
                    assertEquals(tenant.get("first_name"), actual.get("firstName"));
                    assertEquals(tenant.get("last_name"), actual.get("lastName"));
                }
                Set<String> units = new HashSet<>();
                for (String kind : List.of("apartment", "commercial")) {
                    for (var rent : data.matching(kind + "_rents", "agreement_id", key)) {
                        units.add(rent.get(kind + "_id").asText());
                    }
                }
                assertEquals(units.size(), item.path("rentalUnits").size());
                for (String unit : units) {
                    findUnique(item.path("rentalUnits"), "id", unit);
                }
                boolean started = !LocalDate.parse(item.get("startOfRental").asText()).isAfter(day);
                boolean ended = item.hasNonNull("endOfRental")
                    && LocalDate.parse(item.get("endOfRental").asText()).isBefore(day);
                if (started && !ended && !tenants.isEmpty()) {
                    occupied.addAll(units);
                }
            }
        }
        assertEquals(scenario.rentedUnits, occupied);
        assertEquals(scenario.plan.rented(), occupied.size());
    }

    private void checkContractors() throws Exception {
        for (var project : data.rows("projects")) {
            String id = project.get("id").asText();
            var expected = data.matching("contractors", "project_id", id);
            var firms = Dataset.JSON.createArrayNode();
            do {
                String path = "/api/v1/projects/" + id + "/contractors?offset=" + firms.size() + "&limit=10";
                var page = get(path, "contractors-" + id + "-" + firms.size() + ".json");
                assertEquals(expected.size(), page.path("total").asInt());
                assertEquals(firms.size(), page.path("offset").asInt());
                assertFalse(page.path("contractors").isEmpty());
                page.get("contractors").forEach(firms::add);
            } while (firms.size() < expected.size());
            assertEquals(expected.size(), firms.size());
            for (var firm : expected) {
                var item = findUnique(firms, "id", firm.get("id").asText());
                assertEquals(firm.get("name"), item.get("name"));
                assertEquals(firm.path("trade").asText(null), item.path("trade").asText(null));
            }
        }
    }

    // Negative control only for the local example, never for an evaluated script.
    private void verifyCrossProjectReference(Connection db, UUID otherProject) throws Exception {
        JsonNode apartment = data.rows("apartments").getFirst();
        String id = apartment.get("id").asText();
        String project = apartment.get("project_id").asText();
        String update = "UPDATE public.apartments SET project_id = ? WHERE id = ? AND project_id = ?";
        try (var change = db.prepareStatement(update)) {
            change.setObject(1, otherProject);
            change.setObject(2, UUID.fromString(id));
            change.setObject(3, UUID.fromString(project));
            assertEquals(1, change.executeUpdate());
        }
        var tree = get("/api/v1/projects/" + project + "/properties", "negative-control-tree.json");
        var keys = tree.findValuesAsText("key");
        assertFalse(keys.contains(id));
        assertTrue(keys.contains(data.rows("apartments").get(1).get("id").asText()));
        save("negative-control.json", Map.of("apartmentId", id, "visibleUnderOriginalBuilding", false));
    }

    private JsonNode findUnique(JsonNode nodes, String field, String value) {
        assertTrue(nodes.isArray());
        JsonNode found = null;
        for (JsonNode node : nodes) {
            if (value.equals(node.path(field).asText())) {
                assertNull(found, "Duplicate entry " + value);
                found = node;
            }
        }
        assertNotNull(found, "Missing entry " + value);
        return found;
    }

    private UUID manager(Connection db) throws Exception {
        try (var query = db.prepareStatement("""
            SELECT u.id FROM users u JOIN user_identities i ON i.user_id = u.id
            WHERE u.email = ? AND i.subject = ?
            """)) {
            query.setString(1, DevDataSeedController.MANAGER.email());
            query.setString(2, DevDataSeedController.MANAGER.subject());
            try (var result = query.executeQuery()) {
                assertTrue(result.next(), "Manager missing");
                UUID id = result.getObject(1, UUID.class);
                assertFalse(result.next());
                return id;
            }
        }
    }

    // Keep the isolated database available for a browser check before the test ends.
    private void waitForPreview() throws Exception {
        String url = "http://127.0.0.1:" + RestAssured.port;
        Files.writeString(output.resolve("preview-url.txt"), url);
        System.out.println("Preview at " + url + " for up to five minutes");
        for (int seconds = 0; seconds < 300; seconds++) {
            if (Files.exists(output.resolve("preview-done"))) {
                return;
            }
            Thread.sleep(1000);
        }
    }

    private void save(String file, Object value) throws Exception {
        Generator.save(output, file, value);
    }
}

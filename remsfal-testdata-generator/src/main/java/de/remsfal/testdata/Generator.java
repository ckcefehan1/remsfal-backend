package de.remsfal.testdata;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class Generator {

    private static final String USAGE = """
        Usage:
          schema <new-directory>
          prepare <schema.json> <new-directory> [settings-directory]
          generate <schema.json> <new-directory> [settings-directory]
          sql <run-directory> <manager-uuid> <new-directory>
        Only generate makes a paid request. The schema command uses a read-only PostgreSQL connection.
        """;

    record Config(String model, int maxOutputTokens, String effort) {
        Config {
            if (model == null || model.isBlank() || effort == null || effort.isBlank() || maxOutputTokens < 1) {
                throw new IllegalArgumentException("Invalid generation configuration");
            }
            if (model.startsWith("gpt-6.2-sol") && "none".equals(effort)) {
                throw new IllegalArgumentException("GPT-6.2 Sol requires a reasoning effort other than none");
            }
        }
    }

    private Generator() {
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception error) {
            System.err.println(error.getMessage());
            System.exit(1);
        }
    }

    static void run(String... args) throws Exception {
        if (args.length == 0 || "--help".equals(args[0])) {
            System.out.print(USAGE);
            return;
        }

        String command = args[0];
        if (command.equals("schema") && args.length == 2) {
            var schema = SchemaReader.readLocal();
            Path output = Files.createDirectory(Path.of(args[1]));
            save(output, "input-schema.json", schema);
        } else if (command.equals("sql") && args.length == 4) {
            bindManager(Path.of(args[1]), UUID.fromString(args[2]), Path.of(args[3]));
        } else if (command.equals("prepare") || command.equals("generate")) {
            if (args.length < 3 || args.length > 4) {
                throw new IllegalArgumentException(USAGE);
            }
            Path settings = args.length == 4 ? Path.of(args[3]) : null;
            prepare(Path.of(args[1]), Path.of(args[2]), settings, command.equals("generate"));
        } else {
            throw new IllegalArgumentException(USAGE);
        }
    }

    private static void prepare(Path schemaFile, Path output, Path settings, boolean send) throws Exception {
        var schema = Dataset.JSON.readValue(schemaFile.toFile(), SchemaReader.Schema.class);
        Files.createDirectory(output);
        Files.copy(schemaFile, output.resolve("input-schema.json"));
        for (String file : List.of("plan.json", "config.json", "prompt.txt")) {
            copyInput(settings, file, output.resolve("template-" + file));
        }

        var plan = Dataset.JSON.readValue(output.resolve("template-plan.json").toFile(), Scenario.Plan.class);
        var config = Dataset.JSON.readValue(output.resolve("template-config.json").toFile(), Config.class);
        save(output, "plan.json", plan);
        byte[] request = buildRequest(output, schema, plan, config);
        Files.write(output.resolve("request.json"), request);
        if (send) {
            generate(request, output);
            validate(output, schema, plan);
        } else {
            System.out.println("Request prepared locally in " + output);
        }
    }

    static void copyInput(Path folder, String file, Path target) throws IOException {
        if (folder == null) {
            try (var input = Generator.class.getResourceAsStream(file)) {
                Files.copy(input, target);
            }
        } else {
            Files.copy(folder.resolve(file), target);
        }
    }

    private static byte[] buildRequest(Path folder, SchemaReader.Schema schema, Scenario.Plan plan, Config config)
            throws IOException {
        if (!schema.tables().keySet().containsAll(Dataset.WRITABLE) || !schema.tables().containsKey("users")) {
            throw new IOException("Please capture the complete platform schema with the schema command");
        }
        String text = Files.readString(folder.resolve("template-prompt.txt"))
            + "\nFachliche Vorgaben: " + Dataset.JSON.writeValueAsString(plan)
            + "\nAnwendungsschema (public): " + Dataset.JSON.writeValueAsString(schema.tables());
        Files.writeString(folder.resolve("prompt.txt"), text);
        var request = new LinkedHashMap<String, Object>();
        request.put("model", config.model());
        request.put("store", false);
        request.put("input", text);
        request.put("max_output_tokens", config.maxOutputTokens());
        request.put("reasoning", Map.of("effort", config.effort()));
        return Dataset.JSON.writeValueAsBytes(request);
    }

    private static void generate(byte[] request, Path output) throws IOException, InterruptedException {
        Files.writeString(output.resolve("start.txt"), Instant.now().toString());
        long start = System.nanoTime();
        HttpResponse<byte[]> response;
        try {
            response = send(request);
        } catch (IOException | InterruptedException | IllegalStateException error) {
            save(output, "http.json", Map.of("durationNs", System.nanoTime() - start,
                "error", error.getClass().getSimpleName()));
            throw error;
        }
        long duration = System.nanoTime() - start;
        int status = response.statusCode();
        save(output, "http.json", Map.of("durationNs", duration, "status", status));
        if (status != 200) {
            String code = errorCode(response.body());
            Files.writeString(output.resolve("api-error.txt"), code);
            throw new IOException("HTTP " + status + " (" + code + ")");
        }
        Files.write(output.resolve("model-response.raw.json"), response.body());
        String text;
        try {
            text = extract(Dataset.JSON.readTree(response.body()));
        } catch (IOException error) {
            Files.writeString(output.resolve("api-error.txt"), error.getMessage());
            throw error;
        }
        Files.writeString(output.resolve("model.sql"), text);
    }

    static String errorCode(byte[] body) {
        try {
            String code = Dataset.JSON.readTree(body).at("/error/code").asText("unknown");
            return code.matches("[a-z_]{1,60}") ? code : "unknown";
        } catch (IOException error) {
            // Proxies can return HTML or an empty body instead of a JSON error.
            return "unknown";
        }
    }

    private static HttpResponse<byte[]> send(byte[] request) throws IOException, InterruptedException {
        String key = System.getenv("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("OPENAI_API_KEY is missing");
        }
        var api = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/responses"))
            .timeout(Duration.ofMinutes(15))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + key.strip())
            .POST(HttpRequest.BodyPublishers.ofByteArray(request)).build();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
            return client.send(api, HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    static String extract(JsonNode response) throws IOException {
        if (!"completed".equals(response.path("status").asText())) {
            String reason = response.at("/incomplete_details/reason").asText("unknown");
            throw new IOException("Incomplete response: " + reason);
        }
        String text = null;
        for (var item : response.path("output")) {
            if (!"message".equals(item.path("type").asText())) {
                continue;
            }
            for (var part : item.path("content")) {
                if (text != null || !"output_text".equals(part.path("type").asText())) {
                    throw new IOException("Expected a single text response");
                }
                if (!part.path("text").isTextual()) {
                    throw new IOException("Missing response text");
                }
                text = part.get("text").asText();
            }
        }
        if (text == null || text.isBlank()) {
            throw new IOException("Missing response text");
        }
        return text;
    }

    private static void bindManager(Path run, UUID manager, Path output) throws IOException {
        var schema = Dataset.JSON.readValue(run.resolve("input-schema.json").toFile(), SchemaReader.Schema.class);
        var plan = Dataset.JSON.readValue(run.resolve("plan.json").toFile(), Scenario.Plan.class);
        Files.createDirectory(output);
        Files.copy(run.resolve("model.sql"), output.resolve("model.sql"));
        var scenario = validate(output, schema, plan);
        saveScript(output, scenario.dataset, manager);
    }

    static String saveScript(Path output, Dataset dataset, UUID manager) throws IOException {
        long start = System.nanoTime();
        String sql = dataset.forManager(manager);
        Files.writeString(output.resolve("seed.sql"), sql, StandardOpenOption.CREATE_NEW);
        long duration = System.nanoTime() - start;
        save(output, "script-timing.json", Map.of("durationNs", duration));
        return sql;
    }

    static Scenario validate(Path output, SchemaReader.Schema schema, Scenario.Plan plan) throws IOException {
        long start = System.nanoTime();
        try {
            String script = Files.readString(output.resolve("model.sql"));
            Dataset dataset = new Dataset(script, schema);
            save(output, "validation.json", Map.of("plan", plan, "parsedRows", dataset.counts(),
                "errors", dataset.errors()));
            if (!dataset.errors().isEmpty()) {
                throw new IOException("Invalid SQL. See " + output.resolve("validation.json"));
            }
            save(output, "dataset.json", dataset.data);
            var scenario = new Scenario(dataset, plan);
            save(output, "assessment.json", Map.of("metrics", scenario.metrics, "issues", scenario.issues,
                "expectedUnits", plan.units(), "expectedRented", plan.rented()));
            if (scenario.issues.values().stream().anyMatch(issues -> !issues.isEmpty())) {
                System.out.println("Business deviations recorded in " + output.resolve("assessment.json"));
            }
            return scenario;
        } finally {
            save(output, "validation-timing.json", Map.of("durationNs", System.nanoTime() - start));
        }
    }

    static void save(Path output, String name, Object data) throws IOException {
        Dataset.JSON.writerWithDefaultPrettyPrinter().writeValue(output.resolve(name).toFile(), data);
    }
}

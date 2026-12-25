# REMSFAL test data generator

This Java 21 CLI reads the entire relational application schema of `remsfal-platform` and asks a language model to generate a PostgreSQL script for a fictional property manager. The model chooses the tables, columns, keys and insertion order. The prompt contains the task and schema metadata, including keys, defaults, constraints and indexes. It contains no rows from the database.

The CLI only reads database metadata and writes local files. The optional Quarkus integration test performs the SQL import in a separate, freshly migrated PostgreSQL instance and signs in with the existing development manager account. Only the explicit `generate` command sends a **billable** request.

## Build and test

Run the following commands in PowerShell from the repository root with JDK 21 on the path. On Linux and macOS use `./mvnw` in place of `./mvnw.cmd`.

```powershell
./mvnw.cmd -pl remsfal-testdata-generator -am package
$jar = 'remsfal-testdata-generator/target/remsfal-testdata-generator.jar'
java -jar $jar --help
```

Keep the adjacent `target/lib` directory with the JAR. The build runs unit tests without a database or API key. The following optional test needs Docker with Linux containers. Remove any external Quarkus datasource or profile overrides first.

```powershell
./mvnw.cmd -pl remsfal-services/remsfal-platform -am -Ptestdata-scenario test "-Dtest=GeneratorScenarioIT" "-Dsurefire.failIfNoSpecifiedTests=false"
```

The Maven profile adds the generator to the platform's test classpath. Quarkus starts on a random loopback port and runs Liquibase on PostgreSQL 19.0. The test checks the database name, baseline and the 30 application tables in this revision. It uses the curated `example.sql` as a local control. The default control inserts 201 rows. No external model is involved.

| Check | Expected in the default example |
| --- | --- |
| S1. Access | One managing organization. Its existing test employee has the OWNER role. All three projects are accessible as PROPRIETOR through this organization. |
| S2. Properties | One property per project with a garden, parking or both. The three buildings comprise 15 apartments and 15 commercial units. Check IDs, titles, types, areas and parent assignments. |
| S3. Agreements | 27 distinct occupied units out of 30 on 2026-12-01. Compare dates, tenants and unit IDs with the API. |
| S4. Contractors | At least 15 distinct firms per project. Fetch every page of the API in batches of 10 and compare names and trades. |

Contractors refer to projects. The one-property-per-project design lets us check assignments per property. It does not show whether firms actually performed work there. After the optional preview, the local control also changes an apartment's project and verifies that the apartment disappears from its original building. This negative control is skipped for replays.

Each test creates a new `remsfal-services/remsfal-platform/target/testdata-*` directory. It contains the schema, baseline counts, input, validation report, SQL, counts after import, API results and timings. Use a directory where all four checks passed. Copy any results you need to retain to private storage before running Maven clean.

## Inspect the imported project in a browser

Add `"-Dtestdata.preview=true"` to the scenario command to keep the test database available for up to five minutes after the API checks. Use the same option when replaying a saved SQL script. Without it the test finishes immediately after its checks.

The test writes the loopback address to `preview-url.txt` in the current scenario directory. In a second PowerShell terminal, start from the backend root with a sibling checkout of `remsfal-frontend`, its dependencies installed and Node 24 on the path. Wait for the new preview file before starting Vite.

```powershell
$preview = Get-ChildItem 'remsfal-services/remsfal-platform/target/testdata-*/preview-url.txt' |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$env:PREVIEW_URL = (Get-Content -LiteralPath $preview.FullName -Raw).Trim()
$env:VITE_OTEL_ENABLED = 'false'
Set-Location ../remsfal-frontend
node --input-type=module -e "import { createServer } from 'vite'; const server = await createServer({ server: { host: '127.0.0.1', port: 5173, proxy: { '/api': { target: process.env.PREVIEW_URL, changeOrigin: true, xfwd: true } } } }); await server.listen(); server.printUrls()"
```

Open [the local development login](http://127.0.0.1:5173/api/v1/authentication/dev-login?route=/manager/projects) and select the property manager. Check the project list, units, rental agreements and contractors. Stop Vite with Ctrl+C. To finish the preview early, create an empty file named `preview-done` next to `preview-url.txt`. A successful Maven test covers the API checks only. Record browser results separately.

## Prepare a request offline

The example uses the most recent successful scenario directory. Each output directory must be new and its parent must exist.

```powershell
$sample = Get-ChildItem 'remsfal-services/remsfal-platform/target' -Directory -Filter 'testdata-*' |
    Where-Object { Test-Path (Join-Path $_.FullName 'scenario-results.json') } |
    Where-Object {
        $results = Get-Content (Join-Path $_.FullName 'scenario-results.json') -Raw | ConvertFrom-Json
        $results.S1 -eq 'passed' -and $results.S2 -eq 'passed' -and $results.S3 -eq 'passed' -and $results.S4 -eq 'passed'
    } |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
$schema = Join-Path $sample.FullName 'input-schema.json'
java -jar $jar prepare $schema remsfal-testdata-generator/target/preview
```

Alternatively, set `REMSFAL_JDBC_URL`, `REMSFAL_DB_USER` and `REMSFAL_DB_PASSWORD` for a migrated test database and use `java -jar $jar schema remsfal-testdata-generator/target/schema`. The connection is read-only. Only schema metadata and the Liquibase history are read.

## Configure the task

The defaults live under `src/main/resources/de/remsfal/testdata/`. Copy `plan.json`, `config.json` and `prompt.txt` to a separate settings directory to change them without recompilation. Pass its path as the final argument to `prepare` or `generate`.

- `buildingsPerProperty` gives the three building counts (1 to 5 each). Their order is irrelevant to the checks. `unitsPerBuilding` is an exact count of at least 10.
- `rentedPercent` applies to the whole portfolio of apartments and commercial units and must give a whole number. Start and end dates are inclusive. An active lease needs a tenant. Each unit counts once, including leases with multiple tenants. Overlapping leases are flagged.
- `minContractorsPerProperty` is at least 15. Distinct names are counted separately for each project after whitespace and case normalization. Trade is required.
- The prompt further specifies title prefixes for the three building types, recognizable gardens and parking, positive floor areas and monthly rent. These application checks are specific to this experiment. Keep the prompt and the checks in `Scenario.java` aligned. Realism still requires human assessment.

This example prepares the larger task with six buildings, 60 units and 54 rented units. It needs no API key.

```powershell
$settings = 'remsfal-testdata-generator/target/settings-b'
New-Item -ItemType Directory -Path $settings
$defaults = 'remsfal-testdata-generator/src/main/resources/de/remsfal/testdata'
Copy-Item -LiteralPath "$defaults/config.json","$defaults/prompt.txt" -Destination $settings
'{"buildingsPerProperty":[1,2,3],"unitsPerBuilding":10,"rentedPercent":90,"minContractorsPerProperty":15,"referenceDate":"2026-12-01"}' |
    Set-Content -Encoding ascii "$settings/plan.json"
java -jar $jar prepare $schema remsfal-testdata-generator/target/preview-b $settings
```

## Generate and inspect

Review `prompt.txt` and `request.json` in the preview directory before sending a request. The schema contains every table in `public` except the two Liquibase bookkeeping tables. Use only a dedicated, local REMSFAL test database. Use a fresh export after migrations. The old five-table pilot files are incompatible with this version.

Only `generate` sends a request. Set `OPENAI_API_KEY` through the process environment. Never store credentials in the input, settings or run directory. The default configuration selects `gpt-6.2-sol`, low reasoning effort and a configurable 49,152-token output ceiling. Actual usage depends on the response. The client times out after 15 minutes and makes no automatic retries.

```powershell
# Optional paid generation with the default plan. Append $settings for the larger plan.
java -jar $jar generate $schema remsfal-testdata-generator/target/run-01
```

A successful HTTP response is archived in `model-response.raw.json`. The SQL is extracted into `model.sql`. An incomplete response is retained and rejected. HTTP status and timings are recorded in `http.json` when available.

## SQL checks and replay

The SQL must open with `BEGIN;` and close with `COMMIT;` on separate lines. Each nonempty intervening line must be one `INSERT INTO public.table (columns) VALUES (literals);`. Use lowercase identifiers, single-quoted strings with doubled apostrophes, lowercase UUIDs, quoted ISO dates, plain numbers, TRUE, FALSE and nullable NULL. Omit timestamp columns with defaults. Expressions, extra statements, comments outside text, backslashes, casts and multi-row inserts are rejected. This restricted parser can reject valid PostgreSQL syntax.

`Dataset` checks the selected columns against the live metadata, required values, types, key uniqueness and references to earlier rows. Only the 16 tables in `Dataset.WRITABLE` can receive data. They cover addresses, organizations, projects, real estate, contractors and rental agreements for this task. Other tables, including user accounts and authentication tables, remain visible as schema context. No writes to them are permitted. Only the employee's reference to the existing test manager may use the all-zero UUID. The original SQL is retained. The only substitution in `seed.sql` is this local account ID. The database enforces remaining constraints, including unique indexes.

- `validation.json` records technical errors and parsed counts. A rejected script produces no `seed.sql`.
- `dataset.json` contains the rows parsed from a technically accepted script. `assessment.json` reports business deviations separately, so a wrong occupancy rate can be distinguished from an import failure.
- The integration test validates again against the freshly migrated schema, checks row count differences from the initial database and compares the REST responses with the script. `scenario-results.json` records passed, failed or unexecuted checks. A failed check causes a failing test. Review the corresponding saved responses and the Maven test log.

To replay the example, use the successful directory found above. To replay a model result, replace `$run` with the absolute path to the folder containing `plan.json` and `model.sql`. If present, `input-schema.json` is compared to the fresh database. Use a new database for every run. Only the integration test executes writes.

```powershell
$run = $sample.FullName
./mvnw.cmd -pl remsfal-services/remsfal-platform -am -Ptestdata-scenario test "-Dtest=GeneratorScenarioIT" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dtestdata.run=$run"
```

To validate and write SQL only, the run directory must also contain `input-schema.json`. The following dummy UUID is for offline inspection. The integration test resolves the actual manager automatically.

```powershell
java -jar $jar sql $run 00000000-0000-0000-0000-000000000001 remsfal-testdata-generator/target/preview-sql
```

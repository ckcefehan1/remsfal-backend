package de.remsfal.testdata;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Business checks on a technically valid script. Report deviations independently of the SQL import. */
final class Scenario {

    record Plan(List<Integer> buildingsPerProperty, int unitsPerBuilding, int rentedPercent,
                int minContractorsPerProperty, String referenceDate) {
        Plan {
            buildingsPerProperty = List.copyOf(buildingsPerProperty);
            if (buildingsPerProperty.size() != 3 || buildingsPerProperty.stream().anyMatch(n -> n < 1 || n > 5)
                    || unitsPerBuilding < 10 || minContractorsPerProperty < 15) {
                throw new IllegalArgumentException("Expected 3 properties, 1-5 buildings, >=10 units and >=15 firms");
            }
            int buildings = buildingsPerProperty.stream().mapToInt(Integer::intValue).sum();
            int units = Math.multiplyExact(buildings, unitsPerBuilding);
            if (rentedPercent < 1 || rentedPercent > 100 || (long) units * rentedPercent % 100 != 0) {
                throw new IllegalArgumentException("Occupancy must yield a whole number of rented units");
            }
            LocalDate.parse(referenceDate);
        }

        int units() {
            return buildingsPerProperty.stream().mapToInt(Integer::intValue).sum() * unitsPerBuilding;
        }

        int rented() {
            return (int) ((long) units() * rentedPercent / 100);
        }
    }

    private record Period(LocalDate start, LocalDate end) {
        boolean contains(LocalDate day) {
            return !day.isBefore(start) && !day.isAfter(end);
        }

        boolean overlaps(Period other) {
            return !other.start.isAfter(end) && !other.end.isBefore(start);
        }
    }

    final Dataset dataset;
    final Plan plan;
    final Map<String, List<String>> issues = new LinkedHashMap<>();
    final Map<String, Object> metrics = new LinkedHashMap<>();
    final Set<String> rentedUnits = new HashSet<>();

    Scenario(Dataset dataset, Plan plan) {
        this.dataset = dataset;
        this.plan = plan;
        for (String id : List.of("S1", "S2", "S3", "S4")) {
            issues.put(id, new ArrayList<>());
        }
        checkAccess();
        checkProperties();
        checkAgreements();
        checkContractors();
    }

    private void checkAccess() {
        var problems = issues.get("S1");
        String managerOrg = dataset.rows("organization_employees").getFirst().get("organization_id").asText();
        if (dataset.rows("organizations").size() != 1) {
            problems.add("Expected a single managing organization");
        }
        if (dataset.rows("projects").size() != plan.buildingsPerProperty().size()) {
            problems.add("Expected one project for each of the three properties");
        }
        for (var project : dataset.rows("projects")) {
            String id = project.get("id").asText();
            var links = dataset.matching("project_organizations", "project_id", id);
            if (!managerOrg.equals(project.path("managing_organization_id").asText()) || links.size() != 1
                    || !managerOrg.equals(links.getFirst().get("organization_id").asText())) {
                problems.add(id + ": expected the manager's organization as managing proprietor");
            }
            if (dataset.matching("properties", "project_id", id).size() != 1) {
                problems.add(id + ": expected one property per project");
            }
        }
        metrics.put("managingOrganization", managerOrg);
    }

    private void checkProperties() {
        var problems = issues.get("S2");
        var counts = new ArrayList<Integer>();
        var layouts = new HashSet<Set<String>>();
        var types = new HashSet<String>();
        var ids = new HashSet<String>();
        for (String table : List.of("properties", "buildings", "sites", "apartments", "commercials")) {
            for (var unit : dataset.rows(table)) {
                if (!ids.add(unit.get("id").asText())) {
                    problems.add("Repeated ID in the property tree " + unit.get("id").asText());
                }
            }
        }
        for (var property : dataset.rows("properties")) {
            String id = property.get("id").asText();
            var sites = new HashSet<String>();
            for (var site : dataset.matching("sites", "property_id", id)) {
                checkProject("S2", property, site);
                String title = site.get("title").asText().toLowerCase(Locale.GERMAN);
                boolean garden = title.contains("garten");
                boolean parking = title.contains("stellplatz");
                if (garden == parking || !sites.add(garden ? "garden" : "parking")) {
                    problems.add(id + ": expected one entry per distinct outdoor facility");
                }
            }
            if (sites.isEmpty() || !layouts.add(sites)) {
                problems.add(id + ": expected different garden/parking combinations");
            }
            var buildings = dataset.matching("buildings", "property_id", id);
            counts.add(buildings.size());
            for (var building : buildings) {
                checkProject("S2", property, building);
                types.add(checkBuilding(building));
            }
        }
        if (!counts.stream().sorted().toList().equals(plan.buildingsPerProperty().stream().sorted().toList())) {
            problems.add("Wrong distribution of buildings " + counts);
        }
        if (types.size() != 3) {
            problems.add("Expected residential, office and mixed-use buildings");
        }
        metrics.put("buildingsPerProperty", counts);
    }

    private String checkBuilding(JsonNode building) {
        String id = building.get("id").asText();
        var homes = dataset.matching("apartments", "building_id", id);
        var offices = dataset.matching("commercials", "building_id", id);
        var problems = issues.get("S2");
        if (homes.size() + offices.size() != plan.unitsPerBuilding()) {
            problems.add(id + ": wrong number of units");
        }
        for (var home : homes) {
            checkProject("S2", building, home);
            if (home.path("living_space").asDouble() <= 0) {
                problems.add(home.get("id").asText() + ": expected positive living space");
            }
        }
        for (var office : offices) {
            checkProject("S2", building, office);
            if (office.path("net_floor_area").asDouble() <= 0) {
                problems.add(office.get("id").asText() + ": expected positive office area");
            }
            if (homes.isEmpty() && !office.get("title").asText().toLowerCase(Locale.GERMAN).contains("büro")) {
                problems.add(id + ": office building contains a unit not identified as an office");
            }
        }
        String type = "Wohn- und Geschäftsgebäude";
        if (offices.isEmpty()) {
            type = "Wohngebäude";
        } else if (homes.isEmpty()) {
            type = "Bürogebäude";
        }
        if (!building.get("title").asText().startsWith(type)) {
            problems.add(id + ": expected building title starting with " + type);
        }
        return type;
    }

    private void checkProject(String scenario, JsonNode parent, JsonNode child) {
        if (!parent.get("project_id").equals(child.get("project_id"))) {
            issues.get(scenario).add(child.get("id").asText() + ": project does not match parent");
        }
    }

    private void checkAgreements() {
        var problems = issues.get("S3");
        var periods = new HashMap<String, List<Period>>();
        var assignedTenants = new HashSet<String>();
        LocalDate day = LocalDate.parse(plan.referenceDate());
        for (var agreement : dataset.rows("rental_agreements")) {
            String id = agreement.get("id").asText();
            var period = new Period(date(agreement, "start_of_rental"), date(agreement, "end_of_rental"));
            if (period.end().isBefore(period.start())) {
                problems.add(id + ": agreement ends before it starts");
            }
            var tenants = dataset.matching("rental_agreement_tenants", "rental_agreement_id", id);
            if (tenants.isEmpty()) {
                problems.add(id + ": agreement without a tenant");
            }
            for (var link : tenants) {
                String tenant = link.get("tenant_id").asText();
                assignedTenants.add(tenant);
                checkProject("S3", agreement, find("tenants", tenant));
            }
            var units = new HashSet<String>();
            for (String kind : List.of("apartment", "commercial")) {
                for (var rent : dataset.matching(kind + "_rents", "agreement_id", id)) {
                    String unit = rent.get(kind + "_id").asText();
                    checkProject("S3", agreement, find(kind + "s", unit));
                    checkPayment(rent, period, id);
                    units.add(unit);
                }
            }
            if (units.isEmpty()) {
                problems.add(id + ": agreement without a unit");
            }
            for (String unit : units) {
                var history = periods.computeIfAbsent(unit, key -> new ArrayList<>());
                if (history.stream().anyMatch(period::overlaps)) {
                    problems.add(unit + ": overlapping agreements");
                }
                history.add(period);
                if (period.contains(day) && !tenants.isEmpty()) {
                    rentedUnits.add(unit);
                }
            }
        }
        if (assignedTenants.size() != dataset.rows("tenants").size()) {
            problems.add("Tenant without an agreement");
        }
        int count = dataset.rows("apartments").size() + dataset.rows("commercials").size();
        if (count != plan.units() || (long) rentedUnits.size() * 100 != (long) count * plan.rentedPercent()) {
            problems.add("Expected " + plan.rented() + "/" + plan.units() + " occupied units on " + day);
        }
        metrics.put("units", count);
        metrics.put("rented", rentedUnits.size());
        metrics.put("vacant", count - rentedUnits.size());
    }

    private JsonNode find(String table, String id) {
        // Dataset has already checked foreign keys and primary-key uniqueness.
        return dataset.matching(table, "id", id).getFirst();
    }

    private static LocalDate date(JsonNode row, String column) {
        return row.hasNonNull(column) ? LocalDate.parse(row.get(column).asText()) : LocalDate.MAX;
    }

    private void checkPayment(JsonNode rent, Period period, String id) {
        LocalDate first = date(rent, "first_payment");
        LocalDate last = date(rent, "last_payment");
        if (!period.contains(first) || last.isBefore(first)
                || (rent.hasNonNull("last_payment") && !period.contains(last))) {
            issues.get("S3").add(id + ": invalid payment dates");
        }
        if (!"MONTHLY".equals(rent.path("billing_cycle").asText())) {
            issues.get("S3").add(id + ": expected monthly rent");
        }
        if (rent.path("basic_rent").asDouble() <= 0) {
            issues.get("S3").add(id + ": expected positive basic rent");
        }
    }

    private void checkContractors() {
        var counts = new LinkedHashMap<String, Integer>();
        for (var project : dataset.rows("projects")) {
            String id = project.get("id").asText();
            var names = new HashSet<String>();
            for (var firm : dataset.matching("contractors", "project_id", id)) {
                String name = firm.get("name").asText().strip().toLowerCase(Locale.GERMAN).replaceAll("\\s+", " ");
                if (!firm.hasNonNull("trade") || !names.add(name)) {
                    issues.get("S4").add(id + ": missing trade or duplicate contractor " + name);
                }
            }
            counts.put(id, names.size());
            if (names.size() < plan.minContractorsPerProperty()) {
                issues.get("S4").add(id + ": too few distinct contractors with a trade");
            }
        }
        metrics.put("contractorsPerProject", counts);
    }
}

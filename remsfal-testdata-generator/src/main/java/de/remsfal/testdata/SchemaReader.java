package de.remsfal.testdata;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class SchemaReader {

    record Column(String name, String type, boolean required, String defaultValue) { }

    record ForeignKey(String column, String table, String target) { }

    record Table(List<Column> columns, List<String> primaryKey, List<ForeignKey> references,
                 List<String> constraints, List<String> indexes) {

        Column column(String name) {
            for (Column column : columns) {
                if (column.name().equals(name)) {
                    return column;
                }
            }
            throw new IllegalArgumentException("Unknown column " + name);
        }
    }

    record Schema(String database, String driver, List<String> migrations, Map<String, Table> tables) { }

    static Schema readLocal() throws SQLException {
        String url = System.getenv("REMSFAL_JDBC_URL");
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("Set REMSFAL_JDBC_URL for the local PostgreSQL test database");
        }
        try (var db = DriverManager.getConnection(url, System.getenv("REMSFAL_DB_USER"),
                System.getenv("REMSFAL_DB_PASSWORD"))) {
            db.setReadOnly(true);
            db.setAutoCommit(false);
            Schema schema = read(db);
            db.rollback();
            return schema;
        }
    }

    static Schema read(Connection connection) throws SQLException {
        var metadata = connection.getMetaData();
        if (!"PostgreSQL".equals(metadata.getDatabaseProductName())) {
            throw new SQLException("PostgreSQL required");
        }
        var tables = new LinkedHashMap<String, Table>();
        var names = strings(connection, """
            SELECT tablename FROM pg_catalog.pg_tables
            WHERE schemaname = ? AND tablename NOT IN ('databasechangelog', 'databasechangeloglock')
            ORDER BY tablename COLLATE "C"
            """, "public");
        if (names.isEmpty()) {
            throw new SQLException("No application tables in the public schema");
        }
        for (String name : names) {
            var columns = readColumns(connection, name);
            var key = readPrimaryKey(metadata, name);
            var references = readForeignKeys(metadata, name);
            var constraints = strings(connection, """
                SELECT pg_get_constraintdef(oid) FROM pg_constraint
                WHERE conrelid = to_regclass(?) AND contype IN ('c','u','x') ORDER BY conname
                """, "public." + name);
            var indexes = strings(connection, """
                SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' AND tablename = ? ORDER BY indexname
                """, name);
            tables.put(name, new Table(columns, key, references, constraints, indexes));
        }
        var migrations = strings(connection, """
            SELECT id FROM public.databasechangelog WHERE exectype = ? ORDER BY orderexecuted
            """, "EXECUTED");
        return new Schema(metadata.getDatabaseProductVersion(), metadata.getDriverVersion(), migrations, tables);
    }

    private static List<Column> readColumns(Connection connection, String name) throws SQLException {
        var columns = new ArrayList<Column>();
        try (var query = connection.prepareStatement("""
                SELECT attname, format_type(atttypid, atttypmod), attnotnull,
                       pg_get_expr(adbin, adrelid)
                FROM pg_attribute
                LEFT JOIN pg_attrdef ON adrelid = attrelid AND adnum = attnum
                WHERE attrelid = to_regclass(?) AND attnum > 0 AND NOT attisdropped
                ORDER BY attnum
                """)) {
            query.setString(1, "public." + name);
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    columns.add(new Column(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getString(4)));
                }
            }
        }
        if (columns.isEmpty()) {
            throw new SQLException("Missing table " + name);
        }
        return columns;
    }

    private static List<String> readPrimaryKey(DatabaseMetaData metadata, String name) throws SQLException {
        // KEY_SEQ defines the order of the columns in a composite primary key.
        var key = new TreeMap<Integer, String>();
        try (var rs = metadata.getPrimaryKeys(null, "public", name)) {
            while (rs.next()) {
                key.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        return List.copyOf(key.values());
    }

    private static List<ForeignKey> readForeignKeys(DatabaseMetaData metadata, String name) throws SQLException {
        var references = new ArrayList<ForeignKey>();
        try (var rs = metadata.getImportedKeys(null, "public", name)) {
            while (rs.next()) {
                if (rs.getInt("KEY_SEQ") != 1 || !"public".equals(rs.getString("PKTABLE_SCHEM"))) {
                    throw new SQLException("Unsupported foreign key in " + name);
                }
                references.add(new ForeignKey(rs.getString("FKCOLUMN_NAME"), rs.getString("PKTABLE_NAME"),
                    rs.getString("PKCOLUMN_NAME")));
            }
        }
        return references;
    }

    private static List<String> strings(Connection connection, String sql, String param) throws SQLException {
        var result = new ArrayList<String>();
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, param);
            try (var rs = query.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        }
        return result;
    }
}

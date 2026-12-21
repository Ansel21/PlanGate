package com.plangate.schema;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Inspects public schema metadata (columns, keys) and sample rows via targetJdbc,
 * caching a compact DDL + sample-row context prompt for SQL generation and repair.
 */
@Service
public class SchemaService {

    private static final Logger log = LoggerFactory.getLogger(SchemaService.class);
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private final JdbcTemplate targetJdbc;
    private volatile String cachedSchemaPrompt;

    public SchemaService(@Qualifier("targetJdbc") JdbcTemplate targetJdbc) {
        this.targetJdbc = targetJdbc;
    }

    @PostConstruct
    public void init() {
        try {
            refreshSchema();
        } catch (Exception ex) {
            log.warn("Deferring schema cache initialization; database not ready at startup: {}", ex.getMessage());
        }
    }

    /**
     * Returns the cached schema + sample rows prompt, lazily initializing if not yet loaded.
     */
    public String getCompactSchemaPrompt() {
        String prompt = cachedSchemaPrompt;
        if (prompt == null || prompt.isBlank()) {
            synchronized (this) {
                prompt = cachedSchemaPrompt;
                if (prompt == null || prompt.isBlank()) {
                    refreshSchema();
                    prompt = cachedSchemaPrompt;
                }
            }
        }
        return prompt;
    }

    /**
     * Forces a reload of schema metadata and sample rows from the read-only target pool.
     */
    public synchronized void refreshSchema() {
        String columnsSql = """
                SELECT table_name, column_name, data_type, is_nullable
                FROM information_schema.columns
                WHERE LOWER(table_schema) = 'public'
                ORDER BY table_name, ordinal_position
                """;

        List<Map<String, Object>> columnRows = targetJdbc.queryForList(columnsSql);
        if (columnRows.isEmpty()) {
            throw new IllegalStateException("No tables found in public schema");
        }

        Map<String, List<ColumnMeta>> tables = new LinkedHashMap<>();
        for (Map<String, Object> row : columnRows) {
            String tableName = stringVal(row.get("table_name"));
            String columnName = stringVal(row.get("column_name"));
            String dataType = stringVal(row.get("data_type"));
            String isNullable = stringVal(row.get("is_nullable"));
            tables.computeIfAbsent(tableName, k -> new ArrayList<>())
                    .add(new ColumnMeta(columnName, dataType, "YES".equalsIgnoreCase(isNullable)));
        }

        Map<String, List<String>> keysByTable = loadKeyConstraints();

        StringBuilder sb = new StringBuilder();
        sb.append("PostgreSQL Schema (public):\n\n");

        for (Map.Entry<String, List<ColumnMeta>> entry : tables.entrySet()) {
            String tableName = entry.getKey();
            sb.append("TABLE ").append(tableName).append(" (\n");
            List<ColumnMeta> cols = entry.getValue();
            for (int i = 0; i < cols.size(); i++) {
                ColumnMeta col = cols.get(i);
                sb.append("  ").append(col.name()).append(" ").append(col.dataType());
                if (!col.nullable()) {
                    sb.append(" NOT NULL");
                }
                if (i < cols.size() - 1) {
                    sb.append(",");
                }
                sb.append("\n");
            }
            List<String> keys = keysByTable.getOrDefault(tableName, List.of());
            if (!keys.isEmpty()) {
                sb.append("  -- Keys: ").append(String.join("; ", keys)).append("\n");
            }
            sb.append(");\n");

            if (SAFE_IDENTIFIER.matcher(tableName).matches()) {
                List<Map<String, Object>> samples = targetJdbc.queryForList(
                        "SELECT * FROM " + tableName + " LIMIT 3");
                if (!samples.isEmpty()) {
                    sb.append("-- Sample rows for ").append(tableName).append(":\n");
                    for (Map<String, Object> sample : samples) {
                        sb.append("--   ").append(sample).append("\n");
                    }
                }
            }
            sb.append("\n");
        }

        this.cachedSchemaPrompt = sb.toString();
        log.info("Cached compact schema prompt for {} public tables", tables.size());
    }

    private Map<String, List<String>> loadKeyConstraints() {
        Map<String, List<String>> keysByTable = new LinkedHashMap<>();
        try {
            String keySql = """
                    SELECT kcu.table_name, kcu.column_name, kcu.constraint_name, tc.constraint_type
                    FROM information_schema.key_column_usage kcu
                    JOIN information_schema.table_constraints tc
                      ON kcu.constraint_name = tc.constraint_name
                     AND kcu.table_schema = tc.table_schema
                    WHERE LOWER(kcu.table_schema) = 'public'
                    ORDER BY kcu.table_name, kcu.ordinal_position
                    """;
            List<Map<String, Object>> keyRows = targetJdbc.queryForList(keySql);
            for (Map<String, Object> row : keyRows) {
                String table = stringVal(row.get("table_name"));
                String col = stringVal(row.get("column_name"));
                String type = stringVal(row.get("constraint_type"));
                keysByTable.computeIfAbsent(table, k -> new ArrayList<>())
                        .add(type + "(" + col + ")");
            }
        } catch (Exception ex) {
            log.debug("Could not inspect key_column_usage constraints: {}", ex.getMessage());
        }
        return keysByTable;
    }

    private static String stringVal(Object value) {
        return value == null ? "" : value.toString();
    }

    private record ColumnMeta(String name, String dataType, boolean nullable) {
    }
}

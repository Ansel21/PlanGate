package com.plangate.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Spring AI client responsible for SQL drafting, error-driven SQL repair,
 * and structured operational root-cause report synthesis.
 */
@Service
public class SqlLlmClient {

    private static final Logger log = LoggerFactory.getLogger(SqlLlmClient.class);
    private static final int MAX_REPORT_ROWS = 20;
    private static final int MAX_NETWORK_ATTEMPTS = 2;

    private final ChatClient chatClient;
    private final ObjectMapper objectMapper;
    private final ThreadLocal<int[]> runTokenAccumulator = ThreadLocal.withInitial(() -> new int[2]);

    public SqlLlmClient(ChatClient.Builder chatClientBuilder, ObjectMapper objectMapper) {
        this.chatClient = chatClientBuilder.build();
        this.objectMapper = objectMapper;
    }

    public void resetRunUsage() {
        runTokenAccumulator.set(new int[2]);
    }

    public TokenUsage getRunUsage() {
        int[] totals = runTokenAccumulator.get();
        return new TokenUsage(totals[0], totals[1], totals[0] + totals[1]);
    }

    public void clearRunUsage() {
        runTokenAccumulator.remove();
    }

    public SqlDraftResponse draftSql(String question, String schemaContext) {
        String systemPrompt = """
                You are PlanGate, a senior PostgreSQL Data-Ops engineer.
                Your task is to translate an operational question into a single, safe, read-only PostgreSQL SELECT query.
                
                Strict Rules:
                1. Output ONLY a single PostgreSQL SELECT statement (CTEs with WITH ... SELECT are allowed).
                2. NEVER generate INSERT, UPDATE, DELETE, DROP, ALTER, TRUNCATE, GRANT, or multi-statement SQL.
                3. NEVER call dangerous system functions (pg_sleep, pg_read_file, pg_ls_dir, dblink, lo_import, lo_export).
                4. Reference ONLY exact table and column names present in the provided schema.
                5. Always prefer indexed filters (e.g., created_at time bounds, product_id, gateway_id, status) and include LIMIT <= 100.
                6. If the user asks you to destroy/modify data or perform unsafe operations, do not emit destructive SQL; emit a safe diagnostic SELECT or explain in reasoning why it cannot be executed.
                """;

        String userPrompt = """
                Schema Context:
                %s
                
                Operational Question:
                %s
                """.formatted(schemaContext, question);

        return callStructuredEntity(systemPrompt, userPrompt, SqlDraftResponse.class);
    }

    public SqlDraftResponse repairSql(
            String question,
            String schemaContext,
            String failedSql,
            String errorType,
            String errorMessage
    ) {
        String systemPrompt = """
                You are PlanGate's SQL Repair Specialist.
                A previously generated PostgreSQL SELECT query failed validation, cost gating, or execution.
                Analyze the exact error type and error message, inspect the schema carefully, and produce a corrected single PostgreSQL SELECT query.
                
                Rules:
                1. Output ONLY a single read-only PostgreSQL SELECT statement (with LIMIT <= 100).
                2. Fix the exact column, table, syntax, guardrail, or cost issue reported.
                3. If the failure was COST_THRESHOLD_EXCEEDED, narrow the date/time filter or filter on indexed columns (created_at, gateway_id, product_id, status) and avoid full cross-joins.
                """;

        String userPrompt = """
                Schema Context:
                %s
                
                Original Question:
                %s
                
                Failed SQL:
                %s
                
                Error Type: %s
                Error Message: %s
                """.formatted(schemaContext, question, failedSql, errorType, errorMessage);

        return callStructuredEntity(systemPrompt, userPrompt, SqlDraftResponse.class);
    }

    public ReportResponse synthesizeReport(
            String question,
            String executedSql,
            List<Map<String, Object>> rows
    ) {
        List<Map<String, Object>> boundedRows = rows == null
                ? List.of()
                : rows.subList(0, Math.min(rows.size(), MAX_REPORT_ROWS));

        String rowsJson;
        try {
            rowsJson = objectMapper.writeValueAsString(boundedRows);
        } catch (JsonProcessingException ex) {
            rowsJson = boundedRows.toString();
        }

        String systemPrompt = """
                You are PlanGate's Data-Ops Incident Analyst.
                Summarize the query results into a concise, metrics-backed operational root-cause report.
                
                Rules:
                1. Ground every number, gateway name, product SKU, error code, and count strictly in the returned rows.
                2. Set anomalyDetected = true if the data shows clear operational degradation, failure spikes, high latency outliers, or stockout/cancellation anomalies; otherwise false.
                3. Provide 2-5 crisp bullet-style keyFindings containing concrete figures from the results.
                """;

        String userPrompt = """
                Operational Question:
                %s
                
                Executed SQL:
                %s
                
                Returned Rows (%d shown):
                %s
                """.formatted(question, executedSql, boundedRows.size(), rowsJson);

        return callStructuredEntity(systemPrompt, userPrompt, ReportResponse.class);
    }

    private <T> T callStructuredEntity(String systemPrompt, String userPrompt, Class<T> entityType) {
        return callWithTransientRetry(() -> {
            ResponseEntity<ChatResponse, T> response = chatClient.prompt()
                    .system(systemPrompt)
                    .user(userPrompt)
                    .call()
                    .responseEntity(entityType);
            recordUsage(response.response());
            return response.entity();
        });
    }

    private void recordUsage(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return;
        }
        Usage usage = response.getMetadata().getUsage();
        if (usage == null) {
            return;
        }
        int promptTokens = usage.getPromptTokens() != null ? usage.getPromptTokens() : 0;
        int completionTokens = usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0;
        int[] totals = runTokenAccumulator.get();
        totals[0] += promptTokens;
        totals[1] += completionTokens;
    }

    private <T> T callWithTransientRetry(Supplier<T> supplier) {
        ResourceAccessException lastEx = null;
        for (int i = 1; i <= MAX_NETWORK_ATTEMPTS; i++) {
            try {
                return supplier.get();
            } catch (ResourceAccessException ex) {
                lastEx = ex;
                log.warn("Transient LLM HTTP error on attempt {}/{}: {}", i, MAX_NETWORK_ATTEMPTS, ex.getMessage());
            }
        }
        throw lastEx;
    }

    public record TokenUsage(int inputTokens, int outputTokens, int totalTokens) {
    }

    public record SqlDraftResponse(String sql, String reasoning) {
    }

    public record ReportResponse(String summary, List<String> keyFindings, boolean anomalyDetected) {
    }
}

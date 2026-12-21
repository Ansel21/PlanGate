package com.plangate.orchestrator;

import com.plangate.api.RunTraceResponse;
import com.plangate.api.RunTraceResponse.AgentStepDto;
import com.plangate.api.RunTraceResponse.RunSummaryDto;
import com.plangate.api.RunTraceResponse.UsageSummaryDto;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Persists agent run headers and step-by-step execution traces into {@code agent_audit}.
 */
@Repository
public class AuditRepository {

    private static final Logger log = LoggerFactory.getLogger(AuditRepository.class);

    private final JdbcTemplate auditJdbc;
    private volatile boolean schemaMigrated = false;

    public AuditRepository(@Qualifier("auditJdbc") JdbcTemplate auditJdbc) {
        this.auditJdbc = auditJdbc;
    }

    @PostConstruct
    public void initSchema() {
        try {
            ensureUsageColumns();
        } catch (Exception ex) {
            log.warn("Deferring audit schema migration; database not ready at startup: {}", ex.getMessage());
        }
    }

    private void ensureUsageColumns() {
        if (schemaMigrated) {
            return;
        }
        synchronized (this) {
            if (schemaMigrated) {
                return;
            }
            auditJdbc.execute("ALTER TABLE agent_audit.agent_runs ADD COLUMN IF NOT EXISTS input_tokens INT NOT NULL DEFAULT 0");
            auditJdbc.execute("ALTER TABLE agent_audit.agent_runs ADD COLUMN IF NOT EXISTS output_tokens INT NOT NULL DEFAULT 0");
            auditJdbc.execute("ALTER TABLE agent_audit.agent_runs ADD COLUMN IF NOT EXISTS llm_cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0.0");
            schemaMigrated = true;
        }
    }

    public void createRun(UUID runId, String question) {
        ensureUsageColumns();
        String sql = """
                INSERT INTO agent_audit.agent_runs
                    (run_id, question, status, attempt_count, self_corrected, total_latency_ms,
                     input_tokens, output_tokens, llm_cost_usd)
                VALUES (?, ?, 'DRAFTING', 0, FALSE, 0, 0, 0, 0.0)
                """;
        auditJdbc.update(sql, runId, question);
    }

    public void completeRun(
            UUID runId,
            String status,
            String finalSql,
            String summary,
            int attemptCount,
            boolean selfCorrected,
            long totalLatencyMs,
            Double estimatedCost,
            int inputTokens,
            int outputTokens,
            double llmCostUsd
    ) {
        ensureUsageColumns();
        String sql = """
                UPDATE agent_audit.agent_runs
                SET status = ?,
                    final_sql = ?,
                    summary = ?,
                    attempt_count = ?,
                    self_corrected = ?,
                    total_latency_ms = ?,
                    estimated_cost = ?,
                    input_tokens = ?,
                    output_tokens = ?,
                    llm_cost_usd = ?
                WHERE run_id = ?
                """;
        auditJdbc.update(
                sql,
                status,
                finalSql,
                summary,
                attemptCount,
                selfCorrected,
                totalLatencyMs,
                estimatedCost,
                inputTokens,
                outputTokens,
                llmCostUsd,
                runId
        );
    }

    public void recordStep(
            UUID runId,
            int attemptNumber,
            String phase,
            String generatedSql,
            String errorType,
            String errorMessage,
            long latencyMs
    ) {
        String sql = """
                INSERT INTO agent_audit.agent_steps
                    (run_id, attempt_number, phase, generated_sql, error_type, error_message, latency_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """;
        auditJdbc.update(
                sql,
                runId,
                attemptNumber,
                phase,
                generatedSql,
                errorType,
                errorMessage,
                latencyMs
        );
    }

    public Optional<RunTraceResponse> findRunTrace(UUID runId) {
        ensureUsageColumns();
        String runSql = """
                SELECT run_id, question, status, final_sql, summary,
                       attempt_count, self_corrected, total_latency_ms, estimated_cost,
                       input_tokens, output_tokens, llm_cost_usd, created_at
                FROM agent_audit.agent_runs
                WHERE run_id = ?
                """;

        List<RunTraceResponse> runs = auditJdbc.query(runSql, (rs, rowNum) -> {
            Object costObj = rs.getObject("estimated_cost");
            Double cost = costObj != null ? ((Number) costObj).doubleValue() : null;
            int inputTokens = rs.getInt("input_tokens");
            int outputTokens = rs.getInt("output_tokens");
            double llmCostUsd = rs.getDouble("llm_cost_usd");
            Timestamp ts = rs.getTimestamp("created_at");
            Instant createdAt = ts != null ? ts.toInstant() : null;

            return new RunTraceResponse(
                    UUID.fromString(rs.getString("run_id")),
                    rs.getString("question"),
                    rs.getString("status"),
                    rs.getString("final_sql"),
                    rs.getString("summary"),
                    rs.getInt("attempt_count"),
                    rs.getBoolean("self_corrected"),
                    rs.getLong("total_latency_ms"),
                    cost,
                    inputTokens,
                    outputTokens,
                    inputTokens + outputTokens,
                    llmCostUsd,
                    createdAt,
                    List.of()
            );
        }, runId);

        if (runs.isEmpty()) {
            return Optional.empty();
        }

        String stepsSql = """
                SELECT step_id, attempt_number, phase, generated_sql,
                       error_type, error_message, latency_ms, created_at
                FROM agent_audit.agent_steps
                WHERE run_id = ?
                ORDER BY step_id ASC
                """;

        List<AgentStepDto> steps = auditJdbc.query(stepsSql, (rs, rowNum) -> {
            Timestamp ts = rs.getTimestamp("created_at");
            return new AgentStepDto(
                    rs.getLong("step_id"),
                    rs.getInt("attempt_number"),
                    rs.getString("phase"),
                    rs.getString("generated_sql"),
                    rs.getString("error_type"),
                    rs.getString("error_message"),
                    rs.getLong("latency_ms"),
                    ts != null ? ts.toInstant() : null
            );
        }, runId);

        RunTraceResponse header = runs.get(0);
        return Optional.of(new RunTraceResponse(
                header.runId(),
                header.question(),
                header.status(),
                header.finalSql(),
                header.summary(),
                header.attemptCount(),
                header.selfCorrected(),
                header.totalLatencyMs(),
                header.estimatedCost(),
                header.inputTokens(),
                header.outputTokens(),
                header.totalTokens(),
                header.llmCostUsd(),
                header.createdAt(),
                steps
        ));
    }

    public List<RunSummaryDto> findRecentRuns(int limit) {
        ensureUsageColumns();
        String sql = """
                SELECT run_id, question, status, attempt_count, self_corrected,
                       total_latency_ms, estimated_cost, input_tokens, output_tokens, llm_cost_usd, created_at
                FROM agent_audit.agent_runs
                ORDER BY created_at DESC
                LIMIT ?
                """;
        return auditJdbc.query(sql, (rs, rowNum) -> {
            Object costObj = rs.getObject("estimated_cost");
            Double cost = costObj != null ? ((Number) costObj).doubleValue() : null;
            int inputTokens = rs.getInt("input_tokens");
            int outputTokens = rs.getInt("output_tokens");
            Timestamp ts = rs.getTimestamp("created_at");
            return new RunSummaryDto(
                    UUID.fromString(rs.getString("run_id")),
                    rs.getString("question"),
                    rs.getString("status"),
                    rs.getInt("attempt_count"),
                    rs.getBoolean("self_corrected"),
                    rs.getLong("total_latency_ms"),
                    cost,
                    inputTokens,
                    outputTokens,
                    inputTokens + outputTokens,
                    rs.getDouble("llm_cost_usd"),
                    ts != null ? ts.toInstant() : null
            );
        }, limit);
    }

    public UsageSummaryDto getUsageSummary(double inputCostPer1M, double outputCostPer1M) {
        ensureUsageColumns();
        String totalsSql = """
                SELECT COUNT(*) AS total_runs,
                       COALESCE(SUM(CASE WHEN status = 'COMPLETED' THEN 1 ELSE 0 END), 0) AS completed_runs,
                       COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed_runs,
                       COALESCE(SUM(CASE WHEN self_corrected THEN 1 ELSE 0 END), 0) AS self_corrected_runs,
                       COALESCE(SUM(input_tokens), 0) AS total_input_tokens,
                       COALESCE(SUM(output_tokens), 0) AS total_output_tokens,
                       COALESCE(SUM(llm_cost_usd), 0.0) AS total_llm_cost_usd,
                       COALESCE(AVG(total_latency_ms), 0.0) AS avg_latency_ms
                FROM agent_audit.agent_runs
                """;

        Map<String, Object> totals = auditJdbc.queryForMap(totalsSql);

        Timestamp cutoff24h = Timestamp.from(Instant.now().minus(Duration.ofHours(24)));
        String last24hSql = """
                SELECT COUNT(*) AS runs_24h,
                       COALESCE(SUM(input_tokens + output_tokens), 0) AS tokens_24h,
                       COALESCE(SUM(llm_cost_usd), 0.0) AS cost_24h
                FROM agent_audit.agent_runs
                WHERE created_at >= ?
                """;
        Map<String, Object> recent = auditJdbc.queryForMap(last24hSql, cutoff24h);

        long totalInput = numberLong(totals.get("total_input_tokens"));
        long totalOutput = numberLong(totals.get("total_output_tokens"));

        return new UsageSummaryDto(
                numberLong(totals.get("total_runs")),
                numberLong(totals.get("completed_runs")),
                numberLong(totals.get("failed_runs")),
                numberLong(totals.get("self_corrected_runs")),
                totalInput,
                totalOutput,
                totalInput + totalOutput,
                numberDouble(totals.get("total_llm_cost_usd")),
                numberDouble(totals.get("avg_latency_ms")),
                numberLong(recent.get("runs_24h")),
                numberLong(recent.get("tokens_24h")),
                numberDouble(recent.get("cost_24h")),
                inputCostPer1M,
                outputCostPer1M
        );
    }

    private static long numberLong(Object val) {
        return val instanceof Number n ? n.longValue() : 0L;
    }

    private static double numberDouble(Object val) {
        return val instanceof Number n ? n.doubleValue() : 0.0;
    }
}

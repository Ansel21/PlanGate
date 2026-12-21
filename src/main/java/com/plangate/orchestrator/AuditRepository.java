package com.plangate.orchestrator;

import com.plangate.api.RunTraceResponse;
import com.plangate.api.RunTraceResponse.AgentStepDto;
import com.plangate.api.RunTraceResponse.RunSummaryDto;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persists agent run headers and step-by-step execution traces into {@code agent_audit}.
 */
@Repository
public class AuditRepository {

    private final JdbcTemplate auditJdbc;

    public AuditRepository(@Qualifier("auditJdbc") JdbcTemplate auditJdbc) {
        this.auditJdbc = auditJdbc;
    }

    public void createRun(UUID runId, String question) {
        String sql = """
                INSERT INTO agent_audit.agent_runs
                    (run_id, question, status, attempt_count, self_corrected, total_latency_ms)
                VALUES (?, ?, 'DRAFTING', 0, FALSE, 0)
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
            Double estimatedCost
    ) {
        String sql = """
                UPDATE agent_audit.agent_runs
                SET status = ?,
                    final_sql = ?,
                    summary = ?,
                    attempt_count = ?,
                    self_corrected = ?,
                    total_latency_ms = ?,
                    estimated_cost = ?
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
        String runSql = """
                SELECT run_id, question, status, final_sql, summary,
                       attempt_count, self_corrected, total_latency_ms, estimated_cost, created_at
                FROM agent_audit.agent_runs
                WHERE run_id = ?
                """;

        List<RunTraceResponse> runs = auditJdbc.query(runSql, (rs, rowNum) -> {
            Object costObj = rs.getObject("estimated_cost");
            Double cost = costObj != null ? ((Number) costObj).doubleValue() : null;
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
                header.createdAt(),
                steps
        ));
    }

    public List<RunSummaryDto> findRecentRuns(int limit) {
        String sql = """
                SELECT run_id, question, status, attempt_count, self_corrected,
                       total_latency_ms, estimated_cost, created_at
                FROM agent_audit.agent_runs
                ORDER BY created_at DESC
                LIMIT ?
                """;
        return auditJdbc.query(sql, (rs, rowNum) -> {
            Object costObj = rs.getObject("estimated_cost");
            Double cost = costObj != null ? ((Number) costObj).doubleValue() : null;
            Timestamp ts = rs.getTimestamp("created_at");
            return new RunSummaryDto(
                    UUID.fromString(rs.getString("run_id")),
                    rs.getString("question"),
                    rs.getString("status"),
                    rs.getInt("attempt_count"),
                    rs.getBoolean("self_corrected"),
                    rs.getLong("total_latency_ms"),
                    cost,
                    ts != null ? ts.toInstant() : null
            );
        }, limit);
    }
}

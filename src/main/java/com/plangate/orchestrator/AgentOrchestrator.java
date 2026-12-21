package com.plangate.orchestrator;

import com.plangate.api.QueryRequest;
import com.plangate.api.QueryResponse;
import com.plangate.api.QueryResponse.ExecutionMetrics;
import com.plangate.guardrail.ExplainCostGate;
import com.plangate.guardrail.ExplainCostGate.CostGateResult;
import com.plangate.guardrail.SqlGuardrailService;
import com.plangate.guardrail.SqlGuardrailService.GuardrailResult;
import com.plangate.llm.SqlLlmClient;
import com.plangate.llm.SqlLlmClient.ReportResponse;
import com.plangate.llm.SqlLlmClient.SqlDraftResponse;
import com.plangate.llm.SqlLlmClient.TokenUsage;
import com.plangate.schema.SchemaService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Bounded self-correcting state machine for SQL generation, validation,
 * cost gating, execution, repair, and root-cause synthesis.
 */
@Service
public class AgentOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(AgentOrchestrator.class);
    private static final int HARD_MAX_RETRIES = 3;
    private static final int DATA_PREVIEW_LIMIT = 25;

    public enum AgentPhase {
        DRAFTING,
        VALIDATING,
        COST_CHECK,
        EXECUTING,
        REPAIRING,
        SYNTHESIZING,
        COMPLETED,
        FAILED
    }

    private final SchemaService schemaService;
    private final SqlLlmClient sqlLlmClient;
    private final SqlGuardrailService guardrailService;
    private final ExplainCostGate explainCostGate;
    private final JdbcTemplate targetJdbc;
    private final AuditRepository auditRepository;
    private final int configuredMaxRetries;
    private final double inputCostPer1MTokens;
    private final double outputCostPer1MTokens;

    public AgentOrchestrator(
            SchemaService schemaService,
            SqlLlmClient sqlLlmClient,
            SqlGuardrailService guardrailService,
            ExplainCostGate explainCostGate,
            @Qualifier("targetJdbc") JdbcTemplate targetJdbc,
            AuditRepository auditRepository,
            @Value("${plangate.guardrail.max-retries:3}") int configuredMaxRetries,
            @Value("${plangate.monitoring.input-cost-per-1m-tokens:0.075}") double inputCostPer1MTokens,
            @Value("${plangate.monitoring.output-cost-per-1m-tokens:0.30}") double outputCostPer1MTokens
    ) {
        this.schemaService = schemaService;
        this.sqlLlmClient = sqlLlmClient;
        this.guardrailService = guardrailService;
        this.explainCostGate = explainCostGate;
        this.targetJdbc = targetJdbc;
        this.auditRepository = auditRepository;
        this.configuredMaxRetries = Math.min(Math.max(configuredMaxRetries, 0), HARD_MAX_RETRIES);
        this.inputCostPer1MTokens = Math.max(0.0, inputCostPer1MTokens);
        this.outputCostPer1MTokens = Math.max(0.0, outputCostPer1MTokens);
    }

    public QueryResponse executeQuery(QueryRequest request) {
        sqlLlmClient.resetRunUsage();
        try {
            return executeQueryInternal(request);
        } finally {
            sqlLlmClient.clearRunUsage();
        }
    }

    private QueryResponse executeQueryInternal(QueryRequest request) {
        long runStartNanos = System.nanoTime();
        UUID runId = UUID.randomUUID();
        String question = request.question().trim();
        int maxRetries = resolveMaxRetries(request.maxRetries());
        int maxAttempts = 1 + maxRetries;

        auditRepository.createRun(runId, question);
        String schemaContext = schemaService.getCompactSchemaPrompt();

        String currentSql = null;
        String safeSql = null;
        Double lastCost = null;
        Long lastEstimatedRows = null;
        String lastErrorType = null;
        String lastErrorMessage = null;
        int attempt = 1;

        // State 1: DRAFTING
        long draftStart = System.nanoTime();
        try {
            SqlDraftResponse draft = sqlLlmClient.draftSql(question, schemaContext);
            currentSql = draft != null ? draft.sql() : null;
            auditRepository.recordStep(
                    runId, attempt, AgentPhase.DRAFTING.name(), currentSql,
                    null, null, elapsedMs(draftStart)
            );
        } catch (Exception ex) {
            lastErrorType = "LLM_DRAFT_ERROR";
            lastErrorMessage = extractMessage(ex);
            auditRepository.recordStep(
                    runId, attempt, AgentPhase.DRAFTING.name(), null,
                    lastErrorType, lastErrorMessage, elapsedMs(draftStart)
            );
            return failRun(runId, runStartNanos, attempt, null, lastCost, lastEstimatedRows,
                    lastErrorType, lastErrorMessage);
        }

        // Bounded Reflection Loop
        while (attempt <= maxAttempts) {
            // State 2: VALIDATING
            long valStart = System.nanoTime();
            GuardrailResult guardrail = guardrailService.validateAndNormalize(currentSql);
            if (!guardrail.valid()) {
                lastErrorType = guardrail.errorType();
                lastErrorMessage = guardrail.errorMessage();
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.VALIDATING.name(), currentSql,
                        lastErrorType, lastErrorMessage, elapsedMs(valStart)
                );
                if (attempt < maxAttempts) {
                    try {
                        currentSql = attemptRepair(runId, attempt, question, schemaContext, currentSql, lastErrorType, lastErrorMessage);
                    } catch (Exception repairEx) {
                        return failRun(runId, runStartNanos, attempt, currentSql, lastCost, lastEstimatedRows,
                                "LLM_REPAIR_ERROR", extractMessage(repairEx));
                    }
                    attempt++;
                    continue;
                }
                return failRun(runId, runStartNanos, attempt, currentSql, lastCost, lastEstimatedRows,
                        lastErrorType, lastErrorMessage);
            }
            safeSql = guardrail.sanitizedSql();
            auditRepository.recordStep(
                    runId, attempt, AgentPhase.VALIDATING.name(), safeSql,
                    null, null, elapsedMs(valStart)
            );

            // State 3: COST_CHECK
            long costStart = System.nanoTime();
            CostGateResult costResult = explainCostGate.evaluate(safeSql);
            lastCost = costResult.totalCost();
            lastEstimatedRows = costResult.planRows();
            if (!costResult.allowed()) {
                lastErrorType = costResult.errorType();
                lastErrorMessage = costResult.errorMessage();
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.COST_CHECK.name(), safeSql,
                        lastErrorType, lastErrorMessage, elapsedMs(costStart)
                );
                if (attempt < maxAttempts) {
                    try {
                        currentSql = attemptRepair(runId, attempt, question, schemaContext, safeSql, lastErrorType, lastErrorMessage);
                    } catch (Exception repairEx) {
                        return failRun(runId, runStartNanos, attempt, safeSql, lastCost, lastEstimatedRows,
                                "LLM_REPAIR_ERROR", extractMessage(repairEx));
                    }
                    attempt++;
                    continue;
                }
                return failRun(runId, runStartNanos, attempt, safeSql, lastCost, lastEstimatedRows,
                        lastErrorType, lastErrorMessage);
            }
            auditRepository.recordStep(
                    runId, attempt, AgentPhase.COST_CHECK.name(), safeSql,
                    null, null, elapsedMs(costStart)
            );

            // State 4: EXECUTING
            long execStart = System.nanoTime();
            List<Map<String, Object>> rows;
            try {
                rows = targetJdbc.queryForList(safeSql);
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.EXECUTING.name(), safeSql,
                        null, null, elapsedMs(execStart)
                );
            } catch (DataAccessException ex) {
                Throwable root = ex.getMostSpecificCause();
                lastErrorType = "SQL_EXECUTION_ERROR";
                lastErrorMessage = root != null && root.getMessage() != null ? root.getMessage() : ex.getMessage();
                log.debug("Attempt {} SQL execution failed: {}", attempt, lastErrorMessage);
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.EXECUTING.name(), safeSql,
                        lastErrorType, lastErrorMessage, elapsedMs(execStart)
                );
                if (attempt < maxAttempts) {
                    try {
                        currentSql = attemptRepair(runId, attempt, question, schemaContext, safeSql, lastErrorType, lastErrorMessage);
                    } catch (Exception repairEx) {
                        return failRun(runId, runStartNanos, attempt, safeSql, lastCost, lastEstimatedRows,
                                "LLM_REPAIR_ERROR", extractMessage(repairEx));
                    }
                    attempt++;
                    continue;
                }
                return failRun(runId, runStartNanos, attempt, safeSql, lastCost, lastEstimatedRows,
                        lastErrorType, lastErrorMessage);
            }

            // State 6: SYNTHESIZING
            boolean selfCorrected = attempt > 1;
            long synthStart = System.nanoTime();
            ReportResponse report;
            try {
                report = sqlLlmClient.synthesizeReport(question, safeSql, rows);
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.SYNTHESIZING.name(), safeSql,
                        null, null, elapsedMs(synthStart)
                );
            } catch (Exception ex) {
                String synthError = extractMessage(ex);
                auditRepository.recordStep(
                        runId, attempt, AgentPhase.SYNTHESIZING.name(), safeSql,
                        "SYNTHESIS_ERROR", synthError, elapsedMs(synthStart)
                );
                report = new ReportResponse(
                        "Query succeeded returning " + rows.size() + " row(s), but summary synthesis failed: " + synthError,
                        List.of("Returned rows: " + rows.size()),
                        false
                );
            }

            TokenUsage usage = currentRunUsage();
            double llmCostUsd = calculateCostUsd(usage);
            long totalLatencyMs = elapsedMs(runStartNanos);

            auditRepository.recordStep(
                    runId, attempt, AgentPhase.COMPLETED.name(), safeSql,
                    null, null, 0L
            );
            auditRepository.completeRun(
                    runId,
                    AgentPhase.COMPLETED.name(),
                    safeSql,
                    report.summary(),
                    attempt,
                    selfCorrected,
                    totalLatencyMs,
                    lastCost,
                    usage.inputTokens(),
                    usage.outputTokens(),
                    llmCostUsd
            );

            List<Map<String, Object>> preview = rows.subList(0, Math.min(rows.size(), DATA_PREVIEW_LIMIT));
            return new QueryResponse(
                    runId,
                    AgentPhase.COMPLETED.name(),
                    report.summary(),
                    report.keyFindings() != null ? report.keyFindings() : List.of(),
                    report.anomalyDetected(),
                    safeSql,
                    new ExecutionMetrics(
                            attempt,
                            selfCorrected,
                            totalLatencyMs,
                            lastCost,
                            lastEstimatedRows,
                            rows.size(),
                            usage.inputTokens(),
                            usage.outputTokens(),
                            usage.totalTokens(),
                            llmCostUsd,
                            lastErrorType,
                            lastErrorMessage
                    ),
                    preview
            );
        }

        return failRun(runId, runStartNanos, attempt - 1, safeSql != null ? safeSql : currentSql,
                lastCost, lastEstimatedRows, lastErrorType, lastErrorMessage);
    }

    private String attemptRepair(
            UUID runId,
            int attempt,
            String question,
            String schemaContext,
            String failedSql,
            String errorType,
            String errorMessage
    ) {
        long repairStart = System.nanoTime();
        SqlDraftResponse repaired = sqlLlmClient.repairSql(
                question, schemaContext, failedSql, errorType, errorMessage
        );
        String nextSql = repaired != null ? repaired.sql() : null;
        auditRepository.recordStep(
                runId, attempt, AgentPhase.REPAIRING.name(), nextSql,
                errorType, errorMessage, elapsedMs(repairStart)
        );
        return nextSql;
    }

    private QueryResponse failRun(
            UUID runId,
            long runStartNanos,
            int attemptCount,
            String finalSql,
            Double estimatedCost,
            Long estimatedRows,
            String errorType,
            String errorMessage
    ) {
        TokenUsage usage = currentRunUsage();
        double llmCostUsd = calculateCostUsd(usage);
        long totalLatencyMs = elapsedMs(runStartNanos);
        String summary = "Run failed [" + errorType + "]: " + errorMessage;
        auditRepository.recordStep(
                runId, attemptCount, AgentPhase.FAILED.name(), finalSql,
                errorType, errorMessage, 0L
        );
        auditRepository.completeRun(
                runId,
                AgentPhase.FAILED.name(),
                finalSql,
                summary,
                attemptCount,
                false,
                totalLatencyMs,
                estimatedCost,
                usage.inputTokens(),
                usage.outputTokens(),
                llmCostUsd
        );
        return new QueryResponse(
                runId,
                AgentPhase.FAILED.name(),
                summary,
                List.of(),
                false,
                finalSql,
                new ExecutionMetrics(
                        attemptCount,
                        false,
                        totalLatencyMs,
                        estimatedCost,
                        estimatedRows,
                        0,
                        usage.inputTokens(),
                        usage.outputTokens(),
                        usage.totalTokens(),
                        llmCostUsd,
                        errorType,
                        errorMessage
                ),
                List.of()
        );
    }

    private TokenUsage currentRunUsage() {
        TokenUsage usage = sqlLlmClient.getRunUsage();
        return usage != null ? usage : new TokenUsage(0, 0, 0);
    }

    private double calculateCostUsd(TokenUsage usage) {
        return (usage.inputTokens() / 1_000_000.0) * inputCostPer1MTokens
                + (usage.outputTokens() / 1_000_000.0) * outputCostPer1MTokens;
    }

    private int resolveMaxRetries(Integer requested) {
        if (requested == null) {
            return configuredMaxRetries;
        }
        return Math.min(Math.max(requested, 0), HARD_MAX_RETRIES);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static String extractMessage(Throwable ex) {
        Throwable curr = ex;
        while (curr.getCause() != null && curr.getCause() != curr) {
            curr = curr.getCause();
        }
        return curr.getMessage() != null ? curr.getMessage() : ex.getClass().getSimpleName();
    }
}

package com.plangate.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public record QueryResponse(
        UUID runId,
        String status,
        String summary,
        List<String> keyFindings,
        boolean anomalyDetected,
        String executedSql,
        ExecutionMetrics metrics,
        List<Map<String, Object>> dataPreview
) {
    public record ExecutionMetrics(
            int attemptCount,
            boolean selfCorrected,
            long totalLatencyMs,
            Double estimatedCost,
            Long estimatedRows,
            int returnedRows,
            int inputTokens,
            int outputTokens,
            int totalTokens,
            double llmCostUsd,
            String lastErrorType,
            String lastErrorMessage
    ) {
    }
}

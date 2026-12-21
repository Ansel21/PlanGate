package com.plangate.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RunTraceResponse(
        UUID runId,
        String question,
        String status,
        String finalSql,
        String summary,
        int attemptCount,
        boolean selfCorrected,
        long totalLatencyMs,
        Double estimatedCost,
        int inputTokens,
        int outputTokens,
        int totalTokens,
        double llmCostUsd,
        Instant createdAt,
        List<AgentStepDto> steps
) {
    public record AgentStepDto(
            long stepId,
            int attemptNumber,
            String phase,
            String generatedSql,
            String errorType,
            String errorMessage,
            long latencyMs,
            Instant createdAt
    ) {
    }

    public record RunSummaryDto(
            UUID runId,
            String question,
            String status,
            int attemptCount,
            boolean selfCorrected,
            long totalLatencyMs,
            Double estimatedCost,
            int inputTokens,
            int outputTokens,
            int totalTokens,
            double llmCostUsd,
            Instant createdAt
    ) {
    }

    public record UsageSummaryDto(
            long totalRuns,
            long completedRuns,
            long failedRuns,
            long selfCorrectedRuns,
            long totalInputTokens,
            long totalOutputTokens,
            long totalTokens,
            double totalLlmCostUsd,
            double avgLatencyMs,
            long last24hRuns,
            long last24hTokens,
            double last24hCostUsd,
            double inputCostPer1MTokens,
            double outputCostPer1MTokens
    ) {
    }
}

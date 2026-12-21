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
            Instant createdAt
    ) {
    }
}

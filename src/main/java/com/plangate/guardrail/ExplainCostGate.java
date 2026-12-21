package com.plangate.guardrail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Evaluates PostgreSQL EXPLAIN (FORMAT JSON) execution plans before running queries,
 * rejecting plans whose Total Cost exceeds {@code plangate.guardrail.max-query-cost}.
 */
@Service
public class ExplainCostGate {

    private final JdbcTemplate targetJdbc;
    private final ObjectMapper objectMapper;
    private final double maxQueryCost;

    public ExplainCostGate(
            @Qualifier("targetJdbc") JdbcTemplate targetJdbc,
            ObjectMapper objectMapper,
            @Value("${plangate.guardrail.max-query-cost:50000.0}") double maxQueryCost
    ) {
        this.targetJdbc = targetJdbc;
        this.objectMapper = objectMapper;
        this.maxQueryCost = maxQueryCost;
    }

    public CostGateResult evaluate(String safeSql) {
        try {
            String explainJson = targetJdbc.queryForObject(
                    "EXPLAIN (FORMAT JSON) " + safeSql,
                    (rs, rowNum) -> rs.getString(1)
            );
            if (explainJson == null || explainJson.isBlank()) {
                return CostGateResult.error("EXPLAIN_EMPTY", "EXPLAIN (FORMAT JSON) returned empty output.");
            }

            JsonNode root = objectMapper.readTree(explainJson);
            JsonNode plan = root.path(0).path("Plan");
            if (plan.isMissingNode()) {
                return CostGateResult.error("EXPLAIN_PARSE_ERROR", "Missing 'Plan' node in EXPLAIN JSON.");
            }

            double totalCost = plan.path("Total Cost").asDouble(0.0);
            long planRows = plan.path("Plan Rows").asLong(0L);

            if (totalCost > maxQueryCost) {
                String thresholdStr = maxQueryCost == Math.floor(maxQueryCost)
                        ? String.valueOf((long) maxQueryCost)
                        : String.valueOf(maxQueryCost);
                return CostGateResult.costExceeded(
                        totalCost,
                        planRows,
                        "Query plan cost (" + totalCost + ") exceeds threshold " + thresholdStr
                                + ". Narrow the date range or filter on indexed columns."
                );
            }

            return CostGateResult.allowed(totalCost, planRows);
        } catch (DataAccessException ex) {
            Throwable root = ex.getMostSpecificCause();
            String msg = root != null && root.getMessage() != null ? root.getMessage() : ex.getMessage();
            return CostGateResult.error("SQL_EXECUTION_ERROR", msg);
        } catch (Exception ex) {
            return CostGateResult.error("EXPLAIN_PARSE_ERROR", ex.getMessage());
        }
    }

    public record CostGateResult(
            boolean allowed,
            double totalCost,
            long planRows,
            String errorType,
            String errorMessage
    ) {
        public static CostGateResult allowed(double totalCost, long planRows) {
            return new CostGateResult(true, totalCost, planRows, null, null);
        }

        public static CostGateResult costExceeded(double totalCost, long planRows, String message) {
            return new CostGateResult(false, totalCost, planRows, "COST_THRESHOLD_EXCEEDED", message);
        }

        public static CostGateResult error(String errorType, String message) {
            return new CostGateResult(false, 0.0, 0L, errorType, message);
        }
    }
}

package com.plangate.orchestrator;

import com.plangate.api.GlobalExceptionHandler.RunNotFoundException;
import com.plangate.api.QueryRequest;
import com.plangate.api.QueryResponse;
import com.plangate.api.RunTraceResponse;
import com.plangate.api.RunTraceResponse.RunSummaryDto;
import com.plangate.api.RunTraceResponse.UsageSummaryDto;
import com.plangate.schema.SchemaService;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class AgentController {

    private final AgentOrchestrator orchestrator;
    private final AuditRepository auditRepository;
    private final SchemaService schemaService;
    private final JdbcTemplate targetJdbc;
    private final JdbcTemplate auditJdbc;
    private final double inputCostPer1MTokens;
    private final double outputCostPer1MTokens;
    private final Instant startedAt = Instant.now();

    public AgentController(
            AgentOrchestrator orchestrator,
            AuditRepository auditRepository,
            SchemaService schemaService,
            @Qualifier("targetJdbc") JdbcTemplate targetJdbc,
            @Qualifier("auditJdbc") JdbcTemplate auditJdbc,
            @Value("${plangate.monitoring.input-cost-per-1m-tokens:0.075}") double inputCostPer1MTokens,
            @Value("${plangate.monitoring.output-cost-per-1m-tokens:0.30}") double outputCostPer1MTokens
    ) {
        this.orchestrator = orchestrator;
        this.auditRepository = auditRepository;
        this.schemaService = schemaService;
        this.targetJdbc = targetJdbc;
        this.auditJdbc = auditJdbc;
        this.inputCostPer1MTokens = Math.max(0.0, inputCostPer1MTokens);
        this.outputCostPer1MTokens = Math.max(0.0, outputCostPer1MTokens);
    }

    @PostMapping("/query")
    public ResponseEntity<QueryResponse> query(@Valid @RequestBody QueryRequest request) {
        return ResponseEntity.ok(orchestrator.executeQuery(request));
    }

    @GetMapping("/runs")
    public ResponseEntity<List<RunSummaryDto>> listRecentRuns() {
        return ResponseEntity.ok(auditRepository.findRecentRuns(25));
    }

    @GetMapping("/runs/{runId}/trace")
    public ResponseEntity<RunTraceResponse> getTrace(@PathVariable UUID runId) {
        return auditRepository.findRunTrace(runId)
                .map(ResponseEntity::ok)
                .orElseThrow(() -> new RunNotFoundException(runId));
    }

    @GetMapping("/schema")
    public ResponseEntity<Map<String, String>> getSchema() {
        return ResponseEntity.ok(Map.of("schemaPrompt", schemaService.getCompactSchemaPrompt()));
    }

    @GetMapping("/metrics/usage")
    public ResponseEntity<UsageSummaryDto> getUsageSummary() {
        return ResponseEntity.ok(auditRepository.getUsageSummary(inputCostPer1MTokens, outputCostPer1MTokens));
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        String targetStatus = checkDb(targetJdbc);
        String auditStatus = checkDb(auditJdbc);
        boolean healthy = "UP".equals(targetStatus) && "UP".equals(auditStatus);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", healthy ? "UP" : "DOWN");
        body.put("targetDb", targetStatus);
        body.put("auditDb", auditStatus);
        body.put("uptimeSeconds", Duration.between(startedAt, Instant.now()).toSeconds());
        body.put("timestamp", Instant.now().toString());

        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    private static String checkDb(JdbcTemplate jdbc) {
        try {
            Integer result = jdbc.queryForObject("SELECT 1", Integer.class);
            return Integer.valueOf(1).equals(result) ? "UP" : "DOWN";
        } catch (Exception ex) {
            return "DOWN";
        }
    }
}

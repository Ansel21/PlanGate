package com.plangate.orchestrator;

import com.plangate.api.GlobalExceptionHandler.RunNotFoundException;
import com.plangate.api.QueryRequest;
import com.plangate.api.QueryResponse;
import com.plangate.api.RunTraceResponse;
import com.plangate.api.RunTraceResponse.RunSummaryDto;
import com.plangate.schema.SchemaService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1")
public class AgentController {

    private final AgentOrchestrator orchestrator;
    private final AuditRepository auditRepository;
    private final SchemaService schemaService;

    public AgentController(
            AgentOrchestrator orchestrator,
            AuditRepository auditRepository,
            SchemaService schemaService
    ) {
        this.orchestrator = orchestrator;
        this.auditRepository = auditRepository;
        this.schemaService = schemaService;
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
}

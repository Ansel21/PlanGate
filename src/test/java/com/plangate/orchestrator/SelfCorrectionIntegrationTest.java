package com.plangate.orchestrator;

import com.plangate.api.QueryRequest;
import com.plangate.api.QueryResponse;
import com.plangate.api.RunTraceResponse;
import com.plangate.guardrail.ExplainCostGate;
import com.plangate.guardrail.ExplainCostGate.CostGateResult;
import com.plangate.llm.SqlLlmClient;
import com.plangate.llm.SqlLlmClient.ReportResponse;
import com.plangate.llm.SqlLlmClient.SqlDraftResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "plangate.datasource.target.jdbc-url=jdbc:h2:mem:plangate_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "plangate.datasource.target.username=sa",
        "plangate.datasource.target.password=",
        "plangate.datasource.target.driver-class-name=org.h2.Driver",
        "plangate.datasource.audit.jdbc-url=jdbc:h2:mem:plangate_it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "plangate.datasource.audit.username=sa",
        "plangate.datasource.audit.password=",
        "plangate.datasource.audit.driver-class-name=org.h2.Driver",
        "spring.ai.openai.api-key=test-key"
})
class SelfCorrectionIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    @Qualifier("auditDataSource")
    private DataSource auditDataSource;

    @Autowired
    @Qualifier("targetJdbc")
    private JdbcTemplate targetJdbc;

    @MockitoBean
    private SqlLlmClient sqlLlmClient;

    @MockitoBean
    private ExplainCostGate explainCostGate;

    @BeforeEach
    void setUpDatabase() {
        ResourceDatabasePopulator populator = new ResourceDatabasePopulator(new ClassPathResource("test-schema.sql"));
        populator.execute(auditDataSource);
        when(explainCostGate.evaluate(anyString())).thenReturn(CostGateResult.allowed(42.5, 2L));
    }

    @Test
    void repairsInvalidColumnOnAttemptTwoAndPersistsAuditTrace() {
        when(sqlLlmClient.draftSql(anyString(), anyString()))
                .thenReturn(new SqlDraftResponse(
                        "SELECT non_existent_col FROM payments",
                        "Initial draft intentionally references a non-existent column"
                ));

        when(sqlLlmClient.repairSql(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new SqlDraftResponse(
                        "SELECT status, COUNT(*) AS payment_count FROM payments GROUP BY status ORDER BY payment_count DESC",
                        "Replaced non_existent_col with valid status column"
                ));

        when(sqlLlmClient.synthesizeReport(anyString(), anyString(), anyList()))
                .thenReturn(new ReportResponse(
                        "Observed 1 FAILED payment (GATEWAY_TIMEOUT) and 1 SUCCESS payment.",
                        List.of("FAILED payments: 1", "SUCCESS payments: 1"),
                        true
                ));

        ResponseEntity<QueryResponse> httpResponse = restTemplate.postForEntity(
                "/api/v1/query",
                new QueryRequest("Summarize payment status counts", 3),
                QueryResponse.class
        );

        assertThat(httpResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        QueryResponse body = httpResponse.getBody();
        assertThat(body).isNotNull();
        assertThat(body.status()).isEqualTo("COMPLETED");
        assertThat(body.metrics().selfCorrected()).isTrue();
        assertThat(body.metrics().attemptCount()).isEqualTo(2);
        assertThat(body.executedSql()).containsIgnoringCase("GROUP BY status");
        assertThat(body.executedSql()).containsIgnoringCase("LIMIT 100");
        assertThat(body.anomalyDetected()).isTrue();
        assertThat(body.dataPreview()).hasSize(2);

        ArgumentCaptor<String> failedSqlCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> errorMsgCaptor = ArgumentCaptor.forClass(String.class);
        verify(sqlLlmClient).repairSql(
                eq("Summarize payment status counts"),
                anyString(),
                failedSqlCaptor.capture(),
                eq("SQL_EXECUTION_ERROR"),
                errorMsgCaptor.capture()
        );
        assertThat(failedSqlCaptor.getValue()).containsIgnoringCase("non_existent_col");
        assertThat(errorMsgCaptor.getValue()).containsIgnoringCase("non_existent_col");

        ResponseEntity<RunTraceResponse> traceResponse = restTemplate.getForEntity(
                "/api/v1/runs/" + body.runId() + "/trace",
                RunTraceResponse.class
        );
        assertThat(traceResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        RunTraceResponse trace = traceResponse.getBody();
        assertThat(trace).isNotNull();
        assertThat(trace.selfCorrected()).isTrue();
        assertThat(trace.attemptCount()).isEqualTo(2);
        assertThat(trace.steps()).extracting(RunTraceResponse.AgentStepDto::phase)
                .containsExactly(
                        "DRAFTING",
                        "VALIDATING",
                        "COST_CHECK",
                        "EXECUTING",
                        "REPAIRING",
                        "VALIDATING",
                        "COST_CHECK",
                        "EXECUTING",
                        "SYNTHESIZING",
                        "COMPLETED"
                );

        ResponseEntity<String> healthResponse = restTemplate.getForEntity("/api/v1/health", String.class);
        assertThat(healthResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(healthResponse.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<RunTraceResponse.UsageSummaryDto> usageResponse = restTemplate.getForEntity(
                "/api/v1/metrics/usage",
                RunTraceResponse.UsageSummaryDto.class
        );
        assertThat(usageResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(usageResponse.getBody()).isNotNull();
        assertThat(usageResponse.getBody().totalRuns()).isEqualTo(1L);
        assertThat(usageResponse.getBody().selfCorrectedRuns()).isEqualTo(1L);

        ResponseEntity<String> actuatorHealthResponse = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(actuatorHealthResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(actuatorHealthResponse.getBody()).contains("\"status\":\"UP\"");

        ResponseEntity<String> actuatorMetricsResponse = restTemplate.getForEntity("/actuator/metrics", String.class);
        assertThat(actuatorMetricsResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(actuatorMetricsResponse.getBody()).contains("\"plangate.query\"");

        ResponseEntity<String> queryMetricResponse = restTemplate.getForEntity(
                "/actuator/metrics/plangate.query",
                String.class
        );
        assertThat(queryMetricResponse.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(queryMetricResponse.getBody()).contains("\"name\":\"plangate.query\"");
        assertThat(queryMetricResponse.getBody()).contains("COMPLETED");
    }
}

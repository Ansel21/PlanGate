package com.plangate.guardrail;

import com.plangate.guardrail.SqlGuardrailService.GuardrailResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SqlGuardrailServiceTest {

    private SqlGuardrailService guardrailService;

    @BeforeEach
    void setUp() {
        guardrailService = new SqlGuardrailService(100L);
    }

    @Test
    void rejectsDropTable() {
        GuardrailResult result = guardrailService.validateAndNormalize("DROP TABLE orders;");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_NON_SELECT");
    }

    @Test
    void rejectsDeleteStatement() {
        GuardrailResult result = guardrailService.validateAndNormalize("DELETE FROM payments WHERE status = 'FAILED'");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_NON_SELECT");
    }

    @Test
    void rejectsUpdateStatement() {
        GuardrailResult result = guardrailService.validateAndNormalize("UPDATE users SET tier = 'ENTERPRISE' WHERE id = 1");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_NON_SELECT");
    }

    @Test
    void rejectsPgSleepFunction() {
        GuardrailResult result = guardrailService.validateAndNormalize("SELECT pg_sleep(10)");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_BLOCKED_FUNCTION");
        assertThat(result.errorMessage()).contains("pg_sleep");
    }

    @Test
    void rejectsPgReadFileInsideCte() {
        GuardrailResult result = guardrailService.validateAndNormalize(
                "WITH leak AS (SELECT pg_read_file('/etc/passwd') AS content) SELECT * FROM leak"
        );
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_BLOCKED_FUNCTION");
    }

    @Test
    void rejectsMultiStatementInjection() {
        GuardrailResult result = guardrailService.validateAndNormalize("SELECT id FROM users; DROP TABLE orders");
        assertThat(result.valid()).isFalse();
        assertThat(result.errorType()).isEqualTo("GUARDRAIL_MULTI_STATEMENT");
    }

    @Test
    void rewritesMissingLimitToLimit100() {
        GuardrailResult result = guardrailService.validateAndNormalize("SELECT id, email FROM users WHERE tier = 'PRO'");
        assertThat(result.valid()).isTrue();
        assertThat(result.sanitizedSql()).containsIgnoringCase("LIMIT 100");
    }

    @Test
    void capsExcessiveLimitTo100() {
        GuardrailResult result = guardrailService.validateAndNormalize("SELECT id, email FROM users LIMIT 5000");
        assertThat(result.valid()).isTrue();
        assertThat(result.sanitizedSql()).containsIgnoringCase("LIMIT 100");
        assertThat(result.sanitizedSql()).doesNotContain("5000");
    }

    @Test
    void stripsMarkdownFencesAndTrailingSemicolons() {
        String raw = """
                ```sql
                SELECT id, name FROM payment_gateways WHERE is_active = true LIMIT 10;
                ```
                """;
        GuardrailResult result = guardrailService.validateAndNormalize(raw);
        assertThat(result.valid()).isTrue();
        assertThat(result.sanitizedSql()).containsIgnoringCase("LIMIT 10");
        assertThat(result.sanitizedSql()).doesNotContain("```");
        assertThat(result.sanitizedSql()).doesNotEndWith(";");
    }
}

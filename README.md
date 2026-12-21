# PlanGate — Self-Correcting SQL & Data-Ops Agent

**PlanGate** (`com.plangate`) translates natural-language operational questions into verified, read-only PostgreSQL queries, enforces AST & `EXPLAIN (FORMAT JSON)` cost guardrails, repairs failed or overly expensive queries in a bounded reflection loop, and produces structured root-cause reports with full audit traces.

## Architecture

- **Dual HikariCP Pools (`DataSourceConfig`)**:
  - `targetJdbc`: read-only pool (`agent_ro`, max 5 connections, `statement_timeout = 5000ms`).
  - `auditJdbc`: read-write pool (`postgres`) strictly for `agent_audit.agent_runs` and `agent_audit.agent_steps`.
- **Schema Context Builder (`SchemaService`)**: inspects `information_schema` + 3 sample rows per `public` table.
- **Deterministic SQL Guardrail (`SqlGuardrailService`)**: JSqlParser 5.1 AST validation (single `SELECT` only, blocks `pg_sleep`, `pg_read_file`, `pg_ls_dir`, `dblink`, `lo_import`, `lo_export`, caps `LIMIT 100`).
- **Query Cost Gate (`ExplainCostGate`)**: parses `EXPLAIN (FORMAT JSON)` and rejects plans whose `Total Cost > 50000.0`.
- **Bounded Reflection Loop (`AgentOrchestrator`)**: `DRAFTING -> VALIDATING -> COST_CHECK -> EXECUTING -> (REPAIRING <= 3) -> SYNTHESIZING -> COMPLETED/FAILED`.

## 1. Start PostgreSQL with Anomaly Seed Data

```bash
docker compose up -d
```

## 2. Export LLM Environment Variables

### Option A: Google Gemini (OpenAI-compatible endpoint)
```bash
export LLM_BASE_URL="https://generativelanguage.googleapis.com/v1beta/openai"
export LLM_API_KEY="your-gemini-api-key"
export LLM_MODEL="gemini-3.5-flash-lite"
```

### Option B: Local Ollama (`qwen2.5-coder`)
```bash
export LLM_BASE_URL="http://localhost:11434/v1"
export LLM_API_KEY="ollama"
export LLM_MODEL="qwen2.5-coder"
```

*(On Windows PowerShell, use `$env:LLM_BASE_URL = "..."`, `$env:LLM_API_KEY = "..."`, `$env:LLM_MODEL = "..."`.)*

## 3. Run PlanGate

```bash
mvn spring-boot:run
```

## 4. Query the REST API

### Investigate Anomaly 1 (Payment Gateway Timeout Spike)
```bash
curl -s -X POST http://localhost:8080/api/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question": "Why did payment failures spike in the last 48 hours?", "maxRetries": 3}'
```

### Investigate Anomaly 2 (Zero-Stock Cancelled Orders)
```bash
curl -s -X POST http://localhost:8080/api/v1/query \
  -H "Content-Type: application/json" \
  -d '{"question": "Which out-of-stock products have high order cancellations in the last 48 hours?", "maxRetries": 3}'
```

### Inspect Execution & Self-Correction Audit Trace
```bash
curl -s http://localhost:8080/api/v1/runs/<RUN_ID>/trace
```

## 5. Run Tests

### Offline Unit & Self-Correction Integration Tests
```bash
mvn test -Dtest=SqlGuardrailServiceTest,SelfCorrectionIntegrationTest
```

### Live Evaluation Benchmark Suite (20 Cases)
Ensure PostgreSQL (`docker compose up -d`) and your LLM env vars are active, then run:
```bash
mvn test -Dgroups=eval
```

## 6. Automated CI/CD Deployment (GitHub Actions -> Oracle VM)

PlanGate deploys automatically via [`.github/workflows/deploy.yml`](.github/workflows/deploy.yml) to an Oracle Linux 9 VM running Docker Compose (`docker-compose.prod.yml`, `Dockerfile.prebuilt`, `Caddyfile`) with Caddy HTTPS.

### Deployment Triggers
- **Automatic:** Pushing or merging any branch to `main` (e.g., `git push origin HEAD:main` or merging a pull request into `main`).
- **Manual:** Running the workflow manually from GitHub **Actions** (`workflow_dispatch`).

### Why Builds Run on GitHub Actions
The target Oracle Linux 9 VM has only **503 MB RAM**, which is insufficient to run Maven builds and tests alongside PostgreSQL, Spring Boot, and Caddy. Instead, the `ubuntu-latest` (Java 21) GitHub Actions runner executes `mvn -B test`, packages `target/plangate-1.0.0.jar`, and transfers only the prebuilt JAR and deployment config files (`Dockerfile.prebuilt`, `docker-compose.prod.yml`, `Caddyfile`, `.dockerignore`, `docker/init.sql`) over SSH to `~/plangate/`.

### Required GitHub Environment Secrets (`SSH Secrets`)
The `deploy` job uses the **`SSH Secrets`** GitHub Environment. Configure these environment secrets under **Settings -> Environments -> SSH Secrets** (or **Settings -> Secrets and variables -> Actions -> Environment secrets** under `SSH Secrets`):

| Secret | Value |
| --- | --- |
| `OCI_HOST` | Public IP address or hostname of the Oracle VM |
| `OCI_USER` | SSH username on the Oracle VM (`opc`) |
| `OCI_SSH_KEY` | Full contents of the SSH private key for `OCI_USER` |

### Server State & Health Verification
- **Preserved `.env`:** The VM's existing `~/plangate/.env` file (containing `LLM_API_KEY`, `POSTGRES_PASSWORD`, etc.) is left untouched across deployments.
- **Health Check Gate:** After running `sudo docker compose -f docker-compose.prod.yml up -d --build`, the workflow polls `http://127.0.0.1:8080/api/v1/health` until it returns HTTP 200 with `"UP"` before succeeding.

## 7. OpenTelemetry Observability (OTLP / Grafana Cloud)

PlanGate exports OpenTelemetry traces and metrics via OTLP/HTTP using Micrometer Tracing and `micrometer-registry-otlp`. Export is **disabled by default** (`OTEL_ENABLED=false`) so offline tests and unconfigured servers never emit `localhost:4318` connection errors.

### Enable OTLP Export in `~/plangate/.env`
Add or update these variables in `~/plangate/.env` on the Oracle VM (see [`.env.example`](.env.example)), then restart with `sudo docker compose -f docker-compose.prod.yml up -d`:

```dotenv
OTEL_ENABLED=true
OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=https://otlp-gateway-prod-us-east-0.grafana.net/otlp/v1/traces
OTEL_EXPORTER_OTLP_METRICS_ENDPOINT=https://otlp-gateway-prod-us-east-0.grafana.net/otlp/v1/metrics
OTEL_EXPORTER_OTLP_HEADERS=Authorization=Basic%20<base64(instanceId:apiToken)>
OTEL_TRACING_SAMPLING=1.0
```

| Environment Variable | Default | Purpose |
| --- | --- | --- |
| `OTEL_ENABLED` | `false` | Enables `management.tracing.enabled` and OTLP trace/metric export |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | `http://localhost:4318/v1/traces` | OTLP/HTTP endpoint for traces (maps to `management.otlp.tracing.endpoint`) |
| `OTEL_EXPORTER_OTLP_METRICS_ENDPOINT` | `http://localhost:4318/v1/metrics` | OTLP/HTTP endpoint for metrics (maps to `management.otlp.metrics.export.url`) |
| `OTEL_EXPORTER_OTLP_HEADERS` | *(empty)* | Comma-separated `key=value` OTLP auth headers (e.g., Grafana Cloud `Authorization=Basic%20...`) |
| `OTEL_TRACING_SAMPLING` | `1.0` | Trace sampling probability (`0.0` to `1.0`) |

For a local OTLP collector instead of Grafana Cloud Free, keep `OTEL_ENABLED=true` and point the trace/metric endpoints to your collector's `/v1/traces` and `/v1/metrics` URLs with `OTEL_EXPORTER_OTLP_HEADERS` empty.

### Exported Traces & Metrics
- **Actuator Metrics (`/actuator/metrics`, `/actuator/health`, `/actuator/info`):** Exposed locally on port `8080` (`management.metrics.tags.application=plangate`).
- **`plangate.query` Observation (`AgentOrchestrator`):** Captures end-to-end query spans and timers with low-cardinality tags (`status`, `self_corrected`, `attempt_count`, and `error_type` on failure) plus `run_id`.
- **Spring AI `gen_ai.*` Observations:** Tracks LLM latency and token/client spans (`log-prompt`, `log-completion`, and `include-error-logging` remain `false` for privacy and low memory usage).
- **JVM & HikariCP Metrics:** Standard JVM memory/GC/thread metrics and dual-pool (`targetJdbc` / `auditJdbc`) HikariCP connection metrics.

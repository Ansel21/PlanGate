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

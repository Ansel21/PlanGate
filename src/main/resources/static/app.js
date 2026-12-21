const form = document.getElementById("query-form");
const questionInput = document.getElementById("question-input");
const maxRetriesSelect = document.getElementById("max-retries");
const submitBtn = document.getElementById("btn-submit");
const submitSpinner = document.getElementById("submit-spinner");
const submitLabel = document.getElementById("submit-label");

const emptyState = document.getElementById("empty-state");
const resultsContainer = document.getElementById("results-container");
const historyList = document.getElementById("history-list");

const kpiStatus = document.getElementById("kpi-status");
const kpiSelfCorrected = document.getElementById("kpi-self-corrected");
const kpiAttempts = document.getElementById("kpi-attempts");
const kpiCost = document.getElementById("kpi-cost");
const kpiLatency = document.getElementById("kpi-latency");
const kpiTokens = document.getElementById("kpi-tokens");

const healthPill = document.getElementById("health-pill");
const healthDot = document.getElementById("health-dot");
const healthText = document.getElementById("health-text");
const btnUsage = document.getElementById("btn-usage");
const usageModal = document.getElementById("usage-modal");
const usageModalBody = document.getElementById("usage-modal-body");

const anomalyBadge = document.getElementById("anomaly-badge");
const reportSummary = document.getElementById("report-summary");
const keyFindings = document.getElementById("key-findings");
const sqlPreview = document.getElementById("sql-preview");
const traceRunId = document.getElementById("trace-run-id");
const traceTimeline = document.getElementById("trace-timeline");
const previewCount = document.getElementById("preview-count");
const tableWrapper = document.getElementById("table-wrapper");

const schemaModal = document.getElementById("schema-modal");
const schemaContent = document.getElementById("schema-content");

let activeRunId = null;

function setLoading(isLoading) {
    submitBtn.disabled = isLoading;
    submitSpinner.classList.toggle("hidden", !isLoading);
    submitLabel.textContent = isLoading ? "Running Reflection Loop..." : "Run PlanGate Agent";
}

function escapeHtml(value) {
    if (value === null || value === undefined) return "";
    return String(value)
        .replaceAll("&", "&amp;")
        .replaceAll("<", "&lt;")
        .replaceAll(">", "&gt;")
        .replaceAll('"', "&quot;");
}

function formatNumber(val) {
    if (val === null || val === undefined) return "—";
    return Number(val).toLocaleString(undefined, { maximumFractionDigits: 2 });
}

function formatUsd(val) {
    if (val === null || val === undefined) return "$0.0000";
    return "$" + Number(val).toFixed(4);
}

function formatUptime(seconds) {
    const s = Math.max(0, Number(seconds) || 0);
    const d = Math.floor(s / 86400);
    const h = Math.floor((s % 86400) / 3600);
    const m = Math.floor((s % 3600) / 60);
    if (d > 0) return `${d}d ${h}h`;
    if (h > 0) return `${h}h ${m}m`;
    return `${m}m`;
}

async function runQuery(question, maxRetries) {
    setLoading(true);
    try {
        const res = await fetch("/api/v1/query", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ question, maxRetries: Number(maxRetries) })
        });
        const data = await res.json();
        if (!res.ok) {
            throw new Error(data.message || `Request failed (${res.status})`);
        }
        activeRunId = data.runId;
        renderQueryResponse(data);
        await Promise.all([loadTrace(data.runId), loadRecentRuns(), loadUsageSummary()]);
    } catch (err) {
        alert("PlanGate request failed: " + err.message);
    } finally {
        setLoading(false);
    }
}

function renderQueryResponse(data) {
    emptyState.classList.add("hidden");
    resultsContainer.classList.remove("hidden");

    const isCompleted = data.status === "COMPLETED";
    kpiStatus.textContent = data.status;
    kpiStatus.className = "badge " + (isCompleted ? "badge-emerald" : "badge-rose");

    const selfCorrected = Boolean(data.metrics && data.metrics.selfCorrected);
    kpiSelfCorrected.classList.toggle("hidden", !selfCorrected);

    kpiAttempts.textContent = data.metrics ? `${data.metrics.attemptCount} attempt(s)` : "—";

    if (data.metrics && data.metrics.estimatedCost !== null && data.metrics.estimatedCost !== undefined) {
        const estRows = data.metrics.estimatedRows ?? "—";
        kpiCost.textContent = `${formatNumber(data.metrics.estimatedCost)} / ${estRows} rows`;
    } else {
        kpiCost.textContent = "—";
    }

    if (data.metrics) {
        kpiLatency.textContent = `${data.metrics.totalLatencyMs} ms / ${data.metrics.returnedRows} rows`;
        const tok = data.metrics.totalTokens ?? 0;
        kpiTokens.textContent = `${formatNumber(tok)} tok / ${formatUsd(data.metrics.llmCostUsd)}`;
    } else {
        kpiLatency.textContent = "—";
        kpiTokens.textContent = "—";
    }

    if (data.anomalyDetected) {
        anomalyBadge.textContent = "Anomaly Detected";
        anomalyBadge.className = "badge badge-amber";
    } else if (isCompleted) {
        anomalyBadge.textContent = "Nominal";
        anomalyBadge.className = "badge badge-emerald";
    } else {
        anomalyBadge.textContent = data.metrics?.lastErrorType || "Blocked / Failed";
        anomalyBadge.className = "badge badge-rose";
    }

    reportSummary.textContent = data.summary || "No summary produced.";

    keyFindings.innerHTML = "";
    (data.keyFindings || []).forEach((finding) => {
        const li = document.createElement("li");
        li.textContent = finding;
        keyFindings.appendChild(li);
    });

    sqlPreview.textContent = data.executedSql || "-- No SQL executed (blocked or failed prior to execution)";
    traceRunId.textContent = data.runId ? `runId: ${data.runId}` : "";

    renderDataPreview(data.dataPreview || []);
}

function renderDataPreview(rows) {
    previewCount.textContent = `${rows.length} row(s)`;
    if (!rows.length) {
        tableWrapper.innerHTML = `<div class="empty-muted" style="padding:12px;">No rows returned.</div>`;
        return;
    }

    const columns = Array.from(
        rows.reduce((set, row) => {
            Object.keys(row).forEach((k) => set.add(k));
            return set;
        }, new Set())
    );

    const thead = `<thead><tr>${columns.map((c) => `<th>${escapeHtml(c)}</th>`).join("")}</tr></thead>`;
    const tbody = `<tbody>${rows
        .map(
            (row) =>
                `<tr>${columns
                    .map((c) => {
                        const val = row[c];
                        return `<td>${val === null || val === undefined ? '<span class="mono-muted">NULL</span>' : escapeHtml(val)}</td>`;
                    })
                    .join("")}</tr>`
        )
        .join("")}</tbody>`;

    tableWrapper.innerHTML = `<table class="data-table">${thead}${tbody}</table>`;
}

async function loadTrace(runId) {
    traceTimeline.innerHTML = `<div class="empty-muted">Loading trace...</div>`;
    try {
        const res = await fetch(`/api/v1/runs/${runId}/trace`);
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const trace = await res.json();
        renderTraceSteps(trace.steps || []);
    } catch (err) {
        traceTimeline.innerHTML = `<div class="empty-muted">Could not load trace: ${escapeHtml(err.message)}</div>`;
    }
}

function renderTraceSteps(steps) {
    if (!steps.length) {
        traceTimeline.innerHTML = `<div class="empty-muted">No steps recorded.</div>`;
        return;
    }

    traceTimeline.innerHTML = steps
        .map((step) => {
            let cls = "step-card";
            if (step.phase === "REPAIRING") cls += " step-repair";
            else if (step.errorType || step.phase === "FAILED") cls += " step-error";
            else if (step.phase === "COMPLETED") cls += " step-success";

            const errorHtml = step.errorType
                ? `<div class="step-error-msg">[${escapeHtml(step.errorType)}] ${escapeHtml(step.errorMessage)}</div>`
                : "";
            const sqlHtml = step.generatedSql
                ? `<div class="step-sql">${escapeHtml(step.generatedSql)}</div>`
                : "";

            return `
                <div class="${cls}">
                    <div class="step-header">
                        <span class="step-phase">Attempt ${step.attemptNumber} &bull; ${escapeHtml(step.phase)}</span>
                        <span class="step-meta">${step.latencyMs} ms</span>
                    </div>
                    ${errorHtml}
                    ${sqlHtml}
                </div>
            `;
        })
        .join("");
}

async function inspectRunFromHistory(runId) {
    activeRunId = runId;
    emptyState.classList.add("hidden");
    resultsContainer.classList.remove("hidden");
    try {
        const res = await fetch(`/api/v1/runs/${runId}/trace`);
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const trace = await res.json();

        questionInput.value = trace.question || "";
        const isCompleted = trace.status === "COMPLETED";
        kpiStatus.textContent = trace.status;
        kpiStatus.className = "badge " + (isCompleted ? "badge-emerald" : "badge-rose");
        kpiSelfCorrected.classList.toggle("hidden", !trace.selfCorrected);
        kpiAttempts.textContent = `${trace.attemptCount} attempt(s)`;
        kpiCost.textContent = trace.estimatedCost !== null ? formatNumber(trace.estimatedCost) : "—";
        kpiLatency.textContent = `${trace.totalLatencyMs} ms`;
        kpiTokens.textContent = `${formatNumber(trace.totalTokens ?? 0)} tok / ${formatUsd(trace.llmCostUsd)}`;

        anomalyBadge.textContent = isCompleted ? "Historical Trace" : "Blocked / Failed";
        anomalyBadge.className = "badge " + (isCompleted ? "badge-sky" : "badge-rose");
        reportSummary.textContent = trace.summary || "No summary.";
        keyFindings.innerHTML = "";
        sqlPreview.textContent = trace.finalSql || "-- No SQL executed";
        traceRunId.textContent = `runId: ${trace.runId}`;

        renderTraceSteps(trace.steps || []);
        previewCount.textContent = "Historical trace";
        tableWrapper.innerHTML = `<div class="empty-muted" style="padding:12px;">Row data is returned on live execution; re-run this question above to inspect live rows.</div>`;
        highlightActiveHistory();
    } catch (err) {
        alert("Failed to load run trace: " + err.message);
    }
}

async function loadRecentRuns() {
    try {
        const res = await fetch("/api/v1/runs");
        if (!res.ok) throw new Error(`HTTP ${res.status}`);
        const runs = await res.json();
        if (!runs.length) {
            historyList.innerHTML = `<div class="empty-muted">No runs recorded yet.</div>`;
            return;
        }
        historyList.innerHTML = "";
        runs.forEach((run) => {
            const btn = document.createElement("button");
            btn.type = "button";
            btn.className = "history-item" + (run.runId === activeRunId ? " active" : "");
            btn.dataset.runId = run.runId;
            const statusClass = run.status === "COMPLETED" ? "badge-emerald" : "badge-rose";
            const repairedTag = run.selfCorrected ? `<span class="badge badge-amber">Self-Corrected</span>` : "";
            const tokInfo = run.totalTokens ? ` &bull; ${formatNumber(run.totalTokens)} tok` : "";
            btn.innerHTML = `
                <div class="history-item-top">
                    <span class="badge ${statusClass}">${escapeHtml(run.status)}</span>
                    ${repairedTag}
                    <span class="mono-muted">${run.attemptCount}x &bull; ${run.totalLatencyMs}ms${tokInfo}</span>
                </div>
                <div class="history-question">${escapeHtml(run.question)}</div>
            `;
            btn.addEventListener("click", () => inspectRunFromHistory(run.runId));
            historyList.appendChild(btn);
        });
    } catch (err) {
        historyList.innerHTML = `<div class="empty-muted">Run history unavailable (check DB connection).</div>`;
    }
}

function highlightActiveHistory() {
    document.querySelectorAll(".history-item").forEach((el) => {
        el.classList.toggle("active", el.dataset.runId === activeRunId);
    });
}

form.addEventListener("submit", (e) => {
    e.preventDefault();
    const q = questionInput.value.trim();
    if (!q) {
        questionInput.focus();
        return;
    }
    runQuery(q, maxRetriesSelect.value);
});

questionInput.addEventListener("keydown", (e) => {
    if ((e.ctrlKey || e.metaKey) && e.key === "Enter") {
        e.preventDefault();
        form.requestSubmit();
    }
});

document.getElementById("probe-list").addEventListener("click", (e) => {
    const btn = e.target.closest(".probe-btn");
    if (!btn) return;
    questionInput.value = btn.dataset.question;
    runQuery(btn.dataset.question, maxRetriesSelect.value);
});

document.getElementById("btn-refresh-runs").addEventListener("click", loadRecentRuns);

document.getElementById("btn-copy-sql").addEventListener("click", async () => {
    const sql = sqlPreview.textContent;
    if (!sql) return;
    await navigator.clipboard.writeText(sql);
    const btn = document.getElementById("btn-copy-sql");
    btn.textContent = "Copied!";
    setTimeout(() => { btn.textContent = "Copy SQL"; }, 1200);
});

document.getElementById("btn-schema").addEventListener("click", async () => {
    schemaModal.classList.remove("hidden");
    schemaContent.textContent = "Loading schema metadata...";
    try {
        const res = await fetch("/api/v1/schema");
        const data = await res.json();
        schemaContent.textContent = data.schemaPrompt || "Schema unavailable.";
    } catch (err) {
        schemaContent.textContent = "Failed to load schema: " + err.message;
    }
});

document.getElementById("btn-close-schema").addEventListener("click", () => {
    schemaModal.classList.add("hidden");
});
document.getElementById("schema-backdrop").addEventListener("click", () => {
    schemaModal.classList.add("hidden");
});

async function loadHealth() {
    try {
        const res = await fetch("/api/v1/health");
        const data = await res.json();
        const isUp = res.ok && data.status === "UP";
        healthPill.className = "pill " + (isUp ? "pill-emerald" : "pill-rose");
        healthDot.className = "dot " + (isUp ? "dot-emerald" : "dot-rose");
        healthText.textContent = isUp
            ? `Service UP (${formatUptime(data.uptimeSeconds)})`
            : `Degraded (RO:${data.targetDb} RW:${data.auditDb})`;
    } catch {
        healthPill.className = "pill pill-rose";
        healthDot.className = "dot dot-rose";
        healthText.textContent = "Service DOWN";
    }
}

async function loadUsageSummary() {
    try {
        const res = await fetch("/api/v1/metrics/usage");
        if (!res.ok) return null;
        const u = await res.json();
        btnUsage.textContent = `Tokens: ${formatNumber(u.totalTokens)} | Est: ${formatUsd(u.totalLlmCostUsd)}`;
        return u;
    } catch {
        return null;
    }
}

btnUsage.addEventListener("click", async () => {
    usageModal.classList.remove("hidden");
    usageModalBody.innerHTML = `<div class="empty-muted">Loading telemetry...</div>`;
    const u = await loadUsageSummary();
    if (!u) {
        usageModalBody.innerHTML = `<div class="empty-muted">Unable to fetch usage summary.</div>`;
        return;
    }
    const cards = [
        ["Total Runs", `${formatNumber(u.totalRuns)} (${u.completedRuns} ok / ${u.failedRuns} fail)`],
        ["Last 24h Runs", formatNumber(u.last24hRuns)],
        ["Self-Corrected Runs", formatNumber(u.selfCorrectedRuns)],
        ["Total Input Tokens", formatNumber(u.totalInputTokens)],
        ["Total Output Tokens", formatNumber(u.totalOutputTokens)],
        ["Total Tokens (24h)", `${formatNumber(u.totalTokens)} (${formatNumber(u.last24hTokens)} 24h)`],
        ["Est. Total Cost", formatUsd(u.totalLlmCostUsd)],
        ["Est. 24h Cost", formatUsd(u.last24hCostUsd)],
        ["Avg Latency", `${Math.round(u.avgLatencyMs || 0)} ms`]
    ];
    usageModalBody.innerHTML = cards
        .map(([label, val]) => `
            <div class="kpi-card">
                <div class="kpi-label">${escapeHtml(label)}</div>
                <div class="kpi-value">${escapeHtml(val)}</div>
            </div>
        `)
        .join("");
});

document.getElementById("btn-close-usage").addEventListener("click", () => {
    usageModal.classList.add("hidden");
});
document.getElementById("usage-backdrop").addEventListener("click", () => {
    usageModal.classList.add("hidden");
});

loadHealth();
loadUsageSummary();
loadRecentRuns();
setInterval(loadHealth, 30000);

import { escapeHtml } from "./chat.js";

export function renderDiagnostics(container, records, bridge = null, onClearAll = () => {}, overview = {}) {
  const all = Array.isArray(records) ? records.slice(0, 250) : [];
  let tab = "overview";
  let query = "";
  let severity = "ALL";
  let page = 0;
  const pageSize = 40;
  container.innerHTML = `
    <section class="diag-overview" aria-label="Diagnostics overview">
      <div class="diag-header"><span class="diag-count">Application diagnostics</span>
        <button id="diag-export" class="mini-btn">Export</button>
        <button id="diag-copy-all" class="mini-btn">Copy All</button></div>
      <div class="diag-summary"></div>
    </section>
    <section class="diag-health" aria-label="Application health"></section>
    <nav class="diag-tabs" aria-label="Diagnostic sections">
      <button data-tab="overview">Overview</button><button data-tab="ERROR">Errors</button><button data-tab="WARNING">Warnings</button>
      <button data-tab="PERFORMANCE">Performance</button><button data-tab="EVENT">Timeline</button>
    </nav>
    <div class="diag-controls"><input id="diag-search" type="search" placeholder="Search diagnostics" />
      <select id="diag-severity"><option>ALL</option><option>CRITICAL</option><option>VERY_SLOW</option><option>SLOW</option><option>WARNING</option><option>ERROR</option><option>INFO</option><option>UNKNOWN</option></select>
      <button id="diag-clear-selected" class="mini-btn danger">Clear selected</button>
      <button id="diag-clear-all" class="mini-btn danger">Clear all</button></div>
    <div id="diag-list"></div><button id="diag-load-more" class="mini-btn hidden">Load more</button>`;

  const summary = container.querySelector(".diag-summary");
  const counts = { errors: all.filter(r => r.category === "ERROR").length,
    warnings: all.filter(r => r.category === "WARNING").length,
    performance: all.filter(r => r.category === "PERFORMANCE").length,
    critical: all.filter(r => r.severity === "CRITICAL").length,
    events: all.filter(r => r.category === "EVENT").length };
  summary.innerHTML = [
    ["Errors", counts.errors], ["Warnings", counts.warnings], ["Performance records", counts.performance],
    ["Critical latency", counts.critical], ["Timeline events", counts.events]
  ].map(([label, count]) => `<div class="diag-stat"><strong>${count}</strong><span>${label}</span></div>`).join("");
  const health = container.querySelector(".diag-health");
  const sections = [
    ["Application Overview", overview.application], ["System Health", overview.runtime],
    ["Voice", overview.voice], ["Accessibility", overview.accessibility],
    ["AI Providers", overview.providers], ["Memory and Database", overview.memory],
    ["WebView and Bridge", overview.webView], ["Network", overview.network],
    ["Update History", overview.updateHistory]
  ].filter(([, value]) => value !== undefined);
  health.innerHTML = `<p>Performance bands: normal ≤ 2s, slow &gt; 2s, very slow &gt; 10s, critical &gt; 30s. CPU, build time, token usage, and unmeasured health checks are shown as UNKNOWN/NOT TESTED.</p><details><summary>Application health details</summary>${sections.map(([title, value]) =>
    `<details class="diag-health-section"><summary>${escapeHtml(title)}</summary><pre>${escapeHtml(typeof value === "string" ? value : JSON.stringify(value, null, 2))}</pre></details>`).join("")}</details>`;

  const list = container.querySelector("#diag-list");
  const render = () => {
    const filtered = all.filter(r => (tab === "overview" || r.category === tab) &&
      (severity === "ALL" || r.severity === severity) &&
      `${r.type || ""} ${r.message || ""} ${r.source || ""} ${r.taskId || ""} ${r.metadata || ""} ${r.stackTrace || ""}`.toLowerCase().includes(query));
    const visible = filtered.slice(0, (page + 1) * pageSize);
    list.innerHTML = visible.length ? "" : `<div class="diag-empty">No matching records.</div>`;
    visible.forEach(rec => {
      const card = document.createElement("article");
      card.className = `diag-card diag-${String(rec.severity || "unknown").toLowerCase()}`;
      card.innerHTML = `<div class="diag-top"><label><input class="diag-select" type="checkbox" value="${escapeHtml(rec.id || "")}" />
        <span class="diag-type">${escapeHtml(rec.category || "ERROR")} · ${escapeHtml(rec.severity || "UNKNOWN")} · ${escapeHtml(rec.type || "Record")}</span></label>
        <span class="diag-time">${escapeHtml(rec.formattedTime || "")}</span><button class="diag-copy-btn mini-btn">Copy</button></div>
        <div class="diag-msg">${escapeHtml(rec.message || "")}</div>
        ${rec.source ? `<div class="diag-src">Source: ${escapeHtml(rec.source)}</div>` : ""}
        ${rec.taskId ? `<div class="diag-src">Task: ${escapeHtml(rec.taskId)}</div>` : ""}
        ${rec.lineNumber ? `<div class="diag-src">Line: ${escapeHtml(String(rec.lineNumber))}</div>` : ""}
        ${rec.recoveryAction ? `<div class="diag-src">Recovery: ${escapeHtml(rec.recoveryAction)} (${rec.recoverySucceeded === true ? "succeeded" : rec.recoverySucceeded === false ? "failed" : "not recorded"})</div>` : ""}
        ${rec.details ? `<div class="diag-details">${escapeHtml(rec.details)}</div>` : ""}
        ${rec.metadata && rec.metadata !== "{}" ? `<details><summary>Metadata</summary><pre>${escapeHtml(rec.metadata)}</pre></details>` : ""}
        ${rec.stackTrace ? `<details class="diag-trace"><summary>Stack trace</summary><pre>${escapeHtml(rec.stackTrace)}</pre></details>` : ""}`;
      card.querySelector(".diag-copy-btn").onclick = () => copyText(JSON.stringify(rec, null, 2));
      list.appendChild(card);
    });
    const loadMore = container.querySelector("#diag-load-more");
    loadMore.classList.toggle("hidden", visible.length >= filtered.length);
  };
  container.querySelectorAll(".diag-tabs button").forEach(btn => btn.onclick = () => {
    tab = btn.dataset.tab; page = 0; container.querySelectorAll(".diag-tabs button").forEach(b => b.classList.toggle("active", b === btn)); render();
  });
  container.querySelector("#diag-search").oninput = e => { query = e.target.value.trim().toLowerCase(); page = 0; render(); };
  container.querySelector("#diag-severity").onchange = e => { severity = e.target.value; page = 0; render(); };
  container.querySelector("#diag-load-more").onclick = () => { page++; render(); };
  container.querySelector("#diag-copy-all").onclick = () => copyText(JSON.stringify(all, null, 2));
  container.querySelector("#diag-export").onclick = () => {
    const blob = new Blob([JSON.stringify({ exportedAt: new Date().toISOString(), overview, records: all }, null, 2)], { type: "application/json" });
    const link = document.createElement("a"); link.href = URL.createObjectURL(blob); link.download = `syna-diagnostics-${Date.now()}.json`; link.click(); URL.revokeObjectURL(link.href);
  };
  container.querySelector("#diag-clear-selected").onclick = () => {
    const ids = [...container.querySelectorAll(".diag-select:checked")].map(el => el.value).filter(Boolean);
    if (!ids.length) return showToast("Select records first");
    if (!bridge) return showToast("Clear unavailable");
    const result = JSON.parse(bridge.clearDiagnosticRecords(JSON.stringify(ids)));
    if (result.ok) { showToast(`Cleared ${result.cleared} records`); onClearAll(); }
  };
  container.querySelector("#diag-clear-all").onclick = () => onClearAll(true);
  render();
}

async function copyText(text) {
  try { await navigator.clipboard.writeText(text); showToast("Copied"); }
  catch (_) { showToast("Copy failed"); }
}

function showToast(msg) {
  const toast = document.createElement("div");
  toast.className = "diag-toast";
  toast.textContent = msg;
  document.body.appendChild(toast);
  setTimeout(() => toast.classList.add("show"), 10);
  setTimeout(() => {
    toast.classList.remove("show");
    setTimeout(() => toast.remove(), 300);
  }, 2000);
}

import { escapeHtml } from "./chat.js";

const stamp = value => value ? new Date(Number(value)).toLocaleString() : "Not recorded";
const textOf = value => typeof value === "string" ? value : JSON.stringify(value ?? {}, null, 2);
const metadataOf = value => { try { return typeof value === "string" ? JSON.parse(value || "{}") : (value || {}); } catch (_) { return {}; } };
const incidentKey = record => record.correlationId ? `request:${record.correlationId}` : `record:${record.id}`;
function incidentsOf(records) {
  const groups = new Map();
  for (const record of records) {
    const key = incidentKey(record);
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(record);
  }
  return [...groups.values()].map(items => ({ records: items, root: items.find(r => r.category === "ERROR") || items[0] }))
    .sort((a, b) => Number(b.root.lastOccurrence || b.root.timestamp) - Number(a.root.lastOccurrence || a.root.timestamp));
}

export function renderDiagnostics(container, records, bridge = null, onClearAll = () => {}, overview = {}) {
  const all = Array.isArray(records) ? records : [];
  let tab = "overview";
  let query = "";
  let severity = "ALL", component = "ALL", category = "ALL", fromDate = "", toDate = "";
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
      <select id="diag-severity"><option value="ALL">All severity</option><option>CRITICAL</option><option>VERY_SLOW</option><option>SLOW</option><option>WARNING</option><option>ERROR</option><option>INFO</option><option>UNKNOWN</option></select>
      <select id="diag-component"><option value="ALL">All components</option></select>
      <select id="diag-category"><option value="ALL">All categories</option></select>
      <input id="diag-from" type="date" aria-label="From date"/><input id="diag-to" type="date" aria-label="To date"/>
      <button id="diag-clear-selected" class="mini-btn danger">Clear selected</button>
      <button id="diag-clear-all" class="mini-btn danger">Clear all</button></div>
    <div id="diag-list"></div><button id="diag-load-more" class="mini-btn hidden">Load more</button>
    <section id="diag-detail" class="diag-detail hidden" aria-label="Incident details"></section>`;

  const summary = container.querySelector(".diag-summary");
  const errors = all.filter(r => r.category === "ERROR");
  const counts = { errors: errors.length,
    warnings: all.filter(r => r.category === "WARNING").length,
    performance: all.filter(r => r.category === "PERFORMANCE").length,
    critical: all.filter(r => r.category !== "PERFORMANCE" && r.severity === "CRITICAL").length,
    criticalLatency: all.filter(r => r.category === "PERFORMANCE" && r.severity === "CRITICAL").length,
    events: all.filter(r => r.category === "EVENT").length };
  summary.innerHTML = [
    ["Errors", counts.errors], ["Warnings", counts.warnings], ["Critical incidents", counts.critical], ["Critical latency", counts.criticalLatency],
    ["Slowest request", overview.providers?.metrics?.requestCount ? `${Math.round((overview.providers.metrics.slowestProviderOperationMs || 0) / 1000)}s` : "Unknown"], ["Timeline events", counts.events]
  ].map(([label, count]) => `<div class="diag-stat"><strong>${count}</strong><span>${label}</span></div>`).join("");
  const health = container.querySelector(".diag-health");
  const accessState = overview.accessibility?.enabled === true && overview.accessibility?.connected === true
    ? "CONNECTED" : overview.accessibility?.enabled === false ? "DISABLED" : "UNKNOWN";
  const healthCards = [
    ["Application", counts.critical ? "CRITICAL" : counts.errors ? "ATTENTION" : "NO RECORDED ERRORS"],
    ["Network", overview.network || "UNKNOWN"],
    ["AI provider", overview.providers?.health || "UNKNOWN"],
    ["Voice", overview.voice?.lastState || "UNKNOWN"],
    ["Accessibility", accessState],
    ["Database", overview.memory?.readHealth || "UNKNOWN"],
    ["WebView bridge", overview.webView?.bridge || "UNKNOWN"]
  ];
  const cardsMarkup = `<div class="diag-health-cards">${healthCards.map(([name, status]) =>
    `<div class="diag-health-card"><span>${escapeHtml(name)}</span><strong>${escapeHtml(String(status))}</strong></div>`).join("")}</div>`;
  const sections = [
    ["Application Overview", overview.application], ["System Health", overview.runtime],
    ["Voice", overview.voice], ["Accessibility", overview.accessibility],
    ["AI Providers", overview.providers], ["Memory and Database", overview.memory],
    ["WebView and Bridge", overview.webView], ["Network", overview.network],
    ["Update History", overview.updateHistory]
  ].filter(([, value]) => value !== undefined);
  health.innerHTML = `${cardsMarkup}<div class="diag-health-grid">${sections.map(([title, value]) =>
    `<details class="diag-health-section"><summary>${escapeHtml(title)}</summary><pre>${escapeHtml(textOf(value))}</pre></details>`).join("")}</div>
    <p class="diag-policy">Latency bands: Normal ≤ 2s · Slow &gt; 2s · Very Slow &gt; 10s · Critical &gt; 30s</p>`;

  const list = container.querySelector("#diag-list");
  const render = () => {
    const filtered = all.filter(r => (tab === "overview" || r.category === tab) &&
      (severity === "ALL" || r.severity === severity) &&
      (component === "ALL" || (r.component || r.source) === component) &&
      (category === "ALL" || r.category === category) &&
      (!fromDate || Number(r.timestamp) >= new Date(`${fromDate}T00:00:00`).getTime()) &&
      (!toDate || Number(r.timestamp) <= new Date(`${toDate}T23:59:59`).getTime()) &&
      `${r.type || ""} ${r.message || ""} ${r.source || ""} ${r.taskId || ""} ${r.metadata || ""} ${r.stackTrace || ""}`.toLowerCase().includes(query));
    const selected = tab === "ERROR" || tab === "WARNING" || tab === "overview"
      ? incidentsOf(filtered.filter(r => r.category === "ERROR" || r.category === "WARNING")).map(group => {
        const id = group.root.correlationId;
        if (!id) return group;
        return { ...group, records: all.filter(r => r.correlationId === id) };
      })
      : filtered.map(record => ({ root: record, records: [record] }));
    const visible = selected.slice(0, (page + 1) * pageSize);
    list.innerHTML = visible.length ? "" : `<div class="diag-empty">No matching records.</div>`;
    visible.forEach(({ root: rec, records: related }) => {
      const card = document.createElement("article");
      card.className = `diag-card diag-${String(rec.severity || "unknown").toLowerCase()}`;
      const isPerf = rec.category === "PERFORMANCE";
      const perf = metadataOf(rec.metadata);
      card.innerHTML = `<div class="diag-card-head"><div class="diag-badges"><span class="diag-badge">${escapeHtml(rec.severity || "UNKNOWN")}</span><span class="diag-badge">${escapeHtml(rec.category || "UNKNOWN")}</span></div><time>${escapeHtml(rec.formattedTime || stamp(rec.timestamp))}</time></div>
        <button class="diag-open"><strong>${escapeHtml(isPerf ? `${perf.provider || "Provider"} · ${perf.model || "model unknown"}` : (rec.type || "Incident"))}</strong><span>${escapeHtml(rec.message || "")}</span>${isPerf ? `<small>${escapeHtml(String(perf.totalMs ?? "UNKNOWN"))} ms total · ${escapeHtml(String(perf.retries ?? 0))} retries · ${escapeHtml(String(rec.outcome || "UNKNOWN"))}</small>` : ""}</button>
        <div class="diag-card-foot"><span>${escapeHtml(rec.component || rec.source || "Unknown component")} · ${related.length} related record${related.length === 1 ? "" : "s"}</span><label><input class="diag-select" type="checkbox" value="${escapeHtml(JSON.stringify(related.map(item => item.id).filter(Boolean)))}"/> Select</label></div>`;
      card.querySelector(".diag-open").onclick = () => showDetail(related);
      list.appendChild(card);
    });
    const loadMore = container.querySelector("#diag-load-more");
    loadMore.classList.toggle("hidden", visible.length >= selected.length);
  };
  container.querySelectorAll(".diag-tabs button").forEach(btn => btn.onclick = () => {
    tab = btn.dataset.tab; page = 0; container.querySelectorAll(".diag-tabs button").forEach(b => b.classList.toggle("active", b === btn)); render();
  });
  container.querySelector("#diag-search").oninput = e => { query = e.target.value.trim().toLowerCase(); page = 0; render(); };
  container.querySelector("#diag-severity").onchange = e => { severity = e.target.value; page = 0; render(); };
  const distinct = key => [...new Set(all.map(r => r[key] || (key === "component" ? r.source : "")).filter(Boolean))].sort();
  for (const [id, values, set] of [["diag-component", distinct("component"), v => component = v], ["diag-category", distinct("category"), v => category = v]]) {
    const select = container.querySelector(`#${id}`);
    values.forEach(value => select.add(new Option(value, value)));
    select.onchange = e => { set(e.target.value); page = 0; render(); };
  }
  container.querySelector("#diag-from").onchange = e => { fromDate = e.target.value; page = 0; render(); };
  container.querySelector("#diag-to").onchange = e => { toDate = e.target.value; page = 0; render(); };
  container.querySelector("#diag-load-more").onclick = () => { page++; render(); };
  container.querySelector("#diag-copy-all").onclick = () => copyText(JSON.stringify(all, null, 2), bridge);
  container.querySelector("#diag-export").onclick = () => {
    const blob = new Blob([JSON.stringify({ exportedAt: new Date().toISOString(), overview, records: all }, null, 2)], { type: "application/json" });
    const link = document.createElement("a"); link.href = URL.createObjectURL(blob); link.download = `syna-diagnostics-${Date.now()}.json`; link.click(); URL.revokeObjectURL(link.href);
  };
  container.querySelector("#diag-clear-selected").onclick = () => {
    const ids = [...new Set([...container.querySelectorAll(".diag-select:checked")].flatMap(el => {
      try { return JSON.parse(el.value); } catch (_) { return [el.value]; }
    }).filter(Boolean))];
    if (!ids.length) return showToast("Select records first");
    if (!bridge) return showToast("Clear unavailable");
    const result = JSON.parse(bridge.clearDiagnosticRecords(JSON.stringify(ids)));
    if (result.ok) { showToast(`Cleared ${result.cleared} records`); onClearAll(); }
  };
  container.querySelector("#diag-clear-all").onclick = () => onClearAll(true);

  function showDetail(related) {
    const rec = related.find(r => r.category === "ERROR") || related[0];
    const detail = container.querySelector("#diag-detail");
    const report = related.map(r => JSON.stringify(r, null, 2)).join("\n\n--- related diagnostic record ---\n\n");
    const meta = metadataOf(rec.metadata);
    const recorded = key => {
      const value = meta[key];
      if (value === undefined || value === null || value === "" || (typeof value === "number" && !Number.isFinite(value))) return "Not recorded";
      return typeof value === "string" ? value : JSON.stringify(value);
    };
    const evidenceText = `${rec.message || ""} ${rec.details || ""} ${rec.stackTrace || ""}`;
    let causeText = "No cause was recorded and the available evidence is insufficient to infer one.";
    if (meta.errorCategory || meta.errorKind) {
      causeText = `Recorded failure category: ${recorded("errorCategory") !== "Not recorded" ? recorded("errorCategory") : recorded("errorKind")}.`;
    } else if (/UnknownHostException|DNS_FAILURE|Unable to resolve host/i.test(evidenceText)) {
      causeText = "Recorded evidence indicates DNS name resolution failed before an HTTP response was received.";
    } else if (rec.outcome) {
      causeText = `Recorded outcome: ${rec.outcome}. No separate root cause was recorded.`;
    }
    const structuredFields = [
      ["Component", recorded("component") !== "Not recorded" ? recorded("component") : (rec.component || rec.source || "Not recorded")],
      ["Operation", recorded("operation")],
      ["Provider", recorded("provider")],
      ["Model", recorded("model")],
      ["Error category", recorded("errorCategory") !== "Not recorded" ? recorded("errorCategory") : recorded("errorKind")],
      ["HTTP status", recorded("httpStatus")],
      ["Retry state", recorded("retryState")],
      ["Reported retry after (s)", recorded("retryAfterSeconds")],
      ["Recovery action", recorded("recoveryAction") !== "Not recorded" ? recorded("recoveryAction") : (rec.recoveryAction || "Not recorded")],
      ["Result", recorded("result") !== "Not recorded" ? recorded("result") : (rec.outcome || "Not recorded")],
      ["Recorded timestamp", recorded("timestamp") !== "Not recorded" ? stamp(meta.timestamp) : stamp(rec.timestamp)],
      ["Session ID", rec.sessionId || recorded("sessionId")]
    ];
    detail.innerHTML = `<header><button class="mini-btn" data-close>← Back</button><h3>${escapeHtml(rec.type || "Incident")}</h3></header>
      <div class="diag-detail-badges"><span>${escapeHtml(rec.severity || "UNKNOWN")}</span><span>${escapeHtml(rec.category || "UNKNOWN")}</span><span>${related.length} related records</span></div>
      <p><b>Component:</b> ${escapeHtml(rec.component || rec.source || "Unknown")}<br/><b>When:</b> ${escapeHtml(stamp(rec.timestamp))}<br/><b>Task:</b> ${escapeHtml(rec.taskId || "Not recorded")}<br/><b>Session:</b> ${escapeHtml(rec.sessionId || "Not recorded")}</p>
      <h4>Message</h4><pre>${escapeHtml(rec.message || "")}</pre>
      <h4>Recorded evidence and cause</h4><p>${escapeHtml(causeText)}</p>
      <h4>Structured fields</h4><pre>${escapeHtml(structuredFields.map(([label, value]) => `${label}: ${value}`).join("\n"))}</pre>
      <h4>Details</h4><pre>${escapeHtml(rec.details || "Not recorded")}</pre><h4>Metadata</h4><pre>${escapeHtml(textOf(rec.metadata || "{}"))}</pre>
      <h4>Stack trace</h4><pre>${escapeHtml(rec.stackTrace || "Not recorded")}</pre>
      <p><b>Source:</b> ${escapeHtml(rec.source || "Not recorded")} ${rec.lineNumber ? `:${escapeHtml(String(rec.lineNumber))}` : ""}<br/><b>Recovery:</b> ${escapeHtml(rec.recoveryAction || "Not recorded")} (${rec.recoverySucceeded === true ? "succeeded" : rec.recoverySucceeded === false ? "failed" : "not recorded"})<br/><b>Occurrences:</b> ${Number(rec.occurrenceCount || related.length)} · First ${escapeHtml(stamp(rec.firstOccurrence))} · Latest ${escapeHtml(stamp(rec.lastOccurrence || rec.timestamp))}</p>
      <div class="diag-copy-actions"><button data-copy="message">Copy message</button><button data-copy="trace">Copy stack trace</button><button data-copy="report">Copy incident report</button></div>
      <h4>Related evidence</h4>${related.map(r => `<article class="diag-related"><b>${escapeHtml(r.component || r.source || "Unknown")}</b> · ${escapeHtml(stamp(r.timestamp))}<p>${escapeHtml(r.message || "")}</p></article>`).join("")}`;
    detail.classList.remove("hidden");
    detail.querySelector("[data-close]").onclick = () => detail.classList.add("hidden");
    detail.querySelector('[data-copy="message"]').onclick = () => copyText(rec.message || "", bridge);
    detail.querySelector('[data-copy="trace"]').onclick = () => copyText(rec.stackTrace || "", bridge);
    detail.querySelector('[data-copy="report"]').onclick = () => copyText(report, bridge);
  }
  render();
}

async function copyText(text, bridge = null) {
  try {
    if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(text);
    else if (bridge && JSON.parse(bridge.copyDiagnosticText(text)).ok) { showToast("Copied"); return; }
    else throw new Error("Clipboard unavailable");
    showToast("Copied");
  } catch (_) {
    try {
      if (bridge && JSON.parse(bridge.copyDiagnosticText(text)).ok) { showToast("Copied"); return; }
    } catch (_) {}
    showToast("Copy failed");
  }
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

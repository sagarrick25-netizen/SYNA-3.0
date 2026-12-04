import { escapeHtml } from "./chat.js";

export function renderDiagnostics(container, records) {
  container.innerHTML = "";
  if (!records || records.length === 0) {
    container.innerHTML = `<div class="diag-empty">No errors recorded. System healthy.</div>`;
    return;
  }
  
  // Copy All button
  const header = document.createElement("div");
  header.className = "diag-header";
  header.innerHTML = `
    <span class="diag-count">${records.length} error${records.length !== 1 ? "s" : ""}</span>
    <button id="diag-copy-all" class="mini-btn" title="Copy all diagnostics">Copy All</button>
  `;
  container.appendChild(header);
  
  header.querySelector("#diag-copy-all").onclick = async () => {
    const fullText = records.map(r => 
      `[${r.formattedTime || ""}] ${r.type}: ${r.message}\nSource: ${r.source || "N/A"}\n${r.stackTrace ? `Stack Trace:\n${r.stackTrace}` : ""}`
    ).join("\n\n---\n\n");
    try {
      await navigator.clipboard.writeText(fullText);
      showToast("All diagnostics copied");
    } catch (e) {
      showToast("Copy failed");
    }
  };
  
  records.forEach((rec) => {
    const occurrenceCount = rec.occurrenceCount || 1;
    const isDuplicate = occurrenceCount > 1;
    const firstTime = rec.firstOccurrence
      ? new Date(rec.firstOccurrence).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
      : "";
    const lastTime = rec.lastOccurrence
      ? new Date(rec.lastOccurrence).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
      : "";

    const card = document.createElement("div");
    card.className = `diag-card${isDuplicate ? " diag-duplicate" : ""}`;
    card.innerHTML = `
      <div class="diag-top">
        <span class="diag-type">${escapeHtml(rec.type)}</span>
        <span class="diag-time">${escapeHtml(rec.formattedTime || "")}</span>
        <button class="diag-copy-btn mini-btn" title="Copy this error">Copy</button>
      </div>
      <div class="diag-msg">${escapeHtml(rec.message)}</div>
      ${rec.source ? `<div class="diag-src">Source: ${escapeHtml(rec.source)}</div>` : ""}
      ${isDuplicate ? `
        <div class="diag-dup-info">
          <span class="diag-dup-count">Occurrences: ${escapeHtml(occurrenceCount.toString())}</span>
          ${firstTime ? `<span class="diag-dup-first">First: ${escapeHtml(firstTime)}</span>` : ""}
          ${lastTime ? `<span class="diag-dup-last">Last: ${escapeHtml(lastTime)}</span>` : ""}
        </div>
      ` : ""}
      ${rec.details ? `<div class="diag-details">${escapeHtml(rec.details)}</div>` : ""}
      ${rec.stackTrace ? `<details class="diag-trace"><summary>Stack Trace</summary><pre>${escapeHtml(rec.stackTrace)}</pre></details>` : ""}
    `;
    
    const copyBtn = card.querySelector(".diag-copy-btn");
    copyBtn.onclick = async () => {
      const text = `[${rec.formattedTime || ""}] ${rec.type}: ${rec.message}\nSource: ${rec.source || "N/A"}\n${rec.details ? `Details: ${rec.details}\n` : ""}${rec.stackTrace ? `Stack Trace:\n${rec.stackTrace}` : ""}`;
      try {
        await navigator.clipboard.writeText(text);
        copyBtn.textContent = "Copied";
        setTimeout(() => { copyBtn.textContent = "Copy"; }, 1200);
      } catch (e) {
        copyBtn.textContent = "Failed";
        setTimeout(() => { copyBtn.textContent = "Copy"; }, 1200);
      }
    };
    
    container.appendChild(card);
  });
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

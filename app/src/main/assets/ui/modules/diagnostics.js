import { escapeHtml } from "./chat.js";

export function renderDiagnostics(container, records) {
  container.innerHTML = "";
  if (!records || records.length === 0) {
    container.innerHTML = `<div class="diag-empty">No errors recorded. System healthy.</div>`;
    return;
  }
  records.forEach((rec) => {
    const card = document.createElement("div");
    card.className = "diag-card";
    card.innerHTML = `
      <div class="diag-top">
        <span class="diag-type">${escapeHtml(rec.type)}</span>
        <span class="diag-time">${escapeHtml(rec.formattedTime || "")}</span>
      </div>
      <div class="diag-msg">${escapeHtml(rec.message)}</div>
      ${rec.source ? `<div class="diag-src">Source: ${escapeHtml(rec.source)}</div>` : ""}
      ${rec.stackTrace ? `<details class="diag-trace"><summary>Stack Trace</summary><pre>${escapeHtml(rec.stackTrace)}</pre></details>` : ""}
    `;
    container.appendChild(card);
  });
}

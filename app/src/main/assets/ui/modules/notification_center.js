import { escapeHtml } from "./chat.js";

export function renderNotificationCenter(container, summary, onOpenAccessSettings, onClear) {
  if (!summary) {
    container.innerHTML = `<div class="diag-empty">Notification intelligence unavailable.</div>`;
    return;
  }
  if (!summary.permissionGranted) {
    container.innerHTML = `
      <div class="control-box">
        <div>
          <div class="control-title">Notification Access Required</div>
          <div class="control-sub">Grant Notification Listener access so SYNA can group and summarize alerts locally.</div>
        </div>
        <button id="grant-notif-btn" class="mini-btn">Enable</button>
      </div>
    `;
    container.querySelector("#grant-notif-btn").onclick = onOpenAccessSettings;
    return;
  }

  const groups = summary.groups || [];
  let html = `
    <div class="mem-actions">
      <span class="pill">Active: ${summary.totalActive || 0}</span>
      <span class="pill accent">Important: ${summary.importantCount || 0}</span>
      <button id="clear-notif-btn" class="mini-btn danger">Clear</button>
    </div>
  `;

  if (groups.length === 0) {
    html += `<div class="diag-empty">No active notifications captured.</div>`;
  } else {
    html += groups.map((g) => `
      <div class="mem-item">
        <strong>${escapeHtml(g.appName)}</strong>
        <span class="control-sub"> · ${g.count} alerts (${g.importantCount} important)</span>
      </div>
    `).join("");
  }

  container.innerHTML = html;
  const clr = container.querySelector("#clear-notif-btn");
  if (clr) clr.onclick = onClear;
}

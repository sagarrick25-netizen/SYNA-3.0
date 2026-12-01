import { escapeHtml } from "./chat.js";

export function renderDeviceDashboard(container, snapshot) {
  if (!snapshot) {
    container.innerHTML = `<div class="diag-empty">Device intelligence unavailable.</div>`;
    return;
  }
  const bat = snapshot.battery || {};
  const sto = snapshot.storage || {};
  const net = snapshot.network || {};

  container.innerHTML = `
    <div class="intel-grid">
      <div class="intel-card">
        <div class="intel-label">Battery</div>
        <div class="intel-value">${bat.percent ?? "--"}%</div>
        <div class="intel-sub">${bat.charging ? `Charging (${escapeHtml(bat.chargingSource || "AC")})` : "Discharging"} · ${bat.temperatureC ?? "--"}°C</div>
      </div>
      <div class="intel-card">
        <div class="intel-label">Storage</div>
        <div class="intel-value">${sto.usedPercent ?? "--"}%</div>
        <div class="intel-sub">${sto.availableGb ?? "--"} GB free of ${sto.totalGb ?? "--"} GB</div>
      </div>
      <div class="intel-card">
        <div class="intel-label">Network</div>
        <div class="intel-value">${escapeHtml(net.connectionType || "Offline")}</div>
        <div class="intel-sub">${net.internetValidated ? "Internet Validated" : (net.connected ? "Connected (Unvalidated)" : "No Internet")}</div>
      </div>
      <div class="intel-card">
        <div class="intel-label">Control &amp; Access</div>
        <div class="intel-value">${snapshot.accessibilityEnabled ? "Active" : "Limited"}</div>
        <div class="intel-sub">Notifications: ${snapshot.notificationAccessGranted ? "Granted" : "Not Granted"}</div>
      </div>
    </div>
  `;
}

import { renderDeviceDashboard } from "./device_dashboard.js";
import { renderNotificationCenter } from "./notification_center.js";
import { renderDiagnostics } from "./diagnostics.js";
import { escapeHtml } from "./chat.js";

const SECTIONS = [
  { id: "general", title: "1. General" },
  { id: "provider-config", title: "2. Provider Configuration" },
  { id: "voice", title: "3. Voice & Speech" },
  { id: "language", title: "4. Language" },
  { id: "sound", title: "5. Sound & Vibration" },
  { id: "notifications", title: "6. Notifications" },
  { id: "device", title: "7. Device Intelligence" },
  { id: "routines", title: "8. Personal Routines" },
  { id: "memory", title: "9. Memory Management" },
  { id: "safety", title: "10. Data Safety" },
  { id: "privacy", title: "11. Privacy Controls" },
  { id: "diagnostics", title: "12. Diagnostics" },
  { id: "about", title: "13. About SYNA" },
  { id: "reset", title: "14. Reset Application" }
];

export class SettingsController {
  constructor(bridge, onSettingsSaved, onResetApp) {
    this.bridge = bridge;
    this.onSettingsSaved = onSettingsSaved;
    this.onResetApp = onResetApp;
    this.activeSection = null;
  }

  open(initialSection = null) {
    this.modal = document.getElementById("settings-modal");
    this.navEl = document.getElementById("settings-nav");
    this.detailEl = document.getElementById("settings-detail");
    this.backBtn = document.getElementById("settings-back-btn");
    this.titleEl = document.getElementById("settings-title");

    this.settings = JSON.parse(this.bridge.getSettings());
    this.privacy = JSON.parse(this.bridge.getPrivacySettings());

    this.backBtn.onclick = () => this.showNav();
    if (initialSection) {
      this.showSection(initialSection);
    } else {
      this.showNav();
    }
    this.modal.classList.remove("hidden");
  }

  close() {
    if (this.modal) this.modal.classList.add("hidden");
  }

  showNav() {
    this.activeSection = null;
    this.titleEl.textContent = "SYNA 3.1 Settings";
    this.backBtn.classList.add("hidden");
    this.detailEl.classList.add("hidden");
    this.navEl.classList.remove("hidden");

    this.navEl.innerHTML = SECTIONS.map((s) => `
      <button class="settings-nav-item" data-sec="${s.id}">
        <span>${s.title}</span>
        <span class="chevron">›</span>
      </button>
    `).join("");

    this.navEl.querySelectorAll(".settings-nav-item").forEach((btn) => {
      btn.onclick = () => this.showSection(btn.dataset.sec);
    });
  }

  showSection(id) {
    this.activeSection = id;
    const meta = SECTIONS.find((s) => s.id === id) || SECTIONS[0];
    this.titleEl.textContent = meta.title;
    this.backBtn.classList.remove("hidden");
    this.navEl.classList.add("hidden");
    this.detailEl.classList.remove("hidden");

    const s = this.settings;
    const p = this.privacy;

    switch (id) {
      case "general":
        this.detailEl.innerHTML = `
          <label>Your Name</label>
          <input id="s-name" type="text" value="${escapeHtml(s.userName || "")}" />
          <label>Assistant Behavior Mode</label>
          <select id="s-behavior">
            <option value="inform" ${s.behaviorMode === "inform" ? "selected" : ""}>Inform Only</option>
            <option value="recommend" ${s.behaviorMode === "recommend" ? "selected" : ""}>Recommend</option>
            <option value="act_with_approval" ${s.behaviorMode === "act_with_approval" ? "selected" : ""}>Act With Approval</option>
          </select>
          <div class="control-box">
            <div>
              <div class="control-title">Accessibility Control</div>
              <div class="control-sub" id="s-acc-sub">Checking...</div>
            </div>
            <button id="s-acc-btn" class="mini-btn">Open</button>
          </div>
          <button id="s-save-btn" class="primary-btn">Save General</button>
        `;
        const sys = JSON.parse(this.bridge.getSystemStatus());
        this.detailEl.querySelector("#s-acc-sub").textContent = sys.accessibilityEnabled ? "Enabled" : "Disabled";
        this.detailEl.querySelector("#s-acc-btn").onclick = () => this.bridge.openAccessibilitySettings();
        this.detailEl.querySelector("#s-save-btn").onclick = () => this.savePatch({
          userName: this.detailEl.querySelector("#s-name").value.trim(),
          behaviorMode: this.detailEl.querySelector("#s-behavior").value
        });
        break;

      case "provider-config":
        this.renderProviderConfig();
        break;

      case "voice":
        this.detailEl.innerHTML = `
          <label>Speech &amp; TTS Locale</label>
          <select id="s-vlang">
            <option value="hi-IN" ${s.voiceLanguage === "hi-IN" ? "selected" : ""}>Hindi / Hinglish (hi-IN)</option>
            <option value="en-IN" ${s.voiceLanguage === "en-IN" ? "selected" : ""}>English India (en-IN)</option>
            <option value="en-US" ${s.voiceLanguage === "en-US" ? "selected" : ""}>English US (en-US)</option>
          </select>
          <label class="checkbox-row">
            <input id="s-autospeak" type="checkbox" ${s.autoSpeak ? "checked" : ""} />
            <span>Speak replies aloud automatically</span>
          </label>
          <div class="control-box">
            <div>
              <div class="control-title">Wake Word ("Hey SYNA")</div>
              <div class="control-sub">Wake detection currently requires a licensed on-device keyword model. Until one is installed, the microphone button remains available and no background microphone is used.</div>
            </div>
            <label class="checkbox-row" style="margin-top:8px">
              <input id="s-wakeword" type="checkbox" ${s.wakeWordEnabled ? "checked" : ""} />
              <span>Enable "Hey SYNA" wake word detection</span>
            </label>
          </div>
          <button id="s-save-btn" class="primary-btn">Save Voice Settings</button>
        `;
        this.detailEl.querySelector("#s-save-btn").onclick = () => this.savePatch({
          voiceLanguage: this.detailEl.querySelector("#s-vlang").value,
          autoSpeak: this.detailEl.querySelector("#s-autospeak").checked,
          wakeWordEnabled: this.detailEl.querySelector("#s-wakeword").checked
        });
        break;

      case "language":
        this.detailEl.innerHTML = `
          <label>Preferred Conversation Language</label>
          <select id="s-preflang">
            <option value="hinglish" ${s.preferredLanguage === "hinglish" ? "selected" : ""}>Hinglish (Natural Mix)</option>
            <option value="hindi" ${s.preferredLanguage === "hindi" ? "selected" : ""}>Hindi</option>
            <option value="english" ${s.preferredLanguage === "english" ? "selected" : ""}>English</option>
          </select>
          <button id="s-save-btn" class="primary-btn">Save Language</button>
        `;
        this.detailEl.querySelector("#s-save-btn").onclick = () => this.savePatch({
          preferredLanguage: this.detailEl.querySelector("#s-preflang").value
        });
        break;

      case "sound":
        this.detailEl.innerHTML = `
          <label class="checkbox-row">
            <input id="s-sound" type="checkbox" ${s.soundEffects ? "checked" : ""} />
            <span>UI Sound Effects</span>
          </label>
          <label class="checkbox-row">
            <input id="s-vib" type="checkbox" ${s.vibrationFeedback ? "checked" : ""} />
            <span>Haptic / Vibration Feedback</span>
          </label>
          <label class="checkbox-row">
            <input id="s-motion" type="checkbox" ${s.reducedMotion ? "checked" : ""} />
            <span>Reduced Motion (Battery Saver UI)</span>
          </label>
          <button id="s-save-btn" class="primary-btn">Save Preferences</button>
        `;
        this.detailEl.querySelector("#s-save-btn").onclick = () => this.savePatch({
          soundEffects: this.detailEl.querySelector("#s-sound").checked,
          vibrationFeedback: this.detailEl.querySelector("#s-vib").checked,
          reducedMotion: this.detailEl.querySelector("#s-motion").checked
        });
        break;

      case "notifications":
        renderNotificationCenter(
          this.detailEl,
          JSON.parse(this.bridge.getNotificationsSummary()),
          () => this.bridge.openNotificationAccessSettings(),
          () => {
            this.bridge.clearNotificationsHistory();
            this.showSection("notifications");
          }
        );
        break;

      case "device":
        renderDeviceDashboard(this.detailEl, JSON.parse(this.bridge.getDeviceIntelligence()));
        break;

      case "routines": {
        const rData = JSON.parse(this.bridge.getRoutines());
        const list = rData.routines || [];
        this.detailEl.innerHTML = `
          <label>Quiet Hours Start (0-23)</label>
          <input id="s-qstart" type="number" min="0" max="23" value="${s.quietHoursStart}" />
          <label>Quiet Hours End (0-23)</label>
          <input id="s-qend" type="number" min="0" max="23" value="${s.quietHoursEnd}" />
          <button id="s-save-quiet" class="primary-btn" style="margin-bottom:14px">Save Quiet Hours</button>
          <div class="section-label">Add Routine</div>
          <input id="r-title" type="text" placeholder="Routine title (e.g. Morning Brief)" />
          <input id="r-time" type="text" placeholder="Time (e.g. 08:00)" />
          <button id="r-add" class="mini-btn" style="margin-bottom:12px">Add Routine</button>
          <div id="r-list">${list.map((r) => `
            <div class="mem-item">
              <div class="mem-head">
                <strong>${escapeHtml(r.time)} · ${escapeHtml(r.title)}</strong>
                <button class="mini-btn danger r-del" data-id="${escapeHtml(r.id)}">Remove</button>
              </div>
            </div>
          `).join("") || `<div class="diag-empty">No routines added yet.</div>`}</div>
        `;
        this.detailEl.querySelector("#s-save-quiet").onclick = () => this.savePatch({
          quietHoursStart: Number(this.detailEl.querySelector("#s-qstart").value),
          quietHoursEnd: Number(this.detailEl.querySelector("#s-qend").value)
        });
        this.detailEl.querySelector("#r-add").onclick = () => {
          const title = this.detailEl.querySelector("#r-title").value.trim();
          const time = this.detailEl.querySelector("#r-time").value.trim();
          if (title && time) {
            this.bridge.addRoutine(title, time, "");
            this.showSection("routines");
          }
        };
        this.detailEl.querySelectorAll(".r-del").forEach((b) => {
          b.onclick = () => {
            this.bridge.removeRoutine(b.dataset.id);
            this.showSection("routines");
          };
        });
        break;
      }

      case "memory": {
        const memoryStorage = JSON.parse(this.bridge.getMemoryStorageStatus());
        const usedMb = (Number(memoryStorage.storageBytes || 0) / (1024 * 1024)).toFixed(2);
        const budgetMb = Math.round(Number(memoryStorage.storageBudgetBytes || 104857600) / (1024 * 1024));
        this.detailEl.innerHTML = `
          <div class="mem-item">
            <strong>Local SQLite Memory</strong>
            <div class="mem-val">${usedMb} MB used of ${budgetMb} MB. Includes the database and SQLite sidecar files. Existing records are preserved when the limit is reached.</div>
            <label>Storage budget (10–512 MB)</label>
            <input id="s-memory-budget" type="number" min="10" max="512" value="${budgetMb}" />
            <button id="s-memory-budget-save" class="mini-btn">Save Storage Budget</button>
          </div>
          <label>Cloud Memory Provider</label>
          <select id="s-mem-prov">
            <option value="local" ${s.memoryProvider === "local" ? "selected" : ""}>Local SQLite Only</option>
            <option value="google_drive" ${s.memoryProvider === "google_drive" ? "selected" : ""}>Google Drive API</option>
            <option value="custom_rest" ${s.memoryProvider === "custom_rest" ? "selected" : ""}>Custom HTTPS Endpoint</option>
          </select>
          <label>Custom HTTPS Endpoint</label>
          <input id="s-mem-ep" type="text" value="${escapeHtml(s.memoryEndpoint || "")}" placeholder="https://api.example.com/memory" />
          <button id="s-save-btn" class="primary-btn">Save Memory Config</button>
        `;
        this.detailEl.querySelector("#s-save-btn").onclick = () => this.savePatch({
          memoryProvider: this.detailEl.querySelector("#s-mem-prov").value,
          memoryEndpoint: this.detailEl.querySelector("#s-mem-ep").value.trim()
        });
        this.detailEl.querySelector("#s-memory-budget-save").onclick = () => {
          const requestedMb = Number(this.detailEl.querySelector("#s-memory-budget").value);
          const result = JSON.parse(this.bridge.setMemoryStorageBudgetMb(requestedMb));
          this.showToast(`Memory budget: ${(Number(result.storageBudgetBytes) / (1024 * 1024)).toFixed(0)} MB`);
        };
        break;
      }

      case "safety":
        this.detailEl.innerHTML = `
          <div class="mem-item">
            <strong>Data Safety Guarantees</strong>
            <div class="mem-val">
              • Legacy keys saved inside the app use Android Keystore (AES-256-GCM). Importing a project .env file stores configured provider keys in encrypted app-private storage; the APK contains only models.json.<br/>
              • Cleartext HTTP is disabled by default.<br/>
              • Notification content stays on-device unless explicitly enabled.<br/>
              • Sensitive actions (Calls, SMS, UI taps) require confirmation.
            </div>
          </div>
        `;
        break;

      case "privacy":
        this.detailEl.innerHTML = `
          <label class="checkbox-row">
            <input id="p-notif" type="checkbox" ${p.allowNotificationContentToAi ? "checked" : ""} />
            <span>Allow notification text in AI summaries</span>
          </label>
          <label class="checkbox-row">
            <input id="p-cloud" type="checkbox" ${p.allowCloudMemorySync ? "checked" : ""} />
            <span>Allow Cloud Memory Sync</span>
          </label>
          <label class="checkbox-row">
            <input id="p-proactive" type="checkbox" ${p.allowProactiveSuggestions ? "checked" : ""} />
            <span>Allow Proactive Intelligence Suggestions</span>
          </label>
          <label class="checkbox-row">
            <input id="p-approval" type="checkbox" ${p.requireSensitiveActionApproval ? "checked" : ""} />
            <span>Require approval for sensitive phone actions</span>
          </label>
          <button id="p-save-btn" class="primary-btn">Save Privacy Controls</button>
        `;
        this.detailEl.querySelector("#p-save-btn").onclick = () => {
          const res = JSON.parse(this.bridge.savePrivacySettings(JSON.stringify({
            allowNotificationContentToAi: this.detailEl.querySelector("#p-notif").checked,
            allowCloudMemorySync: this.detailEl.querySelector("#p-cloud").checked,
            allowProactiveSuggestions: this.detailEl.querySelector("#p-proactive").checked,
            requireSensitiveActionApproval: this.detailEl.querySelector("#p-approval").checked
          })));
          if (res.ok) {
            this.privacy = res.privacy;
            this.showToast("Privacy controls updated");
          }
        };
        break;

      case "diagnostics":
        this.detailEl.innerHTML = `
          <div id="diag-clear-confirm" class="hidden"></div>
          <div id="diag-list"></div>
        `;
        renderDiagnostics(this.detailEl.querySelector("#diag-list"), JSON.parse(this.bridge.getAllDiagnostics()), this.bridge, (confirmAll = false) => {
          const reload = () => this.showSection("diagnostics");
          if (!confirmAll) return reload();
          const confirm = this.detailEl.querySelector("#diag-clear-confirm");
          confirm.classList.remove("hidden");
          confirm.innerHTML = `<div class="mem-item"><strong>Clear all diagnostic records?</strong><div class="mem-val">This removes saved errors, performance records, and timeline events.</div><button id="diag-cancel-clear" class="mini-btn">Cancel</button><button id="diag-confirm-clear" class="mini-btn danger">Clear all</button></div>`;
          confirm.querySelector("#diag-cancel-clear").onclick = () => confirm.classList.add("hidden");
          confirm.querySelector("#diag-confirm-clear").onclick = () => { this.bridge.clearDiagnostics(); reload(); };
        }, JSON.parse(this.bridge.getDiagnosticsOverview()));
        break;

      case "about":
        this.detailEl.innerHTML = `
          <div class="mem-item">
            <strong>SYNA 3.1 Personal AI Assistant</strong>
            <div class="mem-val">
              Version: ${JSON.parse(this.bridge.getUpdateHistory()).version} (code ${JSON.parse(this.bridge.getUpdateHistory()).versionCode})<br/>
              Package: com.syna.assistant<br/>
              Engine: Multi-provider AI Router + Device &amp; Notification Intelligence + Android Keystore Security.
            </div>
          </div>
        `;
        break;

      case "reset":
        this.detailEl.innerHTML = `
          <div class="mem-item">
            <strong>Reset Application</strong>
            <div class="mem-val">Clears all saved settings, encrypted API keys, chat history, memories, and diagnostics.</div>
          </div>
          <button id="do-reset-btn" class="primary-btn" style="background:#f43f5e;color:#fff;margin-top:12px;">Confirm Full Reset</button>
        `;
        this.detailEl.querySelector("#do-reset-btn").onclick = () => {
          const res = JSON.parse(this.bridge.resetApplication());
          if (res.ok) {
            this.close();
            this.onResetApp();
          }
        };
        break;
    }
  }

  /**
   * Render the ENV CONFIGURATION panel from actual native state.
   * Never shows credential values; "Connected" is never claimed without a test.
   */
  renderProviderConfig(statusOverride = null) {
    let status;
    try {
      status = statusOverride || JSON.parse(this.bridge.getProviderConfigStatus());
    } catch (e) {
      status = { locked: false, fileName: "", providers: [] };
    }
    const locked = !!status.locked;
    const fileName = status.fileName || "";
    const providers = status.providers || [];

    const rows = providers.map((p) => {
      let state;
      if (!p.enabled) state = "Disabled";
      else if (p.configured) state = "Configured — Not tested";
      else state = "Not configured";
      return `<div class="control-sub">• ${escapeHtml(p.name || p.id)}: ${escapeHtml(state)}</div>`;
    }).join("") || `<div class="control-sub">No providers defined in models.json.</div>`;

    const importedAt = status.importedAt
      ? new Date(Number(status.importedAt)).toLocaleString()
      : "";
    const headline = locked
      ? `🔒 Configuration Locked`
      : (fileName ? `Unlocked (previous import: ${escapeHtml(fileName)})` : "Not imported");
    const statusLine = locked ? "Imported successfully" : (fileName ? "Imported, currently unlocked" : "No configuration imported");

    this.detailEl.innerHTML = `
      <div class="control-box">
        <div>
          <div class="control-title">ENV CONFIGURATION</div>
          <div class="control-sub">Status: ${escapeHtml(statusLine)}</div>
          ${fileName ? `<div class="control-sub">File: ${escapeHtml(fileName)}</div>` : ""}
          ${importedAt ? `<div class="control-sub">Imported: ${escapeHtml(importedAt)}</div>` : ""}
          <div class="control-sub">${headline}</div>
        </div>
        <span style="font-size:20px;">${locked ? "🔒" : "🔓"}</span>
      </div>
      <div class="section-label">Provider configuration</div>
      ${rows}
      <div class="control-sub">Storage: securely saved in encrypted device storage. Configuration: ${locked ? "locked" : "editable"}.</div>
      <div class="control-sub">Credential values are never shown here. "Connected" is only shown after a real provider test; existing keys mean "Configured — Not tested".</div>
      <div class="mem-actions" style="margin-top:12px;">
        ${locked
          ? `<button id="s-unlock-provider-config" class="mini-btn">Unlock / Change Configuration</button>`
          : `<button id="s-import-provider-config" class="primary-btn" style="flex:1;">Choose .env file</button>`}
        ${fileName ? `<button id="s-remove-provider-config" class="mini-btn danger">Remove Configuration</button>` : ""}
      </div>
      <button id="s-refresh-provider-catalog" class="mini-btn" style="margin-top:8px;">Refresh available model catalog</button>
      <div class="control-sub">Catalog refresh runs in the background for providers with a configured key. Discovery never enables models or changes their role configuration.</div>
    `;

    const importBtn = this.detailEl.querySelector("#s-import-provider-config");
    if (importBtn) importBtn.onclick = () => {
      const result = JSON.parse(this.bridge.requestProviderConfigImport());
      if (!result.ok) this.showToast(result.error || "Could not open the file picker");
      else this.showToast("Select the .env file from device storage");
    };

    const unlockBtn = this.detailEl.querySelector("#s-unlock-provider-config");
    if (unlockBtn) unlockBtn.onclick = () => {
      const ok = (typeof confirm === "function")
        ? confirm("Change provider configuration? Current credentials stay valid until a replacement import succeeds.")
        : true;
      if (!ok) return;
      const res = JSON.parse(this.bridge.unlockProviderConfig());
      if (res.ok) { this.showToast("Configuration unlocked"); this.renderProviderConfig(res.status); }
      else this.showToast(res.error || "Unlock failed");
    };

    const removeBtn = this.detailEl.querySelector("#s-remove-provider-config");
    if (removeBtn) removeBtn.onclick = () => {
      const ok = (typeof confirm === "function")
        ? confirm("Remove all imported provider credentials? This cannot be undone.")
        : true;
      if (!ok) return;
      const res = JSON.parse(this.bridge.removeProviderConfig());
      if (res.ok) { this.showToast("Configuration removed"); this.renderProviderConfig(res.status); }
      else this.showToast(res.error || "Remove failed");
    };

    const refreshBtn = this.detailEl.querySelector("#s-refresh-provider-catalog");
    if (refreshBtn) refreshBtn.onclick = () => {
      const result = JSON.parse(this.bridge.refreshProviderCatalog());
      this.showToast(result.ok ? "Model catalog refresh started" : (result.error || "Catalog refresh could not start"));
    };
  }

  /** Called from the native import callback; re-renders only if the section is visible. */
  applyProviderConfigStatus(status) {
    if (this.activeSection === "provider-config" && this.detailEl) {
      this.renderProviderConfig(status || null);
    }
  }

  savePatch(patch) {
    const res = JSON.parse(this.bridge.saveSettings(JSON.stringify(patch)));
    if (res.ok) {
      this.settings = res.settings;
      this.onSettingsSaved(this.settings);
      this.showToast("Saved!");
    } else {
      this.showToast(res.error || "Save failed");
    }
  }

  showToast(msg) {
    const toast = document.getElementById("settings-toast");
    if (!toast) return;
    toast.textContent = msg;
    toast.classList.remove("hidden");
    setTimeout(() => toast.classList.add("hidden"), 1500);
  }
}

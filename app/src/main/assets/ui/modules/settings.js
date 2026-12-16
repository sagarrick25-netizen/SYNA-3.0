import { renderNotificationCenter } from "./notification_center.js";
import { renderDiagnostics } from "./diagnostics.js";
import { escapeHtml } from "./chat.js";

const SECTIONS = [
  { id: "memory", title: "Memory & Learning" },
  { id: "cloud", title: "Cloud Connections" },
  { id: "provider-config", title: "AI Provider Credentials" },
  { id: "privacy", title: "Privacy & Private Mode" },
  { id: "language", title: "Language" },
  { id: "voice", title: "Voice" },
  { id: "sound", title: "Sound & Vibration" },
  { id: "notifications", title: "Notifications" },
  { id: "general", title: "Profile" },
  { id: "diagnostics", title: "Diagnostics" },
  { id: "about", title: "About" },
  { id: "reset", title: "Reset Application" }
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
    if (!this.modal) return;
    this.modal.classList.add("closing");
    setTimeout(() => { this.modal.classList.add("hidden"); this.modal.classList.remove("closing"); }, 195);
  }

  showNav() {
    this.activeSection = null;
    this.titleEl.textContent = "Settings";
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

      case "memory": {
        const memoryStorage = JSON.parse(this.bridge.getMemoryStorageStatus());
        const usedMb = (Number(memoryStorage.storageBytes || 0) / (1024 * 1024)).toFixed(2);
        const budgetMb = Math.round(Number(memoryStorage.storageBudgetBytes || 104857600) / (1024 * 1024));
        const review = JSON.parse(this.bridge.getLearningReviewQueue());
        const datasets = JSON.parse(this.bridge.getWorkingDatasets());
        const archives = JSON.parse(this.bridge.getMemoryArchiveHistory());
        const cache = JSON.parse(this.bridge.getRetrievalCacheStatus());
        const cacheEntries = JSON.parse(this.bridge.getRetrievalCacheEntries());
        const facts = JSON.parse(this.bridge.getMemories(""));
        const learningStatus = JSON.parse(this.bridge.getLearningEngineStatus());
        const learningHistory = JSON.parse(this.bridge.getLearningHistory());
        const temporaryItems = JSON.parse(this.bridge.getTemporaryMemories());
        this.detailEl.innerHTML = `
          <div class="mem-item"><strong>Learning Engine · ${escapeHtml(learningStatus.state || "unknown")}</strong><div class="mem-val">${escapeHtml(learningStatus.description || "Learning status is unavailable.")}</div><div class="control-sub">${Number(learningStatus.permanentRecords || 0)} permanent records · ${Number(learningStatus.pendingReviewCandidates || 0)} candidates awaiting approval · ${Number(learningStatus.indexedRecords || 0)} indexed records</div></div>
          <div class="mem-item">
            <strong>Permanent Learning Memory</strong>
            <div class="mem-val">${usedMb} MB used of ${budgetMb} MB, including SQLite sidecars and local indexes. Permanent facts are separate from chat deletion. Vector search is rebuildable from source records.</div>
            <label>Storage budget (10–512 MB)</label>
            <input id="s-memory-budget" type="number" min="10" max="512" value="${budgetMb}" />
            <button id="s-memory-budget-save" class="mini-btn">Save Storage Budget</button>
          </div>
          <div class="mem-actions">
            <button id="memory-backup-export" class="primary-btn">Export Complete Backup</button>
            <button id="memory-backup-import" class="mini-btn">Restore Backup</button>
            <button id="dataset-import" class="mini-btn">Import Working Dataset</button>
          </div>
          <label>Search permanent facts</label><input id="managed-memory-search" placeholder="Search saved knowledge" />
          <div id="managed-memory-facts" class="memory-list">${facts.map((f) => `<div class="mem-item"><div class="mem-head"><strong>${escapeHtml(f.category)} · ${escapeHtml(f.key)}</strong><button class="mini-btn edit-fact" data-key="${escapeHtml(f.key)}">Edit</button><button class="mini-btn danger delete-fact" data-key="${escapeHtml(f.key)}">Delete</button></div><div class="mem-val">${escapeHtml(f.value)}</div><div class="control-sub">${escapeHtml(f.sourceType)} · confidence ${Math.round(Number(f.confidence || 0) * 100)}% · ${new Date(Number(f.updatedAt || 0)).toLocaleString()}</div></div>`).join("") || `<div class="diag-empty">No permanent facts saved.</div>`}</div>
          <div class="section-label">Learning review queue (${review.length})</div>
          <div id="learning-review" class="memory-list">${review.map((r) => `<div class="mem-item"><strong>${escapeHtml(r.category)} · ${escapeHtml(r.key)}</strong><div class="mem-val">${escapeHtml(r.value)}</div><div class="control-sub">Candidate only · ${Math.round(Number(r.confidence || 0) * 100)}% confidence · ${new Date(Number(r.createdAt || 0)).toLocaleString()}</div><div class="mem-actions"><button class="mini-btn approve-review" data-id="${escapeHtml(r.stableId)}">Approve</button><button class="mini-btn edit-review" data-id="${escapeHtml(r.stableId)}">Edit &amp; Approve</button><button class="mini-btn danger reject-review" data-id="${escapeHtml(r.stableId)}">Reject</button></div></div>`).join("") || `<div class="diag-empty">No information is waiting for review.</div>`}</div>
          <div class="section-label">Imported working datasets · seven-day archive</div>
          <div class="memory-list">${datasets.map((d) => `<div class="mem-item"><strong>${escapeHtml(d.name)}</strong><div class="mem-val">${escapeHtml(d.status)} · ${d.status === "archived" ? "Archived" : `${Number(d.remainingDays)} day(s) until archive`}</div><div class="control-sub">Saved ${new Date(Number(d.createdAt)).toLocaleString()} · destination ${escapeHtml(d.destination)}${d.remoteId ? ` · verified reference ${escapeHtml(d.remoteId)}` : ""}${d.lastError ? ` · retry: ${escapeHtml(d.lastError)}` : ""}</div></div>`).join("") || `<div class="diag-empty">No imported datasets.</div>`}</div>
          <div class="section-label">Verified archive history</div><div class="memory-list">${archives.map((a) => `<div class="mem-item"><strong>${escapeHtml(a.name)}</strong><div class="mem-val">${a.verified ? "Archived · remote content verified" : "Verification unknown"}</div><div class="control-sub">${new Date(Number(a.archivedAt)).toLocaleString()} · ${escapeHtml(a.destination)} · ${escapeHtml(a.remoteId)}</div>${a.verified && String(a.remoteId).startsWith("drive:") ? `<button class="mini-btn learn-cloud-archive" data-remote="${escapeHtml(a.remoteId)}">Retrieve and review knowledge</button>` : ""}</div>`).join("") || `<div class="diag-empty">No verified archives yet.</div>`}</div>
          <div class="section-label">Temporary remembered items · 30-day default; expiry preserved in backup</div><div class="memory-list">${temporaryItems.map((t) => `<div class="mem-item"><strong>${escapeHtml(t.key)}</strong><div class="mem-val">${escapeHtml(t.value)}</div><div class="control-sub">Expires ${new Date(Number(t.expiresAt)).toLocaleString()}</div><button class="mini-btn danger delete-temp-memory" data-id="${escapeHtml(t.stableId)}">Delete</button></div>`).join("") || `<div class="diag-empty">No active temporary items.</div>`}</div>
          <div class="section-label">Learning history</div><div class="memory-list">${learningHistory.map((h) => `<div class="mem-item"><strong>${escapeHtml(h.sourceType)} · ${escapeHtml(h.status)}</strong><div class="mem-val">${Number(h.candidateCount || 0)} candidate(s) · ${Number(h.skippedCount || 0)} skipped</div><div class="control-sub">${new Date(Number(h.updatedAt || 0)).toLocaleString()} · ${escapeHtml(h.sourceRef || "source reference unavailable")}</div></div>`).join("") || `<div class="diag-empty">No learning operations recorded.</div>`}</div>
          <div class="mem-item"><strong>Retrieval cache</strong><div class="mem-val">${Number(cache.entries || 0)} local item(s). Cache expires after three days and deleting it never removes the source archive. Expired cache is cleared before use.</div></div>
          <div class="memory-list">${cacheEntries.map((c) => `<div class="mem-item"><strong>Source ${escapeHtml(c.sourceDataset || "unspecified")}</strong><div class="mem-val">${Number(c.remainingDays)} day(s) remaining · expires ${new Date(Number(c.expiresAt)).toLocaleString()}</div><div class="control-sub">${Number(c.sizeBytes)} bytes · ${Number(c.accessCount)} access(es)</div></div>`).join("") || `<div class="diag-empty">No active retrieval cache entries.</div>`}</div>
          <div id="backup-export-status"></div>
          <div id="backup-restore-preview" class="hidden"></div>
        `;
        this.detailEl.querySelector("#s-memory-budget-save").onclick = () => {
          const requestedMb = Number(this.detailEl.querySelector("#s-memory-budget").value);
          const result = JSON.parse(this.bridge.setMemoryStorageBudgetMb(requestedMb));
          this.showToast(`Memory budget: ${(Number(result.storageBudgetBytes) / (1024 * 1024)).toFixed(0)} MB`);
        };
        this.detailEl.querySelector("#dataset-import").onclick = () => this.bridge.requestWorkingDatasetImport();
        this.detailEl.querySelectorAll(".learn-cloud-archive").forEach((button) => button.onclick = () => this.bridge.learnVerifiedDriveArchive(button.dataset.remote));
        this.detailEl.querySelectorAll(".delete-temp-memory").forEach((button) => button.onclick = () => { this.bridge.deleteTemporaryMemory(button.dataset.id); this.showSection("memory"); });
        this.detailEl.querySelector("#memory-backup-export").onclick = () => {
          const phrase = window.prompt("Optional backup encryption passphrase. Leave blank for an unencrypted .syna file:") || "";
          this.bridge.requestMemoryBackupExport(phrase);
        };
        this.detailEl.querySelector("#memory-backup-import").onclick = () => {
          const phrase = window.prompt("If the selected backup is encrypted, enter its passphrase. For an unencrypted backup leave this blank:") || "";
          this.bridge.requestMemoryBackupImport(phrase);
        };
        this.detailEl.querySelectorAll(".delete-fact").forEach((button) => button.onclick = () => {
          if (confirm(`Delete permanent memory '${button.dataset.key}'?`)) { this.bridge.deleteMemory(button.dataset.key); this.showSection("memory"); }
        });
        this.detailEl.querySelectorAll(".edit-fact").forEach((button) => button.onclick = () => {
          const fact = facts.find((item) => item.key === button.dataset.key); if (!fact) return;
          const value = prompt("Edit memory value:", fact.value); if (value == null || !value.trim()) return;
          this.bridge.saveMemory(JSON.stringify({ category: fact.category, key: fact.key, value: value.trim(), importance: fact.importance, pinned: fact.pinned, sourceType: "explicit_user", sourceRef: fact.sourceRef, confidence: 1 })); this.showSection("memory");
        });
        this.detailEl.querySelectorAll(".approve-review,.reject-review,.edit-review").forEach((button) => button.onclick = () => {
          const item = review.find((row) => row.stableId === button.dataset.id); if (!item) return;
          let payload = { stableId: item.stableId, action: button.classList.contains("reject-review") ? "reject" : "approve" };
          if (button.classList.contains("edit-review")) {
            const edited = prompt("Review and edit candidate value:", item.value); if (edited == null) return;
            payload = { ...payload, category: item.category, key: item.key, value: edited };
          }
          const result = JSON.parse(this.bridge.reviewMemoryCandidate(JSON.stringify(payload)));
          this.showToast(result.ok ? "Review saved" : (result.error || "Review failed")); this.showSection("memory");
        });
        break;
      }

      case "cloud": {
        const cloud = JSON.parse(this.bridge.getCloudConnectionStatus());
        const accounts = cloud.googleDriveAccounts || [];
        this.detailEl.innerHTML = `<div class="mem-item"><strong>Google Drive — Normal Mode archives</strong><div class="mem-val">Two separately authorized accounts are checked in sequence. Android Google Identity Services handles account authorization and access-token refresh. A working dataset stays local until upload and remote SHA-256 readback are verified. Quota uses the live account storageQuota field plus a 50 MiB safety buffer.</div>${accounts.map((a) => `<div class="control-box"><div><div class="control-title">Account ${a.account}</div><div class="control-sub">${a.connected ? "Authorized" : "Not Connected"}</div></div><button class="mini-btn connect-drive" data-account="${a.account}">${a.connected ? "Reconnect" : "Connect"}</button></div>`).join("")}</div><div class="mem-item"><strong>pCloud — encrypted private archive</strong><div class="mem-val">${cloud.pcloudConnected ? "Authorized" : "Not Connected"}. Private payloads are encrypted locally before upload; no plaintext private record is sent. Upload is shown archived only after remote readback verification.</div><button id="connect-pcloud" class="mini-btn">${cloud.pcloudConnected ? "Reconnect pCloud" : "Connect pCloud"}</button></div><div class="control-sub">Google authorization uses the app package/signing-certificate OAuth client configured in Google Cloud. pCloud client ID: ${cloud.oauthClientIdsConfigured?.pcloud ? "configured" : "not configured"}. OAuth tokens stay in Keystore-backed encrypted storage.</div>`;
        this.detailEl.querySelectorAll(".connect-drive").forEach((button) => button.onclick = () => this.bridge.connectCloudAccount("google_drive", Number(button.dataset.account)));
        this.detailEl.querySelector("#connect-pcloud").onclick = () => this.bridge.connectCloudAccount("pcloud", 1);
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
        const privateStatus = JSON.parse(this.bridge.getPrivateModeStatus());
        this.detailEl.innerHTML = `
          <div class="mem-item">
            <strong>Private Mode · ${privateStatus.active ? "Active on this device" : "Inactive"}</strong>
            <div class="mem-val">Separate encrypted storage. Private conversations expire after 12 hours and are cleared when you return to Normal Mode. Private notes are not sent to an AI provider. This is not a password manager.</div>
            <div class="control-sub">Private archive: ${Number(privateStatus.verifiedRemoteArchives || 0)} verified remote item(s) · ${Number(privateStatus.pendingEncryptedArchives || 0)} encrypted upload(s) pending. Private content is hidden here.</div>
            <button id="private-mode-settings" class="mini-btn">${privateStatus.active ? "Return to Normal Mode" : "Authenticate and open Private Mode"}</button>
          </div>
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
        this.detailEl.querySelector("#private-mode-settings").onclick = () => {
          if (privateStatus.active) {
            this.bridge.leavePrivateMode();
            this.showToast("Private Mode closed and its active chat cleared");
            this.showSection("privacy");
          } else {
            this.bridge.requestPrivateMode();
            this.showToast("Complete your device authentication to continue");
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

  showBackupPreview(payload) {
    if (this.activeSection !== "memory" || !this.detailEl) return;
    const target = this.detailEl.querySelector("#backup-restore-preview");
    if (!target) return;
    target.classList.remove("hidden");
    if (!payload || !payload.ok) {
      target.innerHTML = `<div class="mem-item"><strong>Backup validation failed</strong><div class="mem-val">${escapeHtml(payload?.error || "The file could not be validated.")}</div></div>`;
      return;
    }
    const counts = payload.manifest?.recordCounts || {};
        target.innerHTML = `<div class="mem-item"><strong>Learning system backup verified · ${new Date(Number(payload.manifest.createdAt || Date.now())).toLocaleString()}</strong><div class="mem-val">${Number(counts.facts || 0)} facts · ${Number(counts.messages || 0)} chat records · ${Number(counts.workingDatasets || 0)} datasets · ${Number(counts.learningReview || 0)} review states · ${Number(counts.temporaryMemories || 0)} temporary items · ${Number(counts.learningOperations || 0)} learning checkpoints · ${Number(counts.relationships || 0)} relationships · ${Number(payload.fileSizeBytes || 0).toLocaleString()} bytes. Integrity passed. Credentials, model weights and Private Mode content are excluded.</div><div class="control-sub">App ${escapeHtml(payload.manifest.applicationVersion || "unknown")} · DB schema ${Number(payload.manifest.databaseSchemaVersion || 0)} · learning engine ${Number(payload.manifest.learningEngineVersion || 0)}</div><button id="backup-merge" class="mini-btn">Merge safely</button><button id="backup-replace" class="mini-btn danger">Replace local memory</button></div>`;
    const restore = (replace) => {
      if (replace && !confirm("Replace all local SYNA facts, chat history, review records and working datasets with this backup? This cannot be undone.")) return;
      const result = JSON.parse(this.bridge.confirmRestoreMemoryBackup(replace));
      if (result.ok) { this.showToast(`Restore completed · ${result.factsRestored} facts`); this.showSection("memory"); }
      else this.showToast(result.error || "Restore failed; database transaction was rolled back.");
    };
    target.querySelector("#backup-merge").onclick = () => restore(false);
    target.querySelector("#backup-replace").onclick = () => restore(true);
  }

  showBackupExport(payload) {
    if (this.activeSection === "memory" && this.detailEl) {
      const target = this.detailEl.querySelector("#backup-export-status");
      if (target) target.innerHTML = payload?.ok
        ? `<div class="mem-item"><strong>Learning system backup created · ${new Date(Number(payload.createdAt || Date.now())).toLocaleString()}</strong><div class="mem-val">${Number(payload.facts || 0)} facts · ${Number(payload.messages || 0)} chat records · ${Number(payload.datasets || 0)} datasets · ${Number(payload.learningReview || 0)} review states · ${Number(payload.temporaryMemories || 0)} temporary items · ${Number(payload.learningOperations || 0)} checkpoints · ${Number(payload.relationships || 0)} relationships · ${Number(payload.fileSizeBytes || 0).toLocaleString()} bytes.</div></div>`
        : `<div class="mem-item"><strong>Backup failed</strong><div class="mem-val">${escapeHtml(payload?.error || "Backup export failed")}</div></div>`;
    }
    this.showToast(payload?.ok ? "Complete memory backup exported" : (payload?.error || "Backup export failed"));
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

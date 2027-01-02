import { renderNotificationCenter } from "./notification_center.js";
import { renderDiagnostics } from "./diagnostics.js";
import { escapeHtml } from "./chat.js";

const SECTIONS = [
  { id: "memory", title: "Memory & Learning", icon: "memory" },
  { id: "cloud", title: "Cloud Connections", icon: "cloud" },
  { id: "provider-config", title: "AI Provider Credentials", icon: "key" },
  { id: "privacy", title: "Privacy & Private Mode", icon: "shield" },
  { id: "language", title: "Language", icon: "globe" },
  { id: "voice", title: "Voice", icon: "mic" },
  { id: "sound", title: "Sound & Vibration", icon: "volume" },
  { id: "notifications", title: "Notifications", icon: "bell" },
  { id: "general", title: "Profile", icon: "user" },
  { id: "diagnostics", title: "Diagnostics", icon: "activity" },
  { id: "about", title: "About", icon: "info" },
  { id: "reset", title: "Reset Application", icon: "trash" }
];

const ICON_PATHS = {
  memory: '<path d="M12 4a4 4 0 0 0-4 4v1a3 3 0 0 0 0 6v1a4 4 0 0 0 8 0v-1a3 3 0 0 0 0-6V8a4 4 0 0 0-4-4Z"/><path d="M12 4v16M8 9h4M12 14h4"/>',
  cloud: '<path d="M7 18a4 4 0 0 1-.5-7.97A6 6 0 0 1 18 9.5a4.5 4.5 0 0 1 .5 8.5H7Z"/>',
  key: '<circle cx="8" cy="14" r="3"/><path d="M10.5 12 19 3.5M15.5 7l2.5 2.5M12.5 10l2 2"/>',
  shield: '<path d="M12 3 5 6v5c0 4.5 3 8 7 10 4-2 7-5.5 7-10V6l-7-3Z"/><path d="m9 12 2 2 4-4"/>',
  globe: '<circle cx="12" cy="12" r="9"/><path d="M3 12h18M12 3a14 14 0 0 1 0 18 14 14 0 0 1 0-18Z"/>',
  mic: '<rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3M8 21h8"/>',
  volume: '<path d="M4 9v6h4l5 4V5L8 9H4Z"/><path d="M16 9a4 4 0 0 1 0 6M19 6a8 8 0 0 1 0 12"/>',
  bell: '<path d="M6 16V11a6 6 0 0 1 12 0v5l2 2H4l2-2Z"/><path d="M10 21h4"/>',
  user: '<circle cx="12" cy="8" r="4"/><path d="M4 21a8 8 0 0 1 16 0"/>',
  activity: '<path d="M3 12h4l2.5-7 5 14 2.5-7h4"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v6M12 7.5v.5"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13M10 11v6M14 11v6"/>',
  chevron: '<path d="m9 5 7 7-7 7"/>',
  back: '<path d="m15 5-7 7 7 7"/>',
  close: '<path d="m6 6 12 12M18 6 6 18"/>',
  lock: '<rect x="5" y="10" width="14" height="10" rx="2"/><path d="M8 10V7a4 4 0 0 1 8 0v3"/>',
  unlock: '<rect x="5" y="10" width="14" height="10" rx="2"/><path d="M8 10V7a4 4 0 0 1 7.5-2"/>'
};

function iconSvg(name, extraClass = "") {
  const paths = ICON_PATHS[name] || ICON_PATHS.info;
  return `<svg class="ui-icon ${extraClass}" viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths}</svg>`;
}

export class SettingsController {
  constructor(bridge, onSettingsSaved, onResetApp) {
    this.bridge = bridge;
    this.onSettingsSaved = onSettingsSaved;
    this.onResetApp = onResetApp;
    this.activeSection = null;
    this.cloudAuthPending = null;
    this.cloudAuthFallbackTimer = null;
    this.toastTimer = null;
    this.resetInProgress = false;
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
        <span class="settings-nav-label">${iconSvg(s.icon)}<span>${s.title}</span></span>
        <span class="chevron">${iconSvg("chevron")}</span>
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

        const metaBlock = (rows) => rows.filter(Boolean).map(([label, value]) =>
          `<div><span class="mem-meta-label">${escapeHtml(label)}:</span> ${escapeHtml(String(value))}</div>`).join("");

        const factCard = (f) => {
          const meta = metaBlock([
            ["ID", f.stableId || "—"],
            ["Source", `${f.sourceType || "unknown"}${f.sourceRef ? ` · ${f.sourceRef}` : ""}`],
            ["Confidence", `${Math.round(Number(f.confidence || 0) * 100)}%`],
            ["Verification", f.verificationStatus || "unverified"],
            ["Index", f.indexed ? "indexed" : "not indexed"],
            ["Updated", new Date(Number(f.updatedAt || 0)).toLocaleString()]
          ]);
          return `<div class="mem-item"><div class="mem-head"><strong class="mem-title">${escapeHtml(f.category)} · ${escapeHtml(f.key)}</strong><div class="mem-actions compact"><button class="mini-btn edit-fact" data-key="${escapeHtml(f.key)}">Edit</button><button class="mini-btn danger delete-fact" data-key="${escapeHtml(f.key)}">Delete</button></div></div><div class="mem-val multiline-value">${escapeHtml(f.value)}</div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
        };

        const datasetPolicy = (d) => {
          try { return JSON.parse(d.metadata || "{}"); } catch { return {}; }
        };
        const datasetStatusLabel = (status) => {
          if (status === "archived") return "Archive Verified";
          if (status === "uploading" || status === "pending_archive") return "Uploading";
          if (status === "failed" || status === "retry") return "Upload Failed";
          return String(status || "Unknown").replace(/_/g, " ");
        };
        const datasetStatusClass = (status) => status === "archived" ? "ok" : ((status === "failed" || status === "retry") ? "error" : "warn");
        const datasetHasLocal = (d) => d.hasLocalCopy !== undefined ? Boolean(d.hasLocalCopy) : Number(d.sizeBytes || 0) > 0;
        const datasetSummary = (d) => {
          const hasLocal = datasetHasLocal(d);
          if (d.status === "archived") {
            if (hasLocal && Number(d.localCopyExpiresAt || d.expiresAt || 0) > 0) {
              const days = Number(d.remainingDays || 0);
              return `Archive Verified · Local Copy Expires In ${days > 0 ? `${days} day(s)` : "less than 1 day"}`;
            }
            return "Archive Verified · Local copy deleted · Drive original preserved";
          }
          if (d.status === "failed" || d.status === "retry") return "Upload Failed · Temporary local copy retained for retry · Connect Drive and retry";
          if (d.status === "uploading" || d.status === "pending_archive") return "Uploading to Google Drive · Temporary local copy retained until verified";
          return `${datasetStatusLabel(d.status)} · Temporary local copy retained`;
        };

        this.detailEl.innerHTML = `
          <div class="settings-hero">
            <div class="settings-hero-title">${iconSvg("memory")} Memory &amp; Learning</div>
            <div class="settings-hero-sub">Three separate stores: Permanent Memory (local SQLite), Review Inbox (pending candidates) and Cloud Datasets (Google Drive). Cloud retrieval uses a separate 3-day local cache.</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Permanent Memory</div>
            <div class="mem-item">
              <div class="mem-head"><strong>Local SQLite · ${escapeHtml(learningStatus.state || "unknown")}</strong><span class="status-pill ok">Local</span></div>
              <div class="mem-val">${escapeHtml(learningStatus.description || "Learning status is unavailable.")}</div>
              <div class="control-sub">${usedMb} MB used of ${budgetMb} MB · ${Number(learningStatus.permanentRecords || 0)} permanent records · ${Number(learningStatus.indexedRecords || 0)} indexed. Permanent memories never expire after 7 days and are never deleted by dataset cache cleanup.</div>
              <label>Storage budget (10–512 MB)</label>
              <input id="s-memory-budget" type="number" min="10" max="512" value="${budgetMb}" />
              <button id="s-memory-budget-save" class="mini-btn">Save Storage Budget</button>
            </div>
            <div class="mem-item settings-card">
              <strong>Permanent memory editor</strong>
              <div class="mem-val">Write or edit a long-lived memory in the multiline editor. Saving creates or updates one SQLite record with a stable UUID and re-indexes it for search.</div>
              <label>Category</label><input id="memory-editor-category" type="text" value="user" placeholder="user" />
              <label>Memory key</label><input id="memory-editor-key" type="text" placeholder="unique_key" />
              <label>Memory content</label><textarea id="managed-memory-editor" class="memory-editor" rows="5" placeholder="Write the permanent fact or knowledge to remember..."></textarea>
              <label>Importance (1–10)</label><input id="memory-editor-importance" type="number" min="1" max="10" value="6" />
              <div class="mem-actions">
                <button id="memory-editor-save" class="primary-btn">Save Permanent Memory</button>
                <button id="memory-editor-clear" class="mini-btn">Clear Editor</button>
              </div>
            </div>
            <div class="mem-actions">
              <button id="memory-backup-export" class="primary-btn">Export Complete Backup</button>
              <button id="memory-backup-import" class="mini-btn">Restore Backup</button>
            </div>
            <label>Search Permanent Memory</label>
            <input id="managed-memory-search" placeholder="Search saved knowledge by key, category or content" />
            <div id="managed-memory-facts" class="memory-list">${facts.map(factCard).join("") || `<div class="diag-empty">No permanent facts saved.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Review Inbox · ${review.length} pending</div>
            <div class="mem-val section-note">Candidates never become permanent automatically. Approve, edit and approve, or reject each item.</div>
            <div id="learning-review" class="memory-list">${review.map((r) => {
              const duplicate = r.hasConflict
                ? `<div class="review-alert conflict">Conflict: permanent memory “${escapeHtml(r.key)}” currently stores “${escapeHtml(r.existingValue ?? "")}”. Approving will update and mark this as a user correction.</div>`
                : (r.duplicateType === "same_key_same_value"
                  ? `<div class="review-alert">Duplicate: an identical value already exists for this key. Approving updates its provenance without creating another record.</div>`
                  : (r.duplicateType === "same_value_other_key"
                    ? `<div class="review-alert">Same value already stored under key “${escapeHtml(r.existingValueKey ?? "")}”.</div>`
                    : ""));
              const meta = metaBlock([
                ["ID", r.stableId || "—"],
                ["Source", `${r.sourceType || "unknown"}${r.sourceRef ? ` · ${r.sourceRef}` : ""}`],
                ["Confidence", `${Math.round(Number(r.confidence || 0) * 100)}%`],
                ["Candidate type", r.candidateType || "candidate"],
                ["Created", new Date(Number(r.createdAt || 0)).toLocaleString()]
              ]);
              return `<div class="mem-item"><div class="mem-head"><strong class="mem-title">${escapeHtml(r.category)} · ${escapeHtml(r.key)}</strong><span class="status-pill warn">Pending</span></div>${duplicate}<label>Edit before approval</label><textarea class="review-value" data-id="${escapeHtml(r.stableId)}" rows="3">${escapeHtml(r.value)}</textarea><div class="mem-actions"><button class="mini-btn approve-review" data-id="${escapeHtml(r.stableId)}">Approve / Save Edit</button><button class="mini-btn danger reject-review" data-id="${escapeHtml(r.stableId)}">Reject</button></div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No information is waiting for review.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Cloud Datasets · Google Drive</div>
            <div class="mem-item settings-card">
              <strong>Normal Mode dataset editor</strong>
              <div class="mem-val">Datasets upload to the dedicated SYNA folder in Google Drive immediately on save or import. A temporary local staging copy is kept for 7 days after the upload is verified by SHA-256 readback, then deleted automatically. The Drive original is authoritative. Injection into Permanent Memory is your explicit choice.</div>
              <label>Dataset name</label>
              <input id="dataset-editor-name" type="text" placeholder="e.g. Project notes" />
              <label>Dataset content (multiline)</label>
              <textarea id="dataset-editor-content" class="memory-editor" rows="5" placeholder="Paste dataset text here..."></textarea>
              <label class="checkbox-row">
                <input id="dataset-allow-injection" type="checkbox" checked />
                <span>Inject dataset chunks into Permanent Memory when saved</span>
              </label>
              <div class="mem-actions">
                <button id="dataset-editor-save" class="primary-btn">Save Dataset</button>
                <button id="dataset-import" class="mini-btn">Import File</button>
              </div>
            </div>
            <div class="memory-list">${datasets.map((d) => {
              const meta = datasetPolicy(d);
              const statusLabel = datasetStatusLabel(d.status);
              const statusClass = datasetStatusClass(d.status);
              const isVerified = d.status === "archived";
              const hasLocal = datasetHasLocal(d);
              const localExpiresAt = Number(d.localCopyExpiresAt || (isVerified ? d.expiresAt : 0) || 0);
              const metaRows = metaBlock([
                ["ID", d.id],
                ["SHA-256", d.sha256 || "—"],
                ["Local size", `${Number(d.sizeBytes || 0).toLocaleString()} bytes`],
                ["Saved", new Date(Number(d.createdAt)).toLocaleString()],
                ["Destination", d.destination || "google_drive"],
                ["Drive reference", d.remoteId || "not uploaded yet"],
                ["Upload attempts", Number(d.attempts || 0)],
                ["Verified", d.verifiedAt ? new Date(Number(d.verifiedAt)).toLocaleString() : (isVerified ? "verified" : "not verified yet")],
                ["Local staging copy", isVerified ? (hasLocal ? (localExpiresAt ? `expires ${new Date(localExpiresAt).toLocaleString()}` : "retained 7 days") : "deleted") : "starts 7-day retention after verified upload"],
                ["Last error", d.lastError || "—"]
              ]);
              return `<div class="mem-item"><div class="mem-head"><strong class="mem-title">${escapeHtml(d.name)}</strong><span class="status-pill ${statusClass}">${escapeHtml(statusLabel)}</span></div><div class="mem-val">${escapeHtml(datasetSummary(d))}</div>${d.lastError && (d.status === "failed" || d.status === "retry") ? `<div class="control-sub">${escapeHtml(d.lastError)}</div>` : ""}<div class="mem-actions"><label class="checkbox-row"><input class="dataset-policy-injection" data-id="${escapeHtml(d.id)}" type="checkbox" ${meta.allowInjection !== false ? "checked" : ""}/><span>Inject into permanent memory</span></label><button class="mini-btn update-dataset-policy" data-id="${escapeHtml(d.id)}">Update Policy</button><button class="mini-btn danger delete-local-copy" data-id="${escapeHtml(d.id)}" ${isVerified && hasLocal ? "" : "disabled"}>Delete Local Copy</button></div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${metaRows}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No working datasets yet.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Drive Archive History</div>
            <div class="memory-list">${archives.map((a) => {
              const meta = metaBlock([
                ["Archived ID", a.id || "—"],
                ["Destination", a.destination || "google_drive"],
                ["Drive reference", a.remoteId || "—"],
                ["SHA-256", a.sha256 || "—"],
                ["Archived", new Date(Number(a.archivedAt)).toLocaleString()]
              ]);
              return `<div class="mem-item"><div class="mem-head"><strong class="mem-title">${escapeHtml(a.name)}</strong><span class="status-pill ${a.verified ? "ok" : "warn"}">${a.verified ? "Archive Verified" : "Verification Unknown"}</span></div><div class="mem-val">${a.verified ? "Remote content verified by SHA-256 readback." : "Verification status unknown."}</div>${a.verified && String(a.remoteId).startsWith("drive:") ? `<div class="mem-actions"><button class="mini-btn learn-cloud-archive" data-remote="${escapeHtml(a.remoteId)}">Retrieve from Drive</button></div>` : ""}<details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No verified archives yet.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Temporary Items · 30-day default</div>
            <div class="memory-list">${temporaryItems.map((t) => {
              const meta = metaBlock([
                ["ID", t.stableId || "—"],
                ["Source", t.sourceRef || "—"],
                ["Created", new Date(Number(t.createdAt || 0)).toLocaleString()],
                ["Expires", new Date(Number(t.expiresAt)).toLocaleString()]
              ]);
              return `<div class="mem-item"><strong class="mem-title">${escapeHtml(t.key)}</strong><div class="mem-val multiline-value">${escapeHtml(t.value)}</div><div class="control-sub">Expires ${new Date(Number(t.expiresAt)).toLocaleString()}</div><div class="mem-actions"><button class="mini-btn danger delete-temp-memory" data-id="${escapeHtml(t.stableId)}">Delete</button></div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No active temporary items.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Learning History</div>
            <div class="memory-list">${learningHistory.map((h) => {
              const meta = metaBlock([
                ["Operation ID", h.operationId || "—"],
                ["Source", `${h.sourceType || "unknown"} · ${h.sourceRef || "source reference unavailable"}`],
                ["Detail", h.detailCode || "—"],
                ["Updated", new Date(Number(h.updatedAt || 0)).toLocaleString()]
              ]);
              return `<div class="mem-item"><strong class="mem-title">${escapeHtml(h.sourceType)} · ${escapeHtml(h.status)}</strong><div class="mem-val">${Number(h.candidateCount || 0)} candidate(s) · ${Number(h.skippedCount || 0)} skipped</div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No learning operations recorded.</div>`}</div>
          </div>

          <div class="settings-subsection">
            <div class="section-label">Drive Retrieval Cache · 3 days</div>
            <div class="mem-item"><div class="mem-head"><strong>${Number(cache.entries || 0)} temporary local cache item(s)</strong><span class="status-pill warn">3-day cache</span></div><div class="mem-val">Downloaded Drive archives are cached locally for 3 days after a verified download, then deleted automatically. Deleting this cache never removes the Drive original or Permanent Memory.</div></div>
            <div class="memory-list">${cacheEntries.map((c) => {
              const meta = metaBlock([
                ["Remote reference", c.remoteReference || "—"],
                ["Dataset ID", c.datasetId || "—"],
                ["MIME type", c.mimeType || "—"],
                ["SHA-256", c.sha256 || "—"],
                ["Cached", new Date(Number(c.cachedAt || c.createdAt || 0)).toLocaleString()],
                ["Expires", new Date(Number(c.expiresAt || 0)).toLocaleString()],
                ["Last accessed", new Date(Number(c.lastAccessedAt || 0)).toLocaleString()],
                ["Size", `${Number(c.sizeBytes || 0).toLocaleString()} bytes`],
                ["Access count", Number(c.accessCount || 0)]
              ]);
              return `<div class="mem-item"><div class="mem-head"><strong class="mem-title">${escapeHtml(c.name || c.datasetId || "Drive archive")}</strong><span class="status-pill warn">3-day cache</span></div><div class="mem-val">Temporary local copy · expires in ${Number(c.remainingDays || 0)} day(s) (${new Date(Number(c.expiresAt || 0)).toLocaleString()}).</div><details class="mem-details"><summary>Details</summary><div class="mem-meta">${meta}</div></details></div>`;
            }).join("") || `<div class="diag-empty">No active retrieval cache entries.</div>`}</div>
          </div>
          <div id="backup-export-status"></div>
          <div id="backup-restore-preview" class="hidden"></div>
        `;

        const renderFactList = (filter = "") => {
          const target = this.detailEl.querySelector("#managed-memory-facts");
          if (!target) return;
          const term = filter.trim().toLowerCase();
          const filtered = term
            ? facts.filter((f) => `${f.category || ""} ${f.key || ""} ${f.value || ""} ${f.sourceType || ""} ${f.stableId || ""}`.toLowerCase().includes(term))
            : facts;
          target.innerHTML = filtered.map(factCard).join("") || `<div class="diag-empty">${term ? "No permanent facts match this search." : "No permanent facts saved."}</div>`;
          bindFactButtons(target);
        };
        const bindFactButtons = (scope) => {
          scope.querySelectorAll(".delete-fact").forEach((button) => button.onclick = () => {
            if (confirm(`Delete permanent memory '${button.dataset.key}'?`)) { this.bridge.deleteMemory(button.dataset.key); this.showSection("memory"); }
          });
          scope.querySelectorAll(".edit-fact").forEach((button) => button.onclick = () => {
            const fact = facts.find((item) => item.key === button.dataset.key); if (!fact) return;
            this.detailEl.querySelector("#memory-editor-category").value = fact.category || "user";
            this.detailEl.querySelector("#memory-editor-key").value = fact.key || "";
            this.detailEl.querySelector("#managed-memory-editor").value = fact.value || "";
            this.detailEl.querySelector("#memory-editor-importance").value = Number(fact.importance || 6);
            this.detailEl.querySelector("#managed-memory-editor").focus();
          });
        };

        this.detailEl.querySelector("#s-memory-budget-save").onclick = () => {
          const requestedMb = Number(this.detailEl.querySelector("#s-memory-budget").value);
          const result = JSON.parse(this.bridge.setMemoryStorageBudgetMb(requestedMb));
          this.showToast(`Memory budget: ${(Number(result.storageBudgetBytes) / (1024 * 1024)).toFixed(0)} MB`, "success");
        };
        this.detailEl.querySelector("#managed-memory-search").addEventListener("input", (e) => renderFactList(e.target.value));
        bindFactButtons(this.detailEl);

        this.detailEl.querySelector("#memory-editor-clear").onclick = () => {
          this.detailEl.querySelector("#memory-editor-key").value = "";
          this.detailEl.querySelector("#managed-memory-editor").value = "";
          this.detailEl.querySelector("#memory-editor-category").value = "user";
          this.detailEl.querySelector("#memory-editor-importance").value = 6;
        };
        this.detailEl.querySelector("#memory-editor-save").onclick = () => {
          const key = this.detailEl.querySelector("#memory-editor-key").value.trim();
          const value = this.detailEl.querySelector("#managed-memory-editor").value.trim();
          const category = this.detailEl.querySelector("#memory-editor-category").value.trim() || "user";
          const importance = Number(this.detailEl.querySelector("#memory-editor-importance").value || 6);
          if (!key || !value) { this.showToast("Key and memory content are required", "warning"); return; }
          const editingExisting = facts.some((item) => item.key === key);
          const res = JSON.parse(this.bridge.saveMemory(JSON.stringify({ category, key, value, importance, sourceType: editingExisting ? "explicit_correction" : "explicit_user", sourceRef: "settings_editor", confidence: 1 })));
          this.showToast(res.ok ? "Permanent memory saved" : (res.error || "Memory save failed"), res.ok ? "success" : "error");
          if (res.ok) this.showSection("memory");
        };

        this.detailEl.querySelector("#dataset-editor-save").onclick = () => {
          const name = this.detailEl.querySelector("#dataset-editor-name").value.trim() || "Dataset";
          const content = this.detailEl.querySelector("#dataset-editor-content").value.trim();
          if (!content) { this.showToast("Dataset content is required", "warning"); return; }
          const options = {
            allowInjection: this.detailEl.querySelector("#dataset-allow-injection").checked
          };
          const res = JSON.parse(this.bridge.createTextDataset(name, content, JSON.stringify(options)));
          this.showToast(res.ok ? "Dataset saved · uploading to Google Drive" : (res.error || "Dataset could not be saved"), res.ok ? "success" : "error");
          if (res.ok) this.showSection("memory");
        };
        this.detailEl.querySelector("#dataset-import").onclick = () => {
          const options = {
            allowInjection: this.detailEl.querySelector("#dataset-allow-injection").checked
          };
          this.bridge.setDatasetImportOptions(JSON.stringify(options));
          this.bridge.requestWorkingDatasetImport();
        };
        this.detailEl.querySelectorAll(".update-dataset-policy").forEach((button) => button.onclick = () => {
          const id = button.dataset.id;
          const injection = this.detailEl.querySelector(`.dataset-policy-injection[data-id="${CSS.escape(id)}"]`)?.checked ?? false;
          const res = JSON.parse(this.bridge.updateDatasetPolicy(id, JSON.stringify({ allowInjection: injection })));
          const injected = res.injection && res.injection.permanentRecords != null ? ` · ${Number(res.injection.permanentRecords)} record(s) injected` : (res.injection?.unavailable ? ` · ${res.injection.unavailable}` : "");
          this.showToast(res.ok ? `Dataset policy updated${injected}` : (res.error || "Dataset policy could not be updated"), res.ok ? "success" : "error");
          if (res.ok) this.showSection("memory");
        });
        this.detailEl.querySelectorAll(".delete-local-copy").forEach((button) => button.onclick = () => {
          const id = button.dataset.id;
          if (!confirm("Delete the temporary local copy? The verified Google Drive archive and Permanent Memory are not affected.")) return;
          const res = JSON.parse(this.bridge.deleteWorkingDatasetLocalCopy(id));
          this.showToast(res.ok ? "Local copy deleted · Drive original preserved" : (res.error || "Local copy could not be deleted"), res.ok ? "success" : "error");
          if (res.ok) this.showSection("memory");
        });
        this.detailEl.querySelectorAll(".learn-cloud-archive").forEach((button) => button.onclick = () => {
          const originalLabel = button.textContent;
          button.disabled = true;
          button.textContent = "Retrieving…";
          const res = JSON.parse(this.bridge.learnVerifiedDriveArchive(button.dataset.remote));
          if (!res.ok) {
            button.disabled = false;
            button.textContent = originalLabel;
            this.showToast(res.error || "Drive retrieval could not start", "error");
          } else {
            this.showToast("Retrieving verified archive from Drive…", "info");
          }
        });
        this.detailEl.querySelectorAll(".delete-temp-memory").forEach((button) => button.onclick = () => { this.bridge.deleteTemporaryMemory(button.dataset.id); this.showSection("memory"); });
        this.detailEl.querySelector("#memory-backup-export").onclick = () => {
          const phrase = window.prompt("Optional backup encryption passphrase. Leave blank for an unencrypted .syna file:") || "";
          this.bridge.requestMemoryBackupExport(phrase);
        };
        this.detailEl.querySelector("#memory-backup-import").onclick = () => {
          const phrase = window.prompt("If the selected backup is encrypted, enter its passphrase. For an unencrypted backup leave this blank:") || "";
          this.bridge.requestMemoryBackupImport(phrase);
        };
        this.detailEl.querySelectorAll(".approve-review,.reject-review").forEach((button) => button.onclick = () => {
          const item = review.find((row) => row.stableId === button.dataset.id); if (!item) return;
          const isReject = button.classList.contains("reject-review");
          const payload = { stableId: item.stableId, action: isReject ? "reject" : "approve" };
          if (!isReject) {
            const edited = this.detailEl.querySelector(`.review-value[data-id="${CSS.escape(item.stableId)}"]`)?.value.trim() || "";
            if (!edited) { this.showToast("Candidate value cannot be empty", "warning"); return; }
            if (edited !== item.value && !confirm("Save this edited candidate to Permanent Memory?")) return;
            payload.category = item.category;
            payload.key = item.key;
            payload.value = edited;
          }
          const result = JSON.parse(this.bridge.reviewMemoryCandidate(JSON.stringify(payload)));
          this.showToast(result.ok ? (isReject ? "Candidate rejected" : "Candidate approved and saved") : (result.error || "Review failed"), result.ok ? "success" : "error");
          this.showSection("memory");
        });
        break;
      }

      case "cloud": {
        const cloud = JSON.parse(this.bridge.getCloudConnectionStatus());
        const google = cloud.google || {};
        const accounts = cloud.googleDriveAccounts || [];
        const driveConnected = accounts.filter((a) => a.connected).length;
        const gmailAccounts = google.gmailAccounts || [];
        const youtubeAccounts = google.youtubeAccounts || [];
        const services = google.serviceRegistry?.services || [];
        const oauth = google.oauth || {};
        const pending = this.cloudAuthPending;
        const pendingDrive = (account) => Boolean(pending && pending.provider === "google_drive" && Number(pending.account) === Number(account));
        const pendingPcloud = Boolean(pending && pending.provider === "pcloud");
        const pendingGoogle = (service, account) => Boolean(pending && pending.provider === service && Number(pending.account) === Number(account));
        const pendingMessage = pending?.message || "";
        const scopeCheck = (scopes, required) => (Array.isArray(scopes) ? scopes : []).some((s) => String(s).toLowerCase() === required.toLowerCase());
        const serviceStateLabel = (state) => ({
          connected: "Connected and authorized",
          not_connected: "Not connected · authorization required",
          permission_required: "Connected · extra permission required",
          not_configured: "Not configured · import public Google OAuth settings",
          capability_registered_not_implemented: "Capability registered · operations not implemented yet"
        }[state] || state || "Not available");
        this.detailEl.innerHTML = `
          <div class="settings-hero">
            <div class="settings-hero-title">${iconSvg("cloud")} Cloud Connections</div>
            <div class="settings-hero-sub">Drive, Gmail and other Google services use separate account slots, scopes and tokens. Connecting or disconnecting one service or account never affects another. Tokens stay in Keystore-backed storage and are never displayed.</div>
          </div>
          <div class="settings-subsection">
            <div class="section-label">A. Google Drive · Normal Mode datasets (${driveConnected}/${accounts.length} connected)</div>
            <div class="mem-item settings-card">
              <strong>${iconSvg("cloud")} Dedicated SYNA folder &amp; versioned manifest</strong>
              <div class="mem-val">Datasets upload immediately to the dedicated <code>SYNA</code> folder in the selected account and are recorded in the versioned <code>syna-manifest.json</code>. Each dataset uses a unique UUID; upload is accepted only after remote SHA-256 readback matches, and retries are idempotent by dataset UUID. Quota uses the live account storageQuota field plus a 50 MiB safety buffer. Accounts are tried in order 1 → 2 for rotation when quota or authorization is unavailable.</div>
              <div class="control-sub">Private Mode vault content is never sent to Google Drive. Dataset injection into Permanent Memory is chosen per dataset in Memory &amp; Learning.</div>
            </div>
            ${accounts.map((a) => {
              const waiting = pendingDrive(a.account);
              const status = waiting ? (pendingMessage || "Waiting for Google authorization…") : (a.connected ? "Connected · token stored securely" : "Not connected · authorization required");
              return `<div class="control-box settings-card"><div><div class="control-title">${iconSvg("cloud")} Drive Account ${a.account}</div><div class="control-sub">${escapeHtml(status)}</div></div><button class="mini-btn connect-drive" data-account="${a.account}" ${waiting ? "disabled" : ""}>${waiting ? "Authorizing…" : (a.connected ? "Reconnect" : "Connect")}</button></div>`;
            }).join("")}
            <div class="section-label">pCloud · encrypted Private Mode archive</div>
            <div class="mem-item settings-card">
              <strong>${iconSvg("lock")} Encrypted before upload</strong>
              <div class="mem-val">${escapeHtml(pendingPcloud ? (pendingMessage || "Waiting for pCloud authorization in browser…") : (cloud.pcloudConnected ? "Connected · pCloud archive is available for Private Mode." : "Not connected · Private Mode notes remain in the separate encrypted local retry store until pCloud authorization and verified upload succeed."))} Private payloads are AES-GCM encrypted on this device before upload; no plaintext private record is sent. An item is shown as archived only after remote readback verification.</div>
              <div class="control-sub">pCloud client ID: ${cloud.oauthClientIdsConfigured?.pcloud ? "configured" : "not configured"}. Google Drive authorization uses the app package/signing-certificate OAuth client configured in Google Cloud. Tokens stay in Keystore-backed encrypted storage and are never displayed.</div>
              <div class="mem-actions"><button id="connect-pcloud" class="mini-btn" ${pendingPcloud ? "disabled" : ""}>${pendingPcloud ? "Authorizing…" : (cloud.pcloudConnected ? "Reconnect pCloud" : "Connect pCloud")}</button></div>
            </div>
          </div>
          <div class="settings-subsection">
            <div class="section-label">B. Email Connections · Gmail accounts (independent from Drive)</div>
            <div class="mem-item settings-card">
              <strong>${iconSvg("key")} Separate Gmail OAuth client</strong>
              <div class="mem-val">Gmail uses its own Web OAuth flow through the configured HTTPS broker. The Web client secret stays only on the broker and is never stored in the app or APK. Account A can hold your existing personal Gmail while Account B can be the separate Google account used for Drive/datasets/archives. Each slot has separate tokens and can be disconnected without touching the other slot or Drive.</div>
              <div class="control-sub">Broker: ${oauth.gmailBrokerConfigured ? "configured" : "not configured"}. Web client ID: ${oauth.gmailWebClientIdConfigured ? "configured" : "not configured"}. HTTPS redirect URI: ${oauth.gmailRedirectUriConfigured ? "configured" : "not configured"}. Web client secret on device: ${oauth.gmailWebClientSecretOnDevice ? "present" : "never stored"}.</div>
            </div>
            ${[1, 2].map((slot) => {
              const a = gmailAccounts.find((x) => Number(x.slot) === slot) || { slot, connected: false, email: "", scopes: [] };
              const waiting = pendingGoogle("gmail", slot);
              const scopes = a.scopes || [];
              const broadGmail = scopeCheck(scopes, "https://www.googleapis.com/auth/gmail.modify") || scopeCheck(scopes, "https://mail.google.com/");
              const readOk = a.connected && (scopeCheck(scopes, "https://www.googleapis.com/auth/gmail.readonly") || broadGmail);
              const composeOk = scopeCheck(scopes, "https://www.googleapis.com/auth/gmail.compose") || broadGmail;
              const sendOk = scopeCheck(scopes, "https://www.googleapis.com/auth/gmail.send") || scopeCheck(scopes, "https://mail.google.com/");
              const organizeOk = scopeCheck(scopes, "https://www.googleapis.com/auth/gmail.modify") || scopeCheck(scopes, "https://mail.google.com/");
              const status = waiting ? (pendingMessage || "Waiting for Google authorization…") : (a.connected ? `Connected as ${a.email}` : "Not connected · authorization required");
              const label = slot === 1 ? "Gmail Account A (personal)" : "Gmail Account B (separate Google account)";
              return `<div class="control-box settings-card" data-gmail-slot="${slot}">
                <div>
                  <div class="control-title">${iconSvg("key")} ${escapeHtml(label)}</div>
                  <div class="control-sub">${escapeHtml(status)}</div>
                  <div class="control-sub">Permissions: read ${readOk ? "granted" : "missing"} · compose ${composeOk ? "granted" : "missing"} · send ${sendOk ? "granted" : "not granted"} · organize/trash ${organizeOk ? "granted" : "not granted"}</div>
                </div>
                <div class="mem-actions">
                  <button class="mini-btn connect-gmail" data-slot="${slot}" data-capability="${a.connected ? "send" : "read"}" ${waiting ? "disabled" : ""}>${waiting ? "Authorizing…" : (a.connected ? "Authorize sending" : "Connect Gmail")}</button>
                  ${a.connected ? `<button class="mini-btn connect-gmail" data-slot="${slot}" data-capability="organize" ${waiting ? "disabled" : ""}>Authorize organize</button>` : ""}
                  ${a.connected ? `<button class="mini-btn danger disconnect-gmail" data-slot="${slot}" ${waiting ? "disabled" : ""}>Disconnect</button>` : ""}
                </div>
              </div>`;
            }).join("")}
          </div>
          <div class="settings-subsection">
            <div class="section-label">C. Google Services · implementation &amp; authorization status</div>
            <div class="mem-item settings-card">
              <strong>${iconSvg("cloud")} YouTube account</strong>
              <div class="mem-val">YouTube Data API v3 returns real links and metadata. YouTube Analytics reports require the connected account to own the channel and request the analytics capability below. YouTube Reporting is a separate asynchronous bulk report API.</div>
              ${[1, 2].map((slot) => {
                const a = youtubeAccounts.find((x) => Number(x.slot) === slot) || { slot, connected: false, email: "", scopes: [] };
                const waiting = pendingGoogle("youtube", slot);
                const scopes = a.scopes || [];
                const analyticsOk = scopeCheck(scopes, "https://www.googleapis.com/auth/yt-analytics.readonly");
                const status = waiting ? (pendingMessage || "Waiting for Google authorization…") : (a.connected ? `Connected as ${a.email} · analytics ${analyticsOk ? "granted" : "not granted"}` : "Not connected");
                return `<div class="control-box settings-card"><div><div class="control-title">YouTube Google Account ${slot}</div><div class="control-sub">${escapeHtml(status)}</div></div><div class="mem-actions"><button class="mini-btn connect-youtube" data-slot="${slot}" data-capability="read" ${waiting ? "disabled" : ""}>${a.connected ? "Reconnect" : "Connect"}</button><button class="mini-btn connect-youtube" data-slot="${slot}" data-capability="analytics" ${waiting ? "disabled" : ""}>Authorize Analytics/Reporting</button>${a.connected ? `<button class="mini-btn danger disconnect-youtube" data-slot="${slot}" ${waiting ? "disabled" : ""}>Disconnect</button>` : ""}</div></div>`;
              }).join("")}
            </div>
            ${services.map((svc) => {
              const auth = svc.authorization || {};
              const state = auth.authState || "not_connected";
              const implemented = svc.apiAvailable === true && svc.capabilityOnly !== true;
              const caps = (svc.capabilities || []).join(", ");
              const registeredOnly = (svc.registeredOnlyCapabilities || []).join(", ");
              return `<div class="mem-item settings-card">
                <strong>${escapeHtml(svc.displayName || svc.id)}</strong>
                <div class="mem-val">${escapeHtml(implemented ? "Implemented API surface" : "Capability registration only")} · ${escapeHtml(serviceStateLabel(state))}</div>
                <div class="control-sub">${implemented ? `Capabilities: ${escapeHtml(caps || "none")}. Operations: ${escapeHtml((svc.operations || []).join(", ") || "none")}.` : `Registered capabilities: ${escapeHtml(registeredOnly || "none")}. Operations are not implemented and OAuth scopes are not requested for this service.`}</div>
              </div>`;
            }).join("")}
            ${pending ? `<div class="control-sub">Authorization is waiting for your input. The loading state clears automatically on success, cancellation, error or timeout.</div>` : ""}
          </div>
        `;
        this.detailEl.querySelectorAll(".connect-drive").forEach((button) => button.onclick = () => this.startCloudAuthorization("google_drive", Number(button.dataset.account)));
        const pcloudBtn = this.detailEl.querySelector("#connect-pcloud");
        if (pcloudBtn) pcloudBtn.onclick = () => this.startCloudAuthorization("pcloud", 1);
        this.detailEl.querySelectorAll(".connect-gmail").forEach((button) => button.onclick = () => this.startGoogleAuthorization("gmail", Number(button.dataset.slot), button.dataset.capability));
        this.detailEl.querySelectorAll(".disconnect-gmail").forEach((button) => button.onclick = () => this.disconnectGoogleAccount("gmail", Number(button.dataset.slot)));
        this.detailEl.querySelectorAll(".connect-youtube").forEach((button) => button.onclick = () => this.startGoogleAuthorization("youtube", Number(button.dataset.slot), button.dataset.capability));
        this.detailEl.querySelectorAll(".disconnect-youtube").forEach((button) => button.onclick = () => this.disconnectGoogleAccount("youtube", Number(button.dataset.slot)));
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
            <div class="mem-val">Separate AES-GCM encrypted local storage. Private conversations expire after 12 hours and are cleared when you return to Normal Mode. Ordinary Private Mode messages use your configured external AI provider for normal conversation, so that provider may process them under its own policy; SYNA encrypts local storage and does not send private vault content to Google Drive or Normal Mode memory. Explicit secret-storage requests (for example, storing a password privately) are detected locally and are not sent to an AI provider. This is not a password manager.</div>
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
            <strong>SYNA 3.2 Personal AI Assistant</strong>
            <div class="mem-val">
              Version: ${JSON.parse(this.bridge.getUpdateHistory()).version} (code ${JSON.parse(this.bridge.getUpdateHistory()).versionCode})<br/>
              Package: com.syna.assistant<br/>
              Engine: Multi-provider AI Router + Device &amp; Notification Intelligence + Android Keystore Security.
            </div>
          </div>
        `;
        break;

      case "reset": {
        const renderResetWarning = () => {
          this.detailEl.innerHTML = `
            <div class="mem-item">
              <strong>Reset Application · Step 1 of 3 · Warning</strong>
              <div class="mem-val">This permanently clears all local SYNA data on this device: saved settings, encrypted API keys and cloud tokens, chat history, permanent memories, temporary memories, working dataset local copies, retrieval caches, Private Mode records, and diagnostics.</div>
              <div class="control-sub">Google Drive and pCloud originals are NOT deleted. After reset you must reconnect the same Google account before SYNA can rediscover and retrieve previously uploaded Drive archives.</div>
              <div class="mem-actions">
                <button id="reset-cancel-btn" class="mini-btn">Cancel</button>
                <button id="reset-continue-btn" class="primary-btn" style="background:#f43f5e;color:#fff;">Continue</button>
              </div>
            </div>
          `;
          this.detailEl.querySelector("#reset-cancel-btn").onclick = () => this.showNav();
          this.detailEl.querySelector("#reset-continue-btn").onclick = () => renderResetContinue();
        };

        const renderResetContinue = () => {
          this.detailEl.innerHTML = `
            <div class="mem-item">
              <strong>Confirm Local Reset · Step 2 of 3</strong>
              <div class="mem-val">Are you sure you want to continue? This local reset cannot be undone on this device. Remote cloud archives remain preserved, but local settings and memories cleared here can only be restored from a backup or by reconnecting Google Drive for archived datasets.</div>
              <div class="control-sub">A separate final confirmation with a typed keyword is required next. Nothing has been deleted yet.</div>
              <div class="mem-actions">
                <button id="reset-back-btn" class="mini-btn">Back</button>
                <button id="reset-cancel-btn" class="mini-btn">Cancel</button>
                <button id="reset-continue-btn" class="primary-btn" style="background:#f43f5e;color:#fff;">Continue</button>
              </div>
            </div>
          `;
          this.detailEl.querySelector("#reset-back-btn").onclick = () => renderResetWarning();
          this.detailEl.querySelector("#reset-cancel-btn").onclick = () => this.showNav();
          this.detailEl.querySelector("#reset-continue-btn").onclick = () => renderResetFinal();
        };

        const renderResetFinal = () => {
          this.detailEl.innerHTML = `
            <div class="mem-item">
              <strong>Final Confirmation · Step 3 of 3</strong>
              <div class="mem-val">Type <code>RESET</code> exactly in uppercase to permanently clear local SYNA data on this device. Google Drive and pCloud originals will not be deleted.</div>
              <label for="reset-confirm-input">Confirmation text</label>
              <input id="reset-confirm-input" type="text" autocomplete="off" autocapitalize="characters" spellcheck="false" placeholder="RESET" />
              <div id="reset-error" class="control-sub" role="alert"></div>
              <div class="mem-actions">
                <button id="reset-back-btn" class="mini-btn">Back</button>
                <button id="reset-cancel-btn" class="mini-btn">Cancel</button>
                <button id="reset-execute-btn" class="primary-btn" style="background:#f43f5e;color:#fff;" disabled>Reset This Device</button>
              </div>
            </div>
          `;
          const input = this.detailEl.querySelector("#reset-confirm-input");
          const executeBtn = this.detailEl.querySelector("#reset-execute-btn");
          const errorEl = this.detailEl.querySelector("#reset-error");
          const syncButton = () => {
            executeBtn.disabled = this.resetInProgress || input.disabled || input.value !== "RESET";
          };
          input.oninput = syncButton;
          input.onkeydown = (event) => {
            if (event.key === "Enter" && !executeBtn.disabled) executeBtn.click();
          };
          this.detailEl.querySelector("#reset-back-btn").onclick = () => {
            if (!this.resetInProgress) renderResetContinue();
          };
          this.detailEl.querySelector("#reset-cancel-btn").onclick = () => {
            if (!this.resetInProgress) this.showNav();
          };
          executeBtn.onclick = () => {
            if (this.resetInProgress) return;
            if (input.value !== "RESET") {
              errorEl.textContent = "Type RESET exactly in uppercase to continue.";
              syncButton();
              return;
            }
            this.resetInProgress = true;
            input.disabled = true;
            syncButton();
            let res;
            try {
              res = JSON.parse(this.bridge.resetApplication(input.value));
            } catch (e) {
              res = { ok: false, error: "Reset failed before completion." };
            }
            if (res && res.ok) {
              this.resetInProgress = false;
              this.close();
              this.onResetApp();
            } else {
              this.resetInProgress = false;
              input.disabled = false;
              syncButton();
              errorEl.textContent = (res && res.error) || "Reset could not be completed.";
            }
          };
          syncButton();
        };

        renderResetWarning();
        break;
      }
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
      ? `<span class="status-pill locked">${iconSvg("lock")} Configuration Locked</span>`
      : `<span class="status-pill">${iconSvg("unlock")} ${fileName ? `Unlocked (previous import: ${escapeHtml(fileName)})` : "Not imported"}</span>`;
    const statusLine = locked ? "Imported successfully" : (fileName ? "Imported, currently unlocked" : "No configuration imported");

    this.detailEl.innerHTML = `
      <div class="control-box settings-card">
        <div>
          <div class="control-title">ENV Configuration</div>
          <div class="control-sub">Status: ${escapeHtml(statusLine)}</div>
          ${fileName ? `<div class="control-sub">File: ${escapeHtml(fileName)}</div>` : ""}
          ${importedAt ? `<div class="control-sub">Imported: ${escapeHtml(importedAt)}</div>` : ""}
          <div class="control-sub">${headline}</div>
        </div>
        <span class="provider-lock-icon">${iconSvg(locked ? "lock" : "unlock")}</span>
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

  setCloudAuthPending(pending) {
    if (this.cloudAuthFallbackTimer) {
      clearTimeout(this.cloudAuthFallbackTimer);
      this.cloudAuthFallbackTimer = null;
    }
    this.cloudAuthPending = pending;
    if (pending) {
      // Safety net in case a native callback is never delivered; native also times out.
      this.cloudAuthFallbackTimer = setTimeout(() => {
        if (!this.cloudAuthPending) return;
        this.cloudAuthPending = null;
        this.cloudAuthFallbackTimer = null;
        this.showToast("Authorization timed out before a verified result was received. Please try again.", "warning");
        if (this.activeSection === "cloud") this.showSection("cloud");
      }, 135000);
    }
  }

  startCloudAuthorization(provider, account) {
    if (this.cloudAuthPending) return;
    let result;
    try {
      result = JSON.parse(this.bridge.connectCloudAccount(provider, Number(account)));
    } catch (e) {
      result = { ok: false, error: "Cloud authorization could not start" };
    }
    if (!result.ok) {
      this.showToast(result.error || "Cloud authorization could not start", "error");
      return;
    }
    this.setCloudAuthPending({
      provider,
      account: Number(account),
      message: provider === "google_drive" ? "Waiting for Google authorization…" : "Waiting for pCloud authorization in browser…"
    });
    this.showToast("Authorization started. Complete the sign-in prompt.", "info");
    if (this.activeSection === "cloud") this.showSection("cloud");
  }

  startGoogleAuthorization(service, slot, capability) {
    if (this.cloudAuthPending) return;
    let result;
    try {
      result = JSON.parse(this.bridge.connectGoogleAccount(service, Number(slot), capability || "read"));
    } catch (e) {
      result = { ok: false, error: "Google authorization could not start" };
    }
    if (!result.ok) {
      this.showToast(result.error || "Google authorization could not start", "error");
      return;
    }
    this.setCloudAuthPending({
      provider: service,
      account: Number(slot),
      message: service === "gmail" ? "Waiting for Gmail authorization in browser…" : "Waiting for YouTube authorization in browser…"
    });
    this.showToast("Authorization started. Complete the Google sign-in prompt in the browser.", "info");
    if (this.activeSection === "cloud") this.showSection("cloud");
  }

  disconnectGoogleAccount(service, slot) {
    const label = service === "gmail" ? `Gmail Account ${slot === 1 ? "A" : "B"}` : `YouTube Google Account ${slot}`;
    if (!confirm(`Disconnect ${label}? Only this account and service will be disconnected. Other Google accounts and Drive will keep their authorization.`)) return;
    let result;
    try {
      result = JSON.parse(this.bridge.disconnectGoogleAccount(service, Number(slot)));
    } catch (e) {
      result = { ok: false, error: "Disconnect failed" };
    }
    this.showToast(result.ok ? `${label} disconnected.` : (result.error || "Disconnect failed"), result.ok ? "success" : "error");
    if (this.activeSection === "cloud") this.showSection("cloud");
  }

  handleCloudAuthorization(payload) {
    if (!payload || typeof payload !== "object") return;
    const provider = String(payload.provider || "");
    const account = Number(payload.account || 1);
    if (payload.loading === true || payload.state === "loading") {
      this.setCloudAuthPending({ provider, account, message: payload.message || "Waiting for authorization…" });
      if (this.activeSection === "cloud") this.showSection("cloud");
      return;
    }
    this.setCloudAuthPending(null);
    const ok = payload.ok === true;
    const state = String(payload.state || (ok ? "success" : "error"));
    const severity = payload.severity || (ok ? "success" : ((state === "cancelled" || state === "timeout") ? "warning" : "error"));
    let message = payload.message || payload.error || "";
    if (!message) {
      if (ok) message = provider === "pcloud" ? "pCloud connected and verified." : (provider === "gmail" ? "Gmail connected and verified." : (provider === "youtube" ? "YouTube account connected and verified." : "Google Drive connected and verified."));
      else if (state === "cancelled" || state === "timeout") message = "Cloud authorization was cancelled or timed out.";
      else message = "Cloud authorization failed.";
    }
    this.showToast(message, severity);
    if (this.activeSection === "cloud") this.showSection("cloud");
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

  showToast(msg, severity = "success") {
    const toast = document.getElementById("settings-toast");
    if (!toast) return;
    const tone = ["success", "warning", "error", "info"].includes(severity) ? severity : "success";
    if (this.toastTimer) clearTimeout(this.toastTimer);
    toast.textContent = String(msg);
    toast.classList.remove("hidden", "success", "warning", "error", "info");
    toast.classList.add(tone);
    toast.setAttribute("role", tone === "error" || tone === "warning" ? "alert" : "status");
    const duration = tone === "error" ? 5500 : (tone === "warning" ? 4500 : (tone === "info" ? 3200 : 2600));
    this.toastTimer = setTimeout(() => toast.classList.add("hidden"), duration);
  }
}

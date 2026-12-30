import { ChatController } from "./modules/chat.js";
import { SettingsController } from "./modules/settings.js";
import { OrbController } from "./modules/animations.js";
import { renderMemoryList } from "./modules/memory.js";

const $ = (id) => document.getElementById(id);

let currentSettings = {};
let isListening = false;
let activeVoiceRequestId = "";
let latestRequestId = "";
let inFlightRequestId = "";
let streamRenderTimedRequestId = "";
const cancelledVoiceRequestIds = new Set();
function markVoiceRequestCancelled(id) {
  if (!id) return;
  cancelledVoiceRequestIds.add(id);
  if (cancelledVoiceRequestIds.size > 100) cancelledVoiceRequestIds.delete(cancelledVoiceRequestIds.values().next().value);
}
function setStopVisible(visible) {
  const stop = $("stop-btn");
  if (stop) stop.classList.toggle("hidden", !visible);
}
function cancelCurrentRequest() {
  if (!inFlightRequestId) return;
  setProcessingActive(false);
  markVoiceRequestCancelled(inFlightRequestId);
  SynaBridge.cancelRequest(inFlightRequestId);
  inFlightRequestId = "";
  setStopVisible(false);
}
let wakeWordActive = false;
let chatCtrl = null;
let settingsCtrl = null;
let orbCtrl = null;
let pendingApprovalId = null;
let lastErrorSignature = "";
let lastErrorAt = 0;
let lastUploadedDatasetId = "";
let lastVoiceState = "";

function appendErrorOnce(message) {
  const text = String(message || "").trim();
  if (!text) return;
  const now = Date.now();
  if (text === lastErrorSignature && now - lastErrorAt < 4000) return;
  lastErrorSignature = text;
  lastErrorAt = now;
  chatCtrl.appendMessage("error", text);
}

function init() {
  chatCtrl = new ChatController($("chat-list"));
  orbCtrl = new OrbController($("orb-canvas"), $("orb-fallback"));

  if (typeof SynaBridge === "undefined") {
    chatCtrl.appendMessage("error", "Native bridge unavailable.");
    return;
  }

  currentSettings = JSON.parse(SynaBridge.getSettings());
  orbCtrl.init(Boolean(currentSettings.reducedMotion));
  
  settingsCtrl = new SettingsController(
    SynaBridge,
    (updated) => {
      const prevWakeWord = currentSettings.wakeWordEnabled;
      currentSettings = updated;
      refreshKeyBanner();
      // Handle wake word setting change
      if (updated.wakeWordEnabled && !prevWakeWord) {
        SynaBridge.startWakeWord();
      } else if (!updated.wakeWordEnabled && prevWakeWord) {
        SynaBridge.stopWakeWord();
      }
    },
    () => {
      currentSettings = JSON.parse(SynaBridge.getSettings());
      $("main-view").classList.add("hidden");
      $("onboarding-view").classList.remove("hidden");
    }
  );

  if (!currentSettings.isOnboarded) {
    $("onboarding-view").classList.remove("hidden");
  } else {
    showMainView();
  }

  bindEvents();
}

function showMainView() {
  $("onboarding-view").classList.add("hidden");
  $("main-view").classList.remove("hidden");
  refreshKeyBanner();
  loadHistory();
}

function refreshKeyBanner() {
  const banner = $("key-banner");
  const valid = Boolean(currentSettings.hasConfiguredAiRoute && currentSettings.aiSetupValid !== false);
  if (!valid) {
    const text = $("key-banner-text");
    if (text) {
      text.textContent = currentSettings.aiSetupMessage ||
        "AI setup is incomplete. Configure provider credentials in Settings and enable an exact model ID in models.json.";
    }
    banner.classList.remove("hidden");
  } else {
    banner.classList.add("hidden");
  }
}

function loadHistory() {
  chatCtrl.clear();
  const history = JSON.parse(SynaBridge.getChatHistoryWithTimestamps());
  if (history.length === 0) {
    const name = currentSettings.userName || "Friend";
    chatCtrl.appendMessage(
      "assistant",
      `Namaste ${name}! Main SYNA 3.2 hoon. Aap mujhse baat kar sakte hain ya phone control karne ke liye koi bhi command de sakte hain.`
    );
  } else {
    history.forEach((m) => chatCtrl.appendMessage(m.role, m.content, m.timestamp));
  }
}

function setStatus(text, mode = "idle") {
  $("status-text").textContent = text;
  const dot = $("status-dot");
  dot.classList.remove("busy", "listening");
  if (mode === "busy") dot.classList.add("busy");
  if (mode === "listening") dot.classList.add("listening");
  if (orbCtrl) orbCtrl.setMode(mode);
}

// Pending-response animation lives inside #chat-list in the next assistant
// bubble. A short reveal delay keeps immediate greeting fast-path replies from
// ever flashing the indicator; status/stream callbacks can request an immediate show.
const PROCESSING_REVEAL_DELAY_MS = 180;
function setProcessingActive(active, options = {}) {
  if (!chatCtrl) return;
  if (active) {
    const delayMs = options.immediate ? 0 : PROCESSING_REVEAL_DELAY_MS;
    const requestId = options.requestId || inFlightRequestId || latestRequestId || "";
    chatCtrl.showProcessing(requestId, delayMs);
  } else {
    chatCtrl.clearProcessing();
  }
}

function reportUiRenderTiming(requestId, startedAt) {
  try {
    if (!requestId || typeof performance === "undefined" || typeof SynaBridge === "undefined") return;
    if (typeof SynaBridge.reportUiRenderTiming !== "function") return;
    const elapsed = Math.max(0, performance.now() - startedAt);
    SynaBridge.reportUiRenderTiming(String(requestId), elapsed);
  } catch (_) {
    // Timing diagnostics must never affect rendering.
  }
}

function sendCurrentInput() {
  const input = $("msg-input");
  const text = input.value.trim();
  if (!text) return;
  input.value = "";
  chatCtrl.appendMessage("user", text, Date.now());
  setStatus("Thinking...", "busy");
  cancelCurrentRequest();
  setProcessingActive(true);
  const requestId = SynaBridge.sendMessage(text);
  if (requestId) {
    latestRequestId = inFlightRequestId = requestId;
    setStopVisible(true);
  } else {
    setProcessingActive(false);
    setStatus("Ready", "idle");
  }
}

function openMemoryModal(filter = "") {
  const facts = JSON.parse(SynaBridge.getMemories(filter));
  renderMemoryList($("memory-list"), facts, (key) => {
    SynaBridge.deleteMemory(key);
    openMemoryModal($("mem-search").value.trim());
  });
  $("memory-modal").classList.remove("hidden");
}

function bindEvents() {
  $("start-btn").onclick = () => {
    const name = $("onboard-name").value.trim();
    const res = JSON.parse(SynaBridge.completeOnboarding(name));
    if (!res.ok) {
      $("onboard-name").placeholder = res.error;
      return;
    }
    currentSettings = JSON.parse(SynaBridge.getSettings());
    showMainView();
  };

  $("send-btn").onclick = sendCurrentInput;
  $("stop-btn").onclick = () => {
    cancelCurrentRequest();
    setProcessingActive(false);
    setStatus("Ready", "idle");
  };
  $("msg-input").addEventListener("keydown", (e) => {
    if (e.key === "Enter") sendCurrentInput();
  });
  $("msg-input").addEventListener("focus", () => {
    setTimeout(() => chatCtrl.scrollToBottom(), 180);
  });

  if (window.visualViewport) {
    window.visualViewport.addEventListener("resize", () => {
      chatCtrl.scrollToBottom();
    });
  }

  $("mic-btn").onclick = () => {
    if (activeVoiceRequestId && !isListening) {
      markVoiceRequestCancelled(activeVoiceRequestId);
      SynaBridge.cancelVoiceRequest(activeVoiceRequestId);
      activeVoiceRequestId = "";
    }
    else if (isListening) SynaBridge.stopVoice();
    else SynaBridge.startVoice();
  };

  $("settings-btn").onclick = () => settingsCtrl.open();
  $("close-settings").onclick = () => settingsCtrl.close();
  $("private-mode-btn").onclick = () => {
    const privateActive = document.body.classList.contains("private-mode");
    if (privateActive) SynaBridge.leavePrivateMode();
    else SynaBridge.requestPrivateMode();
  };

  $("memory-btn").onclick = () => openMemoryModal();
  $("close-memory").onclick = () => $("memory-modal").classList.add("hidden");
  $("mem-search").addEventListener("input", (e) => openMemoryModal(e.target.value.trim()));
  $("sync-mem-btn").onclick = () => SynaBridge.syncCloudMemory();
  $("export-mem-btn").onclick = () => {
    const json = SynaBridge.exportMemories();
    if (navigator.clipboard) navigator.clipboard.writeText(json).catch(() => {});
    chatCtrl.appendMessage("assistant", "Memory snapshot copied to clipboard.");
    $("memory-modal").classList.add("hidden");
  };
  $("mem-add-btn").onclick = () => {
    const key = $("mem-add-key").value.trim();
    const val = $("mem-add-val").value.trim();
    if (!key || !val) return;
    SynaBridge.saveMemory(JSON.stringify({ category: "user", key, value: val, importance: 7 }));
    $("mem-add-key").value = "";
    $("mem-add-val").value = "";
    openMemoryModal($("mem-search").value.trim());
  };
  $("clear-chat-btn").onclick = () => {
    SynaBridge.clearChat();
    loadHistory();
    $("memory-modal").classList.add("hidden");
  };

  $("approve-yes-btn").onclick = () => {
    if (pendingApprovalId) SynaBridge.resolveActionApproval(pendingApprovalId, true);
    pendingApprovalId = null;
    $("approval-modal").classList.add("hidden");
  };
  $("approve-no-btn").onclick = () => {
    if (pendingApprovalId) SynaBridge.resolveActionApproval(pendingApprovalId, false);
    pendingApprovalId = null;
    $("approval-modal").classList.add("hidden");
  };
}

// Native -> JS Callbacks
window.onBrainStatus = (payload) => {
  if (payload && typeof payload === "object") {
    if (cancelledVoiceRequestIds.has(payload.requestId)) return;
    if (latestRequestId && payload.requestId !== latestRequestId) return;
    setStatus(payload.status, "busy");
    setProcessingActive(true, { immediate: true, requestId: payload.requestId });
  } else {
    setStatus(payload, "busy");
    setProcessingActive(true, { immediate: true });
  }
};
window.onProviderConfigImported = (payload) => {
  if (!settingsCtrl) return;
  if (payload && payload.ok) {
    settingsCtrl.showToast(`Imported ${payload.credentialSlots || 0} credential slot(s) into encrypted device storage`);
  } else {
    settingsCtrl.showToast((payload && payload.error) || "Provider configuration import failed");
  }
  // Re-render the ENV CONFIGURATION panel from actual native state
  // (on failure this shows the preserved previous configuration).
  settingsCtrl.applyProviderConfigStatus(payload && payload.status);
};
window.onPrivateModeChanged = (status) => {
  const active = !!(status && status.active);
  // Capture the previous state before toggling; the old code checked the class
  // after removing it, so leaving Private Mode never restored the placeholder or history.
  const wasActive = document.body.classList.contains("private-mode");
  document.body.classList.toggle("private-mode", active);
  const button = $("private-mode-btn");
  if (button) button.textContent = active ? "Leave Private" : "Private";
  setProcessingActive(false);
  if (active) {
    if (!wasActive) chatCtrl.clear();
    $("msg-input").placeholder = "Private Mode: encrypted session (external AI provider)";
    setStatus("Private Mode · encrypted locally · replies via configured AI provider", "idle");
  } else if (wasActive || status?.error) {
    if (wasActive) {
      // Private session context is cleared on exit or expiry; restore Normal Mode history.
      chatCtrl.clear();
      loadHistory();
    }
    $("msg-input").placeholder = "Ask SYNA or give a command...";
    if (status?.error && settingsCtrl) settingsCtrl.showToast(status.error);
    setStatus("Ready", "idle");
  }
};
window.onMemoryBackupPreview = (payload) => settingsCtrl?.showBackupPreview(payload);
window.onMemoryBackupExport = (payload) => settingsCtrl?.showBackupExport(payload);
window.onDatasetImported = (payload) => {
  if (payload?.ok) lastUploadedDatasetId = String(payload.id || "");
  settingsCtrl?.showToast(payload?.ok
    ? `Dataset saved · uploading to Google Drive · ${Number(payload.learning?.permanentRecords || 0)} permanent record(s) indexed · ${payload.allowInjection === false ? "injection off" : "injection on"} · temporary local copy retained for 7 days after verified upload`
    : (payload?.error || "Dataset import failed"), payload?.ok ? "success" : "error");
  if (payload?.ok && settingsCtrl?.activeSection === "memory") settingsCtrl.showSection("memory");
};
window.onCloudLearningResult = (payload) => {
  if (!settingsCtrl) return;
  settingsCtrl.showToast(
    payload?.ok
      ? `${Number(payload.queuedCandidates || 0)} cloud knowledge candidate(s) queued for review · 3-day local retrieval cache updated`
      : (payload?.error || "Cloud archive retrieval failed"),
    payload?.ok ? "success" : "error"
  );
  if (settingsCtrl.activeSection === "memory") settingsCtrl.showSection("memory");
};
window.onCloudAuthorization = (payload) => {
  if (settingsCtrl) settingsCtrl.handleCloudAuthorization(payload);
};
window.onBrainReply = (payload) => {
  const reply = payload && typeof payload === "object" ? payload.reply : payload;
  const requestId = payload && typeof payload === "object" ? payload.requestId : "";
  if (requestId && (cancelledVoiceRequestIds.has(requestId) || (latestRequestId && requestId !== latestRequestId))) return;
  setProcessingActive(false);
  const keepSpeaking = lastVoiceState === "speaking";
  setStatus(keepSpeaking ? "Speaking..." : "Ready", keepSpeaking ? "busy" : "idle");
  if (requestId === inFlightRequestId) inFlightRequestId = "";
  setStopVisible(false);
  const renderStartedAt = typeof performance !== "undefined" ? performance.now() : 0;
  if (!requestId || !chatCtrl.finishStream(requestId, reply)) chatCtrl.appendMessage("assistant", reply, Date.now());
  reportUiRenderTiming(requestId, renderStartedAt);
};
window.onBrainStream = (payload) => {
  if (!payload || !payload.requestId || cancelledVoiceRequestIds.has(payload.requestId) ||
      (latestRequestId && payload.requestId !== latestRequestId)) return;
  const renderStartedAt = typeof performance !== "undefined" ? performance.now() : 0;
  if (payload.type === "reset") {
    chatCtrl.resetStream(payload.requestId);
    setProcessingActive(true, { immediate: true, requestId: payload.requestId });
  } else if (payload.type === "delta") {
    // appendStreamDelta reuses the pending bubble so the animation transitions
    // in place into streaming text.
    chatCtrl.appendStreamDelta(payload.requestId, payload.text);
  }
  if (streamRenderTimedRequestId !== payload.requestId) {
    streamRenderTimedRequestId = payload.requestId;
    reportUiRenderTiming(payload.requestId, renderStartedAt);
  }
};
window.onBrainError = (payload) => {
  const err = payload && typeof payload === "object" ? payload.message : payload;
  const requestId = payload && typeof payload === "object" ? payload.requestId : "";
  if (requestId && (cancelledVoiceRequestIds.has(requestId) || (latestRequestId && requestId !== latestRequestId))) return;
  if (requestId === inFlightRequestId) inFlightRequestId = "";
  setStopVisible(false);
  setProcessingActive(false);
  if (requestId) chatCtrl.finishStream(requestId);
  if (requestId === activeVoiceRequestId) activeVoiceRequestId = "";
  setStatus("Ready", "idle");
  appendErrorOnce(err);
};
window.onBrainCancelled = (payload) => {
  const requestId = payload && typeof payload === "object" ? payload.requestId : "";
  if (!requestId || requestId !== latestRequestId) return;
  markVoiceRequestCancelled(requestId);
  if (requestId === inFlightRequestId) inFlightRequestId = "";
  setStopVisible(false);
  setProcessingActive(false);
  chatCtrl.finishStream(requestId);
  setStatus("Ready", "idle");
};

// Voice state machine states emitted by VoiceEngine.transitionTo().
// Each maps to a distinct UI status so the user always sees the real stage.
window.onVoiceState = (state) => {
  const micBtn = $("mic-btn");

  if (typeof state !== "string") {
    lastVoiceState = "";
    isListening = false;
    wakeWordActive = false;
    micBtn.classList.remove("active");
    setProcessingActive(false);
    setStatus("Ready", "idle");
    return;
  }
  lastVoiceState = state.startsWith("error:") ? "error" : state;

  if (state.startsWith("error:")) {
    // Recoverable voice error — surface it, then return to a safe idle state
    isListening = false;
    wakeWordActive = false;
    setProcessingActive(false);
    markVoiceRequestCancelled(activeVoiceRequestId);
    activeVoiceRequestId = "";
    micBtn.classList.remove("active");
    setStatus("Ready", "idle");
    appendErrorOnce(state.slice(6));
    return;
  }

  switch (state) {
    case "idle":
      activeVoiceRequestId = "";
      isListening = false;
      wakeWordActive = false;
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Ready", "idle");
      break;

    case "wake_word_listening":
      // Waiting for "Hey SYNA" — armed but not yet capturing a command
      wakeWordActive = true;
      isListening = false;
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Waiting for \"Hey SYNA\"...", "listening");
      break;

    case "wake_word_detected":
      wakeWordActive = true;
      isListening = false;
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Wake word detected", "busy");
      break;

    case "acknowledging":
      // SYNA is speaking "Yes sir."
      wakeWordActive = true;
      isListening = false;
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Yes sir...", "busy");
      break;

    case "listening":
      // Command capture is active
      isListening = true;
      wakeWordActive = true;
      micBtn.classList.add("active");
      setProcessingActive(false);
      setStatus("Listening for command...", "listening");
      break;

    case "processing":
      isListening = false;
      micBtn.classList.remove("active");
      setStatus("Processing...", "busy");
      setProcessingActive(true);
      break;

    case "speaking":
      // TTS playback of the AI response
      isListening = false;
      wakeWordActive = false;
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Speaking...", "busy");
      break;

    default:
      isListening = false;
      wakeWordActive = false;
      markVoiceRequestCancelled(activeVoiceRequestId);
      activeVoiceRequestId = "";
      micBtn.classList.remove("active");
      setProcessingActive(false);
      setStatus("Ready", "idle");
      break;
  }
};
window.onVoiceTranscript = (payload) => {
  const text = payload && typeof payload === "object" ? payload.text : payload;
  const requestId = payload && typeof payload === "object" ? payload.requestId : "";
  if (typeof text !== "string" || !text.trim()) return;
  activeVoiceRequestId = requestId || "";
  chatCtrl.appendMessage("user", text, Date.now());
  setStatus("Thinking...", "busy");
  cancelCurrentRequest();
  setProcessingActive(true);
  const submittedId = activeVoiceRequestId
    ? SynaBridge.sendVoiceMessage(text, activeVoiceRequestId)
    : SynaBridge.sendMessage(text);
  if (submittedId) {
    latestRequestId = inFlightRequestId = submittedId;
    setStopVisible(true);
  } else {
    setProcessingActive(false);
    setStatus("Ready", "idle");
  }
};
window.onUpdateDetected = (update) => {
  if (!update || !update.version) return;
  const detected = update.detectedAt ? new Date(update.detectedAt).toLocaleString() : "time unavailable";
  chatCtrl.appendMessage("assistant", `SYNA has been updated successfully.\n\nVersion: ${update.version}\nPrevious version: ${update.previousVersion || "Not recorded"}\nUpdate detected: ${detected}\n\nPhase 1`);
};
window.onMemorySync = (res) => {
  if (res.ok) chatCtrl.appendMessage("assistant", `Memory Sync: ${res.message}`);
  else chatCtrl.appendMessage("error", `Memory Sync Error: ${res.error}`);
};
window.onProactiveSuggestion = (rec) => {
  chatCtrl.appendProactiveCard(rec, (msg) => {
    $("msg-input").value = msg;
    sendCurrentInput();
  });
};
window.onActionApprovalRequest = (req) => {
  pendingApprovalId = req.id;
  const isTask = req && req.action === "automation_task";
  $("approval-title").textContent = isTask
    ? "Allow Automation Task?"
    : "Action Approval Required";
  $("approve-yes-btn").textContent = isTask ? "Allow Task" : "Allow Action";
  const taskScope = isTask
    ? `\n\nTarget app: ${req.targetApp || "the app named in the request"}\nTask ID: ${req.taskId || "unknown"}\nAuthorization duration: ${req.ttlSeconds || 600} seconds`
    : "";
  $("approval-summary").textContent = (req.summary || "SYNA requests permission to execute a sensitive action.") + taskScope;
  $("approval-modal").classList.remove("hidden");
};
window.onKeyboardState = (state) => {
  if (state && state.open) {
    chatCtrl.scrollToBottom();
  }
};

// Global error handlers: forward to native diagnostics through the safe bridge.
function reportJsError(type, message, stack) {
  try {
    if (typeof SynaBridge !== "undefined" && SynaBridge.logJsError) {
      SynaBridge.logJsError(type, String(message || ""), String(stack || ""));
    }
  } catch (_) {
    // Diagnostics must never make things worse.
  }
}

window.addEventListener("error", (e) => {
  const msg = e.error?.message || e.message || "Unknown JS error";
  const stack = e.error?.stack || "";
  console.error("[SYNA JS Error]", msg, stack);
  reportJsError("Error", msg, stack);
});

window.addEventListener("unhandledrejection", (e) => {
  const msg = e.reason?.message || String(e.reason) || "Unhandled Promise rejection";
  const stack = e.reason?.stack || "";
  console.error("[SYNA Unhandled Rejection]", msg, stack);
  reportJsError("UnhandledRejection", msg, stack);
  e.preventDefault(); // Prevent default browser handling
});

document.addEventListener("DOMContentLoaded", init);

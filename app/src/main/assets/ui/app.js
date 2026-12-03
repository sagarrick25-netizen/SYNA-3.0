import { ChatController } from "./modules/chat.js";
import { SettingsController } from "./modules/settings.js";
import { OrbController } from "./modules/animations.js";
import { renderMemoryList } from "./modules/memory.js";

const $ = (id) => document.getElementById(id);

let currentSettings = {};
let isListening = false;
let wakeWordActive = false;
let chatCtrl = null;
let settingsCtrl = null;
let orbCtrl = null;
let pendingApprovalId = null;

function init() {
  chatCtrl = new ChatController($("chat-list"));
  orbCtrl = new OrbController($("orb-canvas"), $("orb-fallback"));

  if (typeof SynaBridge === "undefined") {
    chatCtrl.appendMessage("error", "Native bridge unavailable.");
    return;
  }

  currentSettings = JSON.parse(SynaBridge.getSettings());
  orbCtrl.init(Boolean(currentSettings.reducedMotion));
  
  // Initialize wake word if enabled
  if (currentSettings.wakeWordEnabled) {
    SynaBridge.startWakeWord();
  }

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
  if (!currentSettings.hasLlmApiKey) {
    $("key-banner").classList.remove("hidden");
  } else {
    $("key-banner").classList.add("hidden");
  }
}

function loadHistory() {
  chatCtrl.clear();
  const history = JSON.parse(SynaBridge.getChatHistoryWithTimestamps());
  if (history.length === 0) {
    const name = currentSettings.userName || "Friend";
    chatCtrl.appendMessage(
      "assistant",
      `Namaste ${name}! Main SYNA 3.1 hoon. Aap mujhse baat kar sakte hain ya phone control karne ke liye koi bhi command de sakte hain.`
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

function sendCurrentInput() {
  const input = $("msg-input");
  const text = input.value.trim();
  if (!text) return;
  input.value = "";
  chatCtrl.appendMessage("user", text, Date.now());
  setStatus("Thinking...", "busy");
  SynaBridge.sendMessage(text);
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
    if (!currentSettings.hasLlmApiKey) settingsCtrl.open("apikeys");
  };

  $("send-btn").onclick = sendCurrentInput;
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
    if (isListening) SynaBridge.stopVoice();
    else SynaBridge.startVoice();
  };

  $("settings-btn").onclick = () => settingsCtrl.open();
  $("banner-settings-btn").onclick = () => settingsCtrl.open("apikeys");
  $("close-settings").onclick = () => settingsCtrl.close();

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
window.onBrainStatus = (status) => setStatus(status, "busy");
window.onBrainReply = (reply) => {
  setStatus("Ready", "idle");
  chatCtrl.appendMessage("assistant", reply, Date.now());
};
window.onBrainError = (err) => {
  setStatus("Ready", "idle");
  chatCtrl.appendMessage("error", err);
};
window.onVoiceState = (state) => {
  if (state === "listening") {
    isListening = true;
    $("mic-btn").classList.add("active");
    setStatus("Listening...", "listening");
  } else if (state === "processing") {
    isListening = false;
    $("mic-btn").classList.remove("active");
    setStatus("Processing voice...", "busy");
  } else if (state === "wake_word_detected") {
    // Silent wake word activation - visual indicator only, no spoken announcement
    setStatus("Listening...", "listening");
  } else if (state.startsWith("error:")) {
    isListening = false;
    wakeWordActive = false;
    $("mic-btn").classList.remove("active");
    setStatus("Ready", "idle");
    chatCtrl.appendMessage("error", state.slice(6));
  } else {
    isListening = false;
    $("mic-btn").classList.remove("active");
    setStatus("Ready", "idle");
  }
};
window.onVoiceTranscript = (text) => {
  chatCtrl.appendMessage("user", text, Date.now());
  setStatus("Thinking...", "busy");
  SynaBridge.sendMessage(text);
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
  $("approval-summary").textContent = req.summary || "SYNA requests permission to execute a sensitive action.";
  $("approval-modal").classList.remove("hidden");
};
window.onKeyboardState = (state) => {
  if (state && state.open) {
    chatCtrl.scrollToBottom();
  }
};

// Global error handlers for stability
window.addEventListener("error", (e) => {
  try {
    SynaBridge?.getDiagnostics?.();
  } catch (_) {}
  // Log to diagnostics via bridge if available
  const msg = e.error?.message || e.message || "Unknown JS error";
  const stack = e.error?.stack || "";
  console.error("[SYNA JS Error]", msg, stack);
});

window.addEventListener("unhandledrejection", (e) => {
  const msg = e.reason?.message || String(e.reason) || "Unhandled Promise rejection";
  const stack = e.reason?.stack || "";
  console.error("[SYNA Unhandled Rejection]", msg, stack);
  e.preventDefault(); // Prevent default browser handling
});

document.addEventListener("DOMContentLoaded", init);

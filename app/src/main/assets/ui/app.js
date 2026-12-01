const $ = (id) => document.getElementById(id);

let currentSettings = {};
let isListening = false;

function init() {
  if (typeof SynaBridge === "undefined") {
    showError("Native bridge unavailable.");
    return;
  }
  currentSettings = JSON.parse(SynaBridge.getSettings());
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
  if (!currentSettings.llmApiKey) {
    $("key-banner").classList.remove("hidden");
  } else {
    $("key-banner").classList.add("hidden");
  }
}

function loadHistory() {
  const list = $("chat-list");
  list.innerHTML = "";
  const history = JSON.parse(SynaBridge.getChatHistory());
  if (history.length === 0) {
    const name = currentSettings.userName || "Friend";
    appendMessage("assistant", `Namaste ${name}! Main SYNA 3.0 hoon. Aap mujhse baat kar sakte hain ya phone control karne ke liye koi bhi command de sakte hain.`);
  } else {
    history.forEach((m) => appendMessage(m.role, m.content));
  }
}

function appendMessage(role, text) {
  const div = document.createElement("div");
  div.className = `msg ${role}`;
  div.textContent = text;
  const list = $("chat-list");
  list.appendChild(div);
  list.scrollTop = list.scrollHeight;
}

function showError(text) {
  appendMessage("error", text);
}

function setStatus(text, mode = "idle") {
  $("status-text").textContent = text;
  const dot = $("status-dot");
  dot.classList.remove("busy", "listening");
  if (mode === "busy") dot.classList.add("busy");
  if (mode === "listening") dot.classList.add("listening");
}

function sendCurrentInput() {
  const input = $("msg-input");
  const text = input.value.trim();
  if (!text) return;
  input.value = "";
  appendMessage("user", text);
  setStatus("Thinking...", "busy");
  SynaBridge.sendMessage(text);
}

function openSettings() {
  currentSettings = JSON.parse(SynaBridge.getSettings());
  $("set-name").value = currentSettings.userName || "";
  $("set-llm-provider").value = currentSettings.llmProvider || "gemini";
  $("set-llm-key").value = currentSettings.llmApiKey || "";
  $("set-llm-model").value = currentSettings.llmModel || "";
  $("set-mem-provider").value = currentSettings.memoryProvider || "local";
  $("set-mem-key").value = currentSettings.memoryApiKey || "";
  $("set-mem-endpoint").value = currentSettings.memoryEndpoint || "";
  $("set-voice-lang").value = currentSettings.voiceLanguage || "hi-IN";
  $("set-voice-key").value = currentSettings.voiceApiKey || "";
  $("set-autospeak").checked = currentSettings.autoSpeak !== false;

  const sys = JSON.parse(SynaBridge.getSystemStatus());
  $("acc-status").textContent = sys.accessibilityEnabled
    ? "Enabled (Screen & UI automation ready)"
    : "Disabled (Tap Enable to grant device control)";

  $("settings-toast").classList.add("hidden");
  $("settings-modal").classList.remove("hidden");
}

function openMemory() {
  const facts = JSON.parse(SynaBridge.getMemories());
  const box = $("memory-list");
  box.innerHTML = "";
  if (facts.length === 0) {
    box.innerHTML = `<div class="mem-item">No long-term facts saved yet. Talk to SYNA and it will remember important details automatically.</div>`;
  } else {
    facts.forEach((f) => {
      const el = document.createElement("div");
      el.className = "mem-item";
      el.innerHTML = `<strong>[${f.category}] ${escapeHtml(f.key)}</strong><br/>${escapeHtml(f.value)}`;
      box.appendChild(el);
    });
  }
  $("memory-modal").classList.remove("hidden");
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  }[c]));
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
    if (!currentSettings.llmApiKey) openSettings();
  };

  $("send-btn").onclick = sendCurrentInput;
  $("msg-input").addEventListener("keydown", (e) => {
    if (e.key === "Enter") sendCurrentInput();
  });

  $("mic-btn").onclick = () => {
    if (isListening) {
      SynaBridge.stopVoice();
    } else {
      SynaBridge.startVoice();
    }
  };

  $("settings-btn").onclick = openSettings;
  $("banner-settings-btn").onclick = openSettings;
  $("close-settings").onclick = () => $("settings-modal").classList.add("hidden");

  $("open-acc-btn").onclick = () => SynaBridge.openAccessibilitySettings();

  $("save-settings-btn").onclick = () => {
    const payload = {
      userName: $("set-name").value.trim(),
      llmProvider: $("set-llm-provider").value,
      llmApiKey: $("set-llm-key").value.trim(),
      llmModel: $("set-llm-model").value.trim(),
      memoryProvider: $("set-mem-provider").value,
      memoryApiKey: $("set-mem-key").value.trim(),
      memoryEndpoint: $("set-mem-endpoint").value.trim(),
      voiceLanguage: $("set-voice-lang").value,
      voiceApiKey: $("set-voice-key").value.trim(),
      autoSpeak: $("set-autospeak").checked
    };
    const res = JSON.parse(SynaBridge.saveSettings(JSON.stringify(payload)));
    if (res.ok) {
      currentSettings = res.settings;
      refreshKeyBanner();
      const toast = $("settings-toast");
      toast.textContent = "Settings saved!";
      toast.classList.remove("hidden");
      setTimeout(() => $("settings-modal").classList.add("hidden"), 700);
    }
  };

  $("memory-btn").onclick = openMemory;
  $("close-memory").onclick = () => $("memory-modal").classList.add("hidden");
  $("sync-mem-btn").onclick = () => SynaBridge.syncCloudMemory();
  $("clear-chat-btn").onclick = () => {
    SynaBridge.clearChat();
    loadHistory();
    $("memory-modal").classList.add("hidden");
  };
}

// Native -> JS Callbacks
window.onBrainStatus = (status) => setStatus(status, "busy");
window.onBrainReply = (reply) => {
  setStatus("Ready", "idle");
  appendMessage("assistant", reply);
};
window.onBrainError = (err) => {
  setStatus("Ready", "idle");
  showError(err);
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
  } else if (state.startsWith("error:")) {
    isListening = false;
    $("mic-btn").classList.remove("active");
    setStatus("Ready", "idle");
    showError(state.slice(6));
  } else {
    isListening = false;
    $("mic-btn").classList.remove("active");
    setStatus("Ready", "idle");
  }
};
window.onVoiceTranscript = (text) => {
  appendMessage("user", text);
  setStatus("Thinking...", "busy");
  SynaBridge.sendMessage(text);
};
window.onMemorySync = (res) => {
  if (res.ok) appendMessage("assistant", `Memory Sync: ${res.message}`);
  else showError(`Memory Sync Error: ${res.error}`);
};

document.addEventListener("DOMContentLoaded", init);

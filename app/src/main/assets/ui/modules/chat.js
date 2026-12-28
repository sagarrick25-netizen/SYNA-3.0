export function escapeHtml(str) {
  return String(str).replace(/[&<>"']/g, (c) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    '"': "&quot;",
    "'": "&#39;"
  }[c]));
}

/**
 * Normalize text for TTS: strip Markdown syntax, handle emojis, preserve meaningful content.
 * Does not modify the original text - returns a speech-friendly version.
 */
export function normalizeForSpeech(text) {
  if (!text) return "";
  let t = String(text);
  
  // Remove Markdown formatting but keep the text content
  t = t.replace(/\*\*([^*]+)\*\*/g, "$1");           // **bold** -> bold
  t = t.replace(/\*([^*]+)\*/g, "$1");               // *italic* -> italic
  t = t.replace(/`([^`]+)`/g, "$1");                 // `code` -> code
  t = t.replace(/```[\w]*\n?([\s\S]*?)```/g, "$1");  // code blocks
  t = t.replace(/^#{1,6}\s+/gm, "");                 // headings
  t = t.replace(/^\s*[-*+]\s+/gm, "");               // list bullets
  t = t.replace(/^\s*\d+\.\s+/gm, "");               // numbered lists
  t = t.replace(/^\s*>\s+/gm, "");                   // blockquotes
  t = t.replace(/\[([^\]]+)\]\([^)]+\)/g, "$1");     // [link](url) -> link text
  
  // Handle emojis: replace common decorative ones with empty, keep meaningful ones as words
  const emojiMap = {
    "😊": "smile", "😀": "smile", "😄": "smile", "😁": "grin",
    "😂": "laugh", "🤣": "laugh", "😍": "love", "😘": "kiss",
    "👍": "thumbs up", "👎": "thumbs down", "👏": "clap",
    "🙏": "prayer", "🎉": "celebration", "🔥": "fire",
    "✨": "sparkles", "💡": "idea", "⚡": "lightning",
    "📱": "phone", "💻": "laptop", "🖥️": "computer",
    "❤️": "heart", "🧡": "orange heart", "💛": "yellow heart",
    "💚": "green heart", "💙": "blue heart", "💜": "purple heart",
    "🤔": "thinking", "😎": "cool", "😴": "sleeping",
    "😭": "crying", "😡": "angry", "😱": "screaming",
    "🤷": "shrug", "👌": "ok", "✅": "check", "❌": "cross",
    "⚠️": "warning", "ℹ️": "info", "🔔": "bell", "🔕": "mute"
  };
  
  t = t.replace(/[\u{1F300}-\u{1F9FF}]/gu, (match) => {
    return emojiMap[match] || "";  // Remove unmapped emojis silently
  });
  
  // Clean up extra whitespace
  t = t.replace(/\s+/g, " ").trim();
  
  return t;
}

/**
 * Safe Markdown renderer supporting code blocks, inline code, bold, italic, and bullet lists.
 * Escapes HTML before applying formatting to prevent XSS.
 */
export function renderSafeMarkdown(rawText) {
  const text = String(rawText || "");
  const codeBlocks = [];
  const placeholderText = text.replace(/```(\w*)\n?([\s\S]*?)```/g, (_, lang, code) => {
    const idx = codeBlocks.length;
    codeBlocks.push({ lang: lang || "code", code });
    return `@@CODEBLOCK_${idx}@@`;
  });

  let html = escapeHtml(placeholderText);
  html = html.replace(/`([^`]+)`/g, '<code class="inline-code">$1</code>');
  html = html.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  html = html.replace(/\*([^*]+)\*/g, "<em>$1</em>");
  html = html.replace(/^- (.+)$/gm, "<li>$1</li>");
  html = html.replace(/(<li>.*<\/li>\n?)+/g, (m) => `<ul>${m}</ul>`);
  html = html.replace(/\n/g, "<br/>");

  html = html.replace(/@@CODEBLOCK_(\d+)@@/g, (_, idx) => {
    const block = codeBlocks[Number(idx)];
    if (!block) return "";
    return `<pre class="code-block"><div class="code-lang">${escapeHtml(block.lang)}</div><code>${escapeHtml(block.code.trim())}</code></pre>`;
  });

  return html;
}

export class ChatController {
  constructor(listEl) {
    this.listEl = listEl;
    this.streams = new Map();
    this.processing = null;
    this.processingRequestId = "";
    this.processingTimer = null;
    this.processingGeneration = 0;
  }

  clear() {
    this.clearProcessing();
    this.streams.clear();
    this.listEl.replaceChildren();
  }

  clearProcessingTimer() {
    if (this.processingTimer !== null) {
      clearTimeout(this.processingTimer);
      this.processingTimer = null;
    }
  }

  /**
   * Shows the pending-response animation in the chat list at the exact place
   * the next assistant message will appear. A non-zero delay lets immediate
   * fast-path replies (greetings) finish without ever flashing the indicator.
   */
  showProcessing(requestId = "", delayMs = 0) {
    this.processingRequestId = requestId || "";
    this.clearProcessingTimer();
    this.processingGeneration += 1;
    const generation = this.processingGeneration;
    if (delayMs > 0) {
      this.processingTimer = setTimeout(() => {
        this.processingTimer = null;
        if (generation === this.processingGeneration) this.renderProcessingIndicator();
      }, delayMs);
      return;
    }
    this.renderProcessingIndicator();
  }

  renderProcessingIndicator() {
    if (this.processing) {
      this.processing.wrap.dataset.requestId = this.processingRequestId;
      this.listEl.appendChild(this.processing.wrap);
      this.scrollToBottom();
      return;
    }
    const wrap = document.createElement("div");
    wrap.className = "msg-wrap assistant pending-response";
    wrap.dataset.requestId = this.processingRequestId;
    const bubble = document.createElement("div");
    bubble.className = "msg assistant processing-bubble";
    const indicator = document.createElement("span");
    indicator.id = "processing-indicator";
    indicator.className = "processing-indicator";
    indicator.setAttribute("aria-hidden", "true");
    indicator.setAttribute("role", "status");
    indicator.setAttribute("aria-label", "SYNA is preparing a reply");
    for (let i = 0; i < 3; i += 1) indicator.appendChild(document.createElement("i"));
    bubble.appendChild(indicator);
    wrap.appendChild(bubble);
    this.listEl.appendChild(wrap);
    this.processing = { wrap, bubble, raw: "" };
    this.scrollToBottom();
  }

  clearProcessing() {
    this.clearProcessingTimer();
    this.processingGeneration += 1;
    this.processingRequestId = "";
    if (this.processing) {
      this.processing.wrap.remove();
      this.processing = null;
    }
  }

  /** Converts the pending-response marker into the streaming assistant bubble. */
  takePendingBubble(requestId) {
    if (!this.processing) return null;
    const pendingRequestId = this.processingRequestId;
    if (pendingRequestId && requestId && pendingRequestId !== requestId) {
      this.clearProcessing();
      return null;
    }
    const pending = this.processing;
    this.clearProcessingTimer();
    this.processingGeneration += 1;
    this.processing = null;
    this.processingRequestId = "";
    pending.wrap.classList.remove("pending-response");
    pending.wrap.dataset.requestId = requestId || "";
    pending.bubble.classList.remove("processing-bubble");
    pending.bubble.replaceChildren();
    return pending;
  }

  scrollToBottom() {
    requestAnimationFrame(() => {
      this.listEl.scrollTop = this.listEl.scrollHeight;
    });
  }

  formatTimestamp(ts) {
    if (!ts) return "";
    try {
      const date = new Date(ts);
      if (isNaN(date.getTime())) return "";
      return date.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
    } catch { return ""; }
  }

  appendMessage(role, text, timestamp = null) {
    const wrap = document.createElement("div");
    wrap.className = `msg-wrap ${role}`;

    const bubble = document.createElement("div");
    bubble.className = `msg ${role}`;
    if (role === "assistant") {
      bubble.innerHTML = renderSafeMarkdown(text);
    } else {
      bubble.textContent = text;
    }

    // Add timestamp if provided
    const ts = this.formatTimestamp(timestamp);
    if (ts) {
      const timeEl = document.createElement("span");
      timeEl.className = "msg-time";
      timeEl.textContent = ts;
      bubble.appendChild(timeEl);
    }

    wrap.appendChild(bubble);

    if (role === "assistant" || role === "user" || role === "error") {
      const actions = document.createElement("div");
      actions.className = "msg-actions";
      const copyBtn = document.createElement("button");
      copyBtn.className = "copy-btn";
      copyBtn.textContent = "Copy";
      copyBtn.onclick = () => {
        if (navigator.clipboard) {
          navigator.clipboard.writeText(text).catch(() => {});
        }
        copyBtn.textContent = "Copied";
        setTimeout(() => { copyBtn.textContent = "Copy"; }, 1200);
      };
      actions.appendChild(copyBtn);
      wrap.appendChild(actions);
    }

    this.listEl.appendChild(wrap);
    if (this.processing) this.listEl.appendChild(this.processing.wrap);
    this.scrollToBottom();
  }

  appendStreamDelta(requestId, text) {
    if (!requestId || !text) return;
    let stream = this.streams.get(requestId);
    if (!stream) {
      const pending = this.takePendingBubble(requestId);
      if (pending) {
        stream = { wrap: pending.wrap, bubble: pending.bubble, raw: "" };
      } else {
        const wrap = document.createElement("div");
        wrap.className = "msg-wrap assistant";
        wrap.dataset.requestId = requestId;
        const bubble = document.createElement("div");
        bubble.className = "msg assistant";
        wrap.appendChild(bubble);
        this.listEl.appendChild(wrap);
        stream = { wrap, bubble, raw: "" };
      }
      this.streams.set(requestId, stream);
    }
    stream.raw += String(text);
    stream.bubble.innerHTML = renderSafeMarkdown(stream.raw);
    this.scrollToBottom();
  }

  resetStream(requestId) {
    const stream = this.streams.get(requestId);
    if (!stream) return;
    stream.wrap.remove();
    this.streams.delete(requestId);
  }

  finishStream(requestId, finalText = null) {
    const stream = this.streams.get(requestId);
    if (!stream) {
      this.clearProcessing();
      return false;
    }
    if (finalText != null) {
      stream.raw = String(finalText);
      stream.bubble.innerHTML = renderSafeMarkdown(stream.raw);
    }
    const ts = this.formatTimestamp(Date.now());
    if (ts) {
      const timeEl = document.createElement("span");
      timeEl.className = "msg-time";
      timeEl.textContent = ts;
      stream.bubble.appendChild(timeEl);
    }
    const actions = document.createElement("div");
    actions.className = "msg-actions";
    const copyBtn = document.createElement("button");
    copyBtn.className = "copy-btn";
    copyBtn.textContent = "Copy";
    copyBtn.onclick = () => navigator.clipboard?.writeText(stream.raw).catch(() => {});
    actions.appendChild(copyBtn);
    stream.wrap.appendChild(actions);
    this.streams.delete(requestId);
    return true;
  }

  appendProactiveCard(rec, onAsk) {
    const card = document.createElement("div");
    card.className = "proactive-card";
    
    const contentDiv = document.createElement("div");
    contentDiv.innerHTML = `
      <div class="proactive-tag">SYNA Insight (${escapeHtml(rec.mode || "RECOMMEND")})</div>
      <div class="proactive-text">${escapeHtml(rec.message || "")}</div>
    `;
    card.appendChild(contentDiv);
    
    const btnRow = document.createElement("div");
    btnRow.style.display = "flex";
    btnRow.style.gap = "8px";
    btnRow.style.marginTop = "8px";
    
    const askBtn = document.createElement("button");
    askBtn.className = "mini-btn";
    askBtn.textContent = "Ask SYNA";
    askBtn.onclick = () => onAsk(rec.message);
    btnRow.appendChild(askBtn);
    
    const copyBtn = document.createElement("button");
    copyBtn.className = "copy-btn";
    copyBtn.style.padding = "2px 8px";
    copyBtn.style.fontSize = "11px";
    copyBtn.textContent = "Copy";
    copyBtn.onclick = () => {
      if (navigator.clipboard) {
        navigator.clipboard.writeText(rec.message || "").catch(() => {});
      }
      copyBtn.textContent = "Copied";
      setTimeout(() => { copyBtn.textContent = "Copy"; }, 1200);
    };
    btnRow.appendChild(copyBtn);
    
    card.appendChild(btnRow);
    this.listEl.appendChild(card);
    if (this.processing) this.listEl.appendChild(this.processing.wrap);
    this.scrollToBottom();
  }
}

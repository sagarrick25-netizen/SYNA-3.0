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
  }

  clear() {
    this.listEl.innerHTML = "";
  }

  scrollToBottom() {
    requestAnimationFrame(() => {
      this.listEl.scrollTop = this.listEl.scrollHeight;
    });
  }

  appendMessage(role, text) {
    const wrap = document.createElement("div");
    wrap.className = `msg-wrap ${role}`;

    const bubble = document.createElement("div");
    bubble.className = `msg ${role}`;
    if (role === "assistant") {
      bubble.innerHTML = renderSafeMarkdown(text);
    } else {
      bubble.textContent = text;
    }

    wrap.appendChild(bubble);

    if (role === "assistant" || role === "user") {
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
    this.scrollToBottom();
  }

  appendProactiveCard(rec, onAsk) {
    const card = document.createElement("div");
    card.className = "proactive-card";
    card.innerHTML = `
      <div class="proactive-tag">SYNA Insight (${escapeHtml(rec.mode || "RECOMMEND")})</div>
      <div class="proactive-text">${escapeHtml(rec.message || "")}</div>
    `;
    const btn = document.createElement("button");
    btn.className = "mini-btn";
    btn.textContent = "Ask SYNA";
    btn.onclick = () => onAsk(rec.message);
    card.appendChild(btn);
    this.listEl.appendChild(card);
    this.scrollToBottom();
  }
}

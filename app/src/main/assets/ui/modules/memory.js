import { escapeHtml } from "./chat.js";

export function renderMemoryList(container, facts, onDelete) {
  container.innerHTML = "";
  if (!facts || facts.length === 0) {
    container.innerHTML = `<div class="mem-item">No long-term facts saved yet. Talk to SYNA or add one below.</div>`;
    return;
  }
  facts.forEach((f) => {
    const el = document.createElement("div");
    el.className = "mem-item";
    const value = f.value || "";
    el.innerHTML = `
      <div class="mem-head">
        <strong>[${escapeHtml(f.category)}] ${escapeHtml(f.key)}</strong>
        <div style="display:flex; gap:6px; align-items:center;">
          <button class="copy-btn mem-copy" data-value="${escapeHtml(value).replace(/"/g, '&quot;')}" title="Copy value">Copy</button>
          <button class="mini-btn danger mem-del" data-key="${escapeHtml(f.key)}">Delete</button>
        </div>
      </div>
      <div class="mem-val">${escapeHtml(value)}</div>
    `;
    el.querySelector(".mem-del").onclick = () => onDelete(f.key);
    el.querySelector(".mem-copy").onclick = (e) => {
      const btn = e.target;
      const val = btn.dataset.value || "";
      if (navigator.clipboard) {
        navigator.clipboard.writeText(val).catch(() => {});
      }
      btn.textContent = "Copied";
      setTimeout(() => { btn.textContent = "Copy"; }, 1200);
    };
    container.appendChild(el);
  });
}

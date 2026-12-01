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
    el.innerHTML = `
      <div class="mem-head">
        <strong>[${escapeHtml(f.category)}] ${escapeHtml(f.key)}</strong>
        <button class="mini-btn danger mem-del" data-key="${escapeHtml(f.key)}">Delete</button>
      </div>
      <div class="mem-val">${escapeHtml(f.value)}</div>
    `;
    el.querySelector(".mem-del").onclick = () => onDelete(f.key);
    container.appendChild(el);
  });
}

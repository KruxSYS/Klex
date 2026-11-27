// Activity log + toasts.

import { el } from "./dom.js?v=__ASSET_V__";
import { escapeHtml } from "./util.js?v=__ASSET_V__";
import { LS_LOG_LEVEL } from "./config.js?v=__ASSET_V__";

let logLevel = localStorage.getItem(LS_LOG_LEVEL) || "info";

export function getLogLevel() {
  return logLevel;
}

export function setLogLevel(next) {
  logLevel = String(next || "info");
  try {
    localStorage.setItem(LS_LOG_LEVEL, logLevel);
  } catch {}
}

export function logLine(level, ...args) {
  const l = String(level || "info").toLowerCase();
  if (logLevel === "quiet" && l !== "error") return;
  if (logLevel === "info" && l === "debug") return;

  const now = new Date().toISOString().split("T")[1].replace("Z", "");
  const txt = `${now}  ${l.toUpperCase().padEnd(5)} ${args
    .map((a) => (typeof a === "string" ? a : safeJson(a)))
    .join(" ")}`;

  if (!el.log) return;
  const div = document.createElement("div");
  div.className = `logLine logLine--${l}`;
  div.textContent = txt;
  el.log.appendChild(div);

  while (el.log.childNodes.length > 300) el.log.removeChild(el.log.firstChild);
  el.log.scrollTop = el.log.scrollHeight;
}

function safeJson(v) {
  try {
    return JSON.stringify(v);
  } catch {
    return String(v);
  }
}

export function showToast(level, title, text, ttlMs = 5000) {
  if (!el.toastArea) return;
  const div = document.createElement("div");
  div.className = `toast toast--${level || "info"}`;
  div.innerHTML = `
    <div class="toast__title">${escapeHtml(title || "Notification")}</div>
    <div class="toast__body">${escapeHtml(text || "")}</div>
  `;
  el.toastArea.appendChild(div);

  const ttl = Math.max(1200, Math.min(20000, Number(ttlMs) || 5000));
  const kill = () => {
    div.classList.add("is-leaving");
    setTimeout(() => {
      try {
        div.remove();
      } catch {}
    }, 220);
  };
  const timer = setTimeout(kill, ttl);
  div.addEventListener("click", () => {
    clearTimeout(timer);
    kill();
  });
}

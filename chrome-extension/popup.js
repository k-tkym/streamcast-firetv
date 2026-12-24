// StreamCast popup (generic core — no site-specific code).
//
// - Lists stream URLs detected in the current tab (background.js) and
//   sends the clicked one to the Fire TV app.
// - If an installed declarative plugin matches the tab URL, offers a
//   one-click resolve+play button (see plugin-engine.js).

const $ = (id) => document.getElementById(id);
let activeTab = null;

function setStatus(el, text, kind) {
  el.textContent = text;
  el.className = "status" + (kind ? " " + kind : "");
}

function baseUrl() {
  const ip = $("ip").value.trim();
  const port = $("port").value.trim() || "8765";
  if (!ip) throw new Error("Fire TVのIPアドレスを入力してください");
  return `http://${ip}:${port}`;
}

async function saveSettings() {
  await chrome.storage.local.set({
    fireTvIp: $("ip").value.trim(),
    fireTvPort: $("port").value.trim() || "8765",
    quality: $("quality").value,
  });
}

async function fetchJson(url, options, timeoutMs = 6000) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  try {
    const res = await fetch(url, { ...options, signal: ctrl.signal });
    const text = await res.text();
    let json = null;
    try { json = JSON.parse(text); } catch (e) { /* non-JSON */ }
    if (!res.ok) {
      throw new Error((json && json.error) || `HTTP ${res.status}`);
    }
    return json;
  } finally {
    clearTimeout(timer);
  }
}

async function sendPlay(payload) {
  await saveSettings();
  const json = await fetchJson(`${baseUrl()}/play`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(payload),
  });
  if (!json || json.ok !== true) {
    throw new Error((json && json.error) || "Fire TV側でエラーになりました");
  }
}

function typeFromUrl(url) {
  const path = url.split("?")[0].toLowerCase();
  if (path.endsWith(".m3u8")) return "hls";
  if (path.endsWith(".mpd")) return "dash";
  return "mp4";
}

function shorten(url) {
  try {
    const u = new URL(url);
    const path = u.pathname.length > 42 ? "…" + u.pathname.slice(-41) : u.pathname;
    return u.host + path;
  } catch (e) {
    return url.slice(0, 60);
  }
}

async function playGeneric(url, type) {
  const status = $("status");
  setStatus(status, "送信中…");
  try {
    await sendPlay({
      title: (activeTab && activeTab.title) || "",
      url,
      type: type || typeFromUrl(url),
    });
    setStatus(status, "Fire TVで再生を開始しました", "ok");
  } catch (e) {
    setStatus(status, `送信できませんでした: ${e.message}（Fire TVでStreamCastアプリを開いていますか？）`, "err");
  }
}

// -------------------------------------------------------------- Plugins

let matchedPlugin = null;

async function findMatchedPlugin() {
  if (!activeTab || !activeTab.url) return null;
  const data = await chrome.storage.local.get("plugins");
  const entries = Array.isArray(data.plugins) ? data.plugins : [];
  for (const entry of entries) {
    if (entry.enabled === false) continue;
    if (window.StreamCastPlugin.matchPlugin(entry.plugin, activeTab.url)) {
      return entry.plugin;
    }
  }
  return null;
}

async function playViaPlugin(plugin) {
  const status = $("status");
  setStatus(status, `${plugin.name} の配信情報を取得中…`);
  try {
    const result = await window.StreamCastPlugin.resolvePlugin(
      plugin,
      activeTab.url,
      (url) => fetchJson(url)
    );
    await sendPlay({
      title: result.title || (activeTab && activeTab.title) || plugin.name,
      urls: result.urls,
      quality: $("quality").value,
    });
    setStatus(status, "Fire TVで再生を開始しました（リモコン上下で画質切替）", "ok");
  } catch (e) {
    setStatus(status, `エラー: ${e.message}`, "err");
  }
}

// --------------------------------------------------------------- Popup

async function renderCandidates() {
  const listEl = $("candidateList");
  listEl.innerHTML = "";
  let candidates = [];
  if (activeTab && typeof activeTab.id === "number") {
    try {
      const res = await chrome.runtime.sendMessage({
        type: "getCandidates",
        tabId: activeTab.id,
      });
      candidates = (res && res.candidates) || [];
    } catch (e) { /* service worker asleep; show empty */ }
  }
  // Prefer likely master playlists (adaptive quality) over variants.
  const masterScore = (c) =>
    /(master|abr|index|playlist)/i.test(c.url.split("?")[0]) ? 0 : 1;
  candidates.sort((a, b) => masterScore(a) - masterScore(b) || b.ts - a.ts);
  $("noCandidates").style.display = candidates.length ? "none" : "block";
  for (const c of candidates) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "candidate";
    btn.title = c.url;
    const badge = document.createElement("span");
    badge.className = `badge ${c.type}`;
    badge.textContent = c.type.toUpperCase();
    const label = document.createElement("span");
    label.className = "url";
    label.textContent = shorten(c.url);
    btn.append(badge, label);
    btn.addEventListener("click", () => playGeneric(c.url, c.type));
    listEl.appendChild(btn);
  }
}

async function init() {
  const settings = await chrome.storage.local.get(["fireTvIp", "fireTvPort", "quality"]);
  if (settings.fireTvIp) $("ip").value = settings.fireTvIp;
  if (settings.fireTvPort) $("port").value = settings.fireTvPort;
  if (settings.quality) $("quality").value = settings.quality;

  const tabs = await chrome.tabs.query({ active: true, currentWindow: true });
  activeTab = tabs[0] || null;

  matchedPlugin = await findMatchedPlugin();
  if (matchedPlugin) {
    $("pluginBox").classList.remove("hidden");
    $("pluginTitle").textContent = matchedPlugin.name;
    $("pluginPlayBtn").addEventListener("click", () => playViaPlugin(matchedPlugin));
  }

  await renderCandidates();

  $("pingBtn").addEventListener("click", async () => {
    const el = $("connStatus");
    setStatus(el, "接続テスト中…");
    try {
      await saveSettings();
      const json = await fetchJson(`${baseUrl()}/ping`, {}, 4000);
      if (json && json.ok && json.app === "streamcast") {
        setStatus(el, "接続OK（StreamCastアプリ応答あり）", "ok");
      } else {
        setStatus(el, "応答はありましたがStreamCastではないようです", "err");
      }
    } catch (e) {
      setStatus(el, `接続できません: ${e.message}（同じLANか、アプリが開いているか確認してください）`, "err");
    }
  });

  $("manualPlayBtn").addEventListener("click", () => {
    const url = $("manualUrl").value.trim();
    if (!url) {
      setStatus($("status"), "URLを入力してください", "err");
      return;
    }
    playGeneric(url, typeFromUrl(url));
  });

  $("stopBtn").addEventListener("click", async () => {
    const status = $("status");
    try {
      await saveSettings();
      await fetchJson(`${baseUrl()}/stop`, { method: "POST" }, 4000);
      setStatus(status, "停止しました", "ok");
    } catch (e) {
      setStatus(status, `停止できませんでした: ${e.message}`, "err");
    }
  });

  $("optionsBtn").addEventListener("click", () => chrome.runtime.openOptionsPage());

  for (const id of ["ip", "port", "quality"]) {
    $(id).addEventListener("change", saveSettings);
  }
}

document.addEventListener("DOMContentLoaded", init);

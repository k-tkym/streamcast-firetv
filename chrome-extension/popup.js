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


// ------------------------------------------------------------- Discovery
// Chrome extensions cannot send mDNS/UDP multicast, so discovery is a
// LAN scan: probe GET /ping on port 8765 across likely /24 subnets and
// keep only hosts that answer as StreamCast. Runs only on button click.

async function probeHost(ip, port) {
  try {
    const json = await fetchJson(`http://${ip}:${port}/ping`, {}, 700);
    return json && json.ok && json.app === "streamcast" ? ip : null;
  } catch (e) {
    return null;
  }
}

async function scanSubnet(prefix, port, onProgress) {
  const hosts = [];
  for (let i = 1; i <= 254; i++) hosts.push(`${prefix}.${i}`);
  let idx = 0;
  const found = [];
  async function worker() {
    while (idx < hosts.length) {
      const ip = hosts[idx++];
      const hit = await probeHost(ip, port);
      if (hit) found.push(hit);
      if (onProgress) onProgress(idx, hosts.length);
    }
  }
  await Promise.all(Array.from({ length: 32 }, worker));
  return found;
}

async function discoverFireTv() {
  const el = $("connStatus");
  const port = $("port").value.trim() || "8765";
  const prefixes = [];
  const current = $("ip").value.trim();
  const m = current.match(/^(\d+\.\d+\.\d+)\.\d+$/);
  if (m) prefixes.push(m[1]);
  for (const p of ["192.168.0", "192.168.1", "192.168.10", "192.168.11",
                   "192.168.2", "192.168.100", "10.0.0", "172.16.0"]) {
    if (!prefixes.includes(p)) prefixes.push(p);
  }
  $("discoverBtn").disabled = true;
  try {
    for (const prefix of prefixes) {
      setStatus(el, `探索中… ${prefix}.0/24`);
      const found = await scanSubnet(prefix, port);
      if (found.length) {
        $("ip").value = found[0];
        await saveSettings();
        setStatus(el, `見つかりました: ${found.join(", ")}`, "ok");
        return;
      }
    }
    setStatus(el, "見つかりませんでした（Fire TVでStreamCastアプリを開いていますか？）", "err");
  } finally {
    $("discoverBtn").disabled = false;
  }
}

// --------------------------------------------------------------- Popup

// --------------------------------------------------------- Stream info
// Quality metadata (resolution/bitrate) declared by HLS master
// playlists and DASH manifests. Fetched asynchronously after the
// candidate list renders so it never blocks the popup; any failure
// (network, non-manifest body, media playlist) just leaves the row
// without a quality line. No credentials are sent.

const streamInfoCache = new Map();

async function fetchStreamInfo(candidate) {
  if (candidate.type !== "hls" && candidate.type !== "dash") return null;
  if (streamInfoCache.has(candidate.url)) return streamInfoCache.get(candidate.url);
  const promise = (async () => {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 4000);
    try {
      const res = await fetch(candidate.url, {
        credentials: "omit",
        signal: ctrl.signal,
      });
      if (!res.ok) return null;
      const text = await res.text();
      const parsed = window.StreamCastStreamInfo.parseManifest(text, candidate.type);
      return window.StreamCastStreamInfo.summarize(parsed.variants);
    } catch (e) {
      return null;
    } finally {
      clearTimeout(timer);
    }
  })();
  streamInfoCache.set(candidate.url, promise);
  return promise;
}

// Fill quality lines with a small concurrency cap so a tab full of
// candidates does not fire 20 manifest requests at once.
async function fillStreamInfo(jobs) {
  let idx = 0;
  async function worker() {
    while (idx < jobs.length) {
      const job = jobs[idx++];
      const summary = await fetchStreamInfo(job.candidate);
      if (!summary || !job.el.isConnected) continue;
      job.el.textContent = summary.label;
      job.el.classList.remove("hidden");
      job.btn.title = `${job.candidate.url}\n${summary.detail}`;
    }
  }
  await Promise.all(Array.from({ length: Math.min(4, jobs.length) }, worker));
}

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
  const infoJobs = [];
  for (const c of candidates) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "candidate";
    btn.title = c.url;
    const badge = document.createElement("span");
    badge.className = `badge ${c.type}`;
    badge.textContent = c.type.toUpperCase();
    const main = document.createElement("span");
    main.className = "main";
    const label = document.createElement("span");
    label.className = "url";
    label.textContent = shorten(c.url);
    const quality = document.createElement("span");
    quality.className = "quality hidden";
    main.append(label, quality);
    btn.append(badge, main);
    btn.addEventListener("click", () => playGeneric(c.url, c.type));
    listEl.appendChild(btn);
    if (c.type === "hls" || c.type === "dash") {
      infoJobs.push({ candidate: c, el: quality, btn });
    }
  }
  // Fire and forget: quality lines fill in as manifests arrive.
  fillStreamInfo(infoJobs);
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

  $("discoverBtn").addEventListener("click", discoverFireTv);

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

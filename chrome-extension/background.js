// StreamCast background service worker.
//
// Observes network requests (observation only, nothing is blocked or
// modified) and remembers candidate video-stream URLs per tab:
//   .m3u8 -> HLS, .mpd -> DASH, .mp4/.webm/.m4v -> direct video.
// Also catches stream URLs served without a telling extension by looking
// at the response Content-Type.
//
// Data stays in chrome.storage.session (cleared when the browser closes)
// and is only ever sent to the user's Fire TV on the LAN when they click.

const MAX_PER_TAB = 20;
const SESSION_KEY = "candidatesByTab";

function classifyByUrl(url) {
  let path;
  try {
    path = new URL(url).pathname.toLowerCase();
  } catch (e) {
    return null;
  }
  if (path.endsWith(".m3u8")) return "hls";
  if (path.endsWith(".mpd")) return "dash";
  if (path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".webm")) return "mp4";
  return null;
}

function classifyByContentType(contentType) {
  if (!contentType) return null;
  const ct = contentType.toLowerCase();
  if (ct.includes("mpegurl") || ct.includes("vnd.apple.mpegurl")) return "hls";
  if (ct.includes("dash+xml")) return "dash";
  if (ct.startsWith("video/mp4") || ct.startsWith("video/webm")) return "mp4";
  return null;
}

async function loadAll() {
  const data = await chrome.storage.session.get(SESSION_KEY);
  return data[SESSION_KEY] || {};
}

async function saveAll(all) {
  await chrome.storage.session.set({ [SESSION_KEY]: all });
}

// Serialize read-modify-write cycles so concurrent requests don't clobber.
let queue = Promise.resolve();
function enqueue(fn) {
  queue = queue.then(fn, fn);
  return queue;
}

function record(tabId, url, type) {
  if (tabId < 0 || !url || !type) return;
  enqueue(async () => {
    const all = await loadAll();
    const list = all[tabId] || [];
    const existing = list.findIndex((c) => c.url === url);
    if (existing >= 0) list.splice(existing, 1);
    list.unshift({ url, type, ts: Date.now() });
    all[tabId] = list.slice(0, MAX_PER_TAB);
    await saveAll(all);
    updateBadge(tabId, all[tabId].length);
  });
}

function updateBadge(tabId, count) {
  chrome.action.setBadgeText({ tabId, text: count ? String(count) : "" }).catch(() => {});
  chrome.action.setBadgeBackgroundColor({ tabId, color: "#3896ff" }).catch(() => {});
}

chrome.webRequest.onBeforeRequest.addListener(
  (details) => {
    const type = classifyByUrl(details.url);
    if (type) record(details.tabId, details.url, type);
  },
  { urls: ["<all_urls>"] }
);

chrome.webRequest.onHeadersReceived.addListener(
  (details) => {
    if (classifyByUrl(details.url)) return; // already recorded
    const header = (details.responseHeaders || []).find(
      (h) => h.name.toLowerCase() === "content-type"
    );
    const type = header ? classifyByContentType(header.value) : null;
    if (type) record(details.tabId, details.url, type);
  },
  { urls: ["<all_urls>"] },
  ["responseHeaders"]
);

// A fresh page load invalidates previously detected streams for that tab.
chrome.tabs.onUpdated.addListener((tabId, changeInfo) => {
  if (changeInfo.status === "loading" && changeInfo.url) {
    enqueue(async () => {
      const all = await loadAll();
      if (all[tabId]) {
        delete all[tabId];
        await saveAll(all);
      }
      updateBadge(tabId, 0);
    });
  }
});

chrome.tabs.onRemoved.addListener((tabId) => {
  enqueue(async () => {
    const all = await loadAll();
    if (all[tabId]) {
      delete all[tabId];
      await saveAll(all);
    }
  });
});

// Popup asks for the candidate list of a tab.
chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  if (msg && msg.type === "getCandidates" && typeof msg.tabId === "number") {
    loadAll().then((all) => sendResponse({ candidates: all[msg.tabId] || [] }));
    return true; // async response
  }
  return false;
});

// StreamCast plugin management (options page).
// Plugins are declarative JSON only; see plugin-engine.js and README.

const $ = (id) => document.getElementById(id);
const { validatePlugin, pluginHosts } = window.StreamCastPlugin;

let pendingPlugin = null;

function setStatus(text, kind) {
  const el = $("importStatus");
  el.textContent = text;
  el.className = "status" + (kind ? " " + kind : "");
}

async function loadPlugins() {
  const data = await chrome.storage.local.get("plugins");
  return Array.isArray(data.plugins) ? data.plugins : [];
}

async function savePlugins(plugins) {
  await chrome.storage.local.set({ plugins });
}

async function renderList() {
  const plugins = await loadPlugins();
  const listEl = $("pluginList");
  listEl.innerHTML = "";
  $("noPlugins").style.display = plugins.length ? "none" : "block";

  for (const entry of plugins) {
    const p = entry.plugin;
    const row = document.createElement("div");
    row.className = "plugin";

    const info = document.createElement("div");
    info.className = "info";
    const name = document.createElement("div");
    name.className = "name";
    name.textContent = `${p.name}${p.version ? ` v${p.version}` : ""}`;
    const meta = document.createElement("div");
    meta.className = "meta";
    const patterns = (p.match || [])
      .map((m) => (typeof m === "string" ? m : m.pattern))
      .join(", ");
    meta.textContent = `id: ${p.id} / 対象: ${patterns} / 接続先: ${pluginHosts(p).join(", ")}`;
    info.append(name, meta);

    const toggleLabel = document.createElement("label");
    const toggle = document.createElement("input");
    toggle.type = "checkbox";
    toggle.checked = entry.enabled !== false;
    toggle.addEventListener("change", async () => {
      const all = await loadPlugins();
      const target = all.find((e) => e.plugin.id === p.id);
      if (target) {
        target.enabled = toggle.checked;
        await savePlugins(all);
      }
    });
    toggleLabel.append(toggle, document.createTextNode(" 有効"));

    const del = document.createElement("button");
    del.type = "button";
    del.className = "danger";
    del.textContent = "削除";
    del.addEventListener("click", async () => {
      const all = (await loadPlugins()).filter((e) => e.plugin.id !== p.id);
      await savePlugins(all);
      setStatus(`「${p.name}」を削除しました`, "ok");
      renderList();
    });

    row.append(info, toggleLabel, del);
    listEl.appendChild(row);
  }
}

function beginImport(text) {
  $("consentBox").classList.add("hidden");
  pendingPlugin = null;
  let obj;
  try {
    obj = JSON.parse(text);
  } catch (e) {
    setStatus(`JSONとして読み取れませんでした: ${e.message}`, "err");
    return;
  }
  const errors = validatePlugin(obj);
  if (errors.length) {
    setStatus("プラグインの形式が正しくありません:\n- " + errors.join("\n- "), "err");
    return;
  }
  pendingPlugin = obj;
  const hosts = pluginHosts(obj);
  $("consentText").textContent =
    `「${obj.name}」を追加します。このプラグインは、ポップアップで実行ボタンを押したときに ` +
    `${hosts.join(", ")} へアクセスして再生URLを取得します。実行コードは含まれません。`;
  $("consentBox").classList.remove("hidden");
  setStatus("");
}

async function confirmImport() {
  if (!pendingPlugin) return;
  const plugins = await loadPlugins();
  const idx = plugins.findIndex((e) => e.plugin.id === pendingPlugin.id);
  const entry = { plugin: pendingPlugin, enabled: true };
  if (idx >= 0) plugins[idx] = entry;
  else plugins.push(entry);
  await savePlugins(plugins);
  setStatus(`「${pendingPlugin.name}」を追加しました`, "ok");
  pendingPlugin = null;
  $("consentBox").classList.add("hidden");
  $("pasteInput").value = "";
  $("fileInput").value = "";
  renderList();
}

document.addEventListener("DOMContentLoaded", () => {
  renderList();

  $("importBtn").addEventListener("click", async () => {
    const file = $("fileInput").files[0];
    if (file) {
      beginImport(await file.text());
    } else if ($("pasteInput").value.trim()) {
      beginImport($("pasteInput").value);
    } else {
      setStatus("ファイルを選ぶか、JSONを貼り付けてください", "err");
    }
  });

  $("consentYes").addEventListener("click", confirmImport);
  $("consentNo").addEventListener("click", () => {
    pendingPlugin = null;
    $("consentBox").classList.add("hidden");
    setStatus("インポートをキャンセルしました");
  });
});

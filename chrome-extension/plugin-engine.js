// StreamCast plugin engine — declarative site adapters, no executable code.
//
// A plugin is a JSON document describing how to resolve stream URLs for a
// site whose player does not expose them in network traffic (e.g. WebRTC
// players). The engine only does three things:
//   1. match the tab URL against the plugin's pattern(s), capturing vars
//   2. fetch the declared URLs in order, saving fields from JSON responses
//   3. extract stream URLs from a saved list, labelling them by suffix
// Plugins run only when the user clicks, and only fetch URLs declared in
// the plugin itself. See README for the full format.
//
// This file is environment-agnostic (browser popup + Node tests).

(function (global) {
  "use strict";

  // ---------------------------------------------------------- validation

  function validatePlugin(obj) {
    const errors = [];
    if (!obj || typeof obj !== "object" || Array.isArray(obj)) {
      return ["プラグインはJSONオブジェクトである必要があります"];
    }
    if (!obj.id || typeof obj.id !== "string" || !/^[a-z0-9][a-z0-9-_]*$/i.test(obj.id)) {
      errors.push("id（英数字・ハイフン・アンダースコア）が必須です");
    }
    if (!obj.name || typeof obj.name !== "string") errors.push("name が必須です");
    if (!Array.isArray(obj.match) || obj.match.length === 0) {
      errors.push("match（URLパターンの配列）が必須です");
    } else {
      for (const m of obj.match) {
        const pattern = typeof m === "string" ? m : m && m.pattern;
        if (!pattern || typeof pattern !== "string") {
          errors.push("match の各要素には pattern が必要です");
        } else if (!/^https?:\/\//.test(pattern)) {
          errors.push(`match パターンは http(s):// で始まる必要があります: ${pattern}`);
        }
      }
    }
    const resolve = obj.resolve;
    if (!resolve || typeof resolve !== "object") {
      errors.push("resolve が必須です");
    } else {
      if (!Array.isArray(resolve.steps) || resolve.steps.length === 0) {
        errors.push("resolve.steps（1つ以上）が必須です");
      } else {
        resolve.steps.forEach((step, i) => {
          if (!step || typeof step.fetch !== "string" || !/^https?:\/\//.test(step.fetch)) {
            errors.push(`resolve.steps[${i}].fetch は http(s) URL が必須です`);
          }
          if (step && step.save !== undefined &&
              (typeof step.save !== "object" || step.save === null || Array.isArray(step.save))) {
            errors.push(`resolve.steps[${i}].save はオブジェクトである必要があります`);
          }
        });
      }
      const streams = resolve.streams;
      if (!streams || typeof streams !== "object" || typeof streams.from !== "string") {
        errors.push("resolve.streams.from が必須です");
      }
    }
    return errors;
  }

  /** Hostnames a plugin will contact (for the import-time consent display). */
  function pluginHosts(plugin) {
    const hosts = new Set();
    const add = (tpl) => {
      try {
        // Strip template placeholders before parsing.
        hosts.add(new URL(String(tpl).replace(/\{\{[^}]+\}\}/g, "x")).hostname);
      } catch (e) { /* ignore unparseable */ }
    };
    for (const m of plugin.match || []) add(typeof m === "string" ? m : m.pattern);
    for (const step of (plugin.resolve && plugin.resolve.steps) || []) add(step.fetch);
    return [...hosts];
  }

  // ------------------------------------------------------------- matching

  // Pattern syntax: literal URL with {name} capturing one path segment
  // ([^/?#]+) and {name...} capturing the rest. "*" matches anything.
  function matchPattern(pattern, url) {
    let regex = "^";
    let rest = pattern;
    const names = [];
    while (rest.length) {
      const brace = rest.indexOf("{");
      const star = rest.indexOf("*");
      let idx = -1;
      let kind = null;
      if (brace >= 0 && (star < 0 || brace < star)) { idx = brace; kind = "capture"; }
      else if (star >= 0) { idx = star; kind = "star"; }
      if (idx < 0) {
        regex += escapeRegExp(rest);
        break;
      }
      regex += escapeRegExp(rest.slice(0, idx));
      rest = rest.slice(idx);
      if (kind === "star") {
        regex += ".*";
        rest = rest.slice(1);
      } else {
        const end = rest.indexOf("}");
        if (end < 0) return null;
        let name = rest.slice(1, end);
        let greedy = false;
        if (name.endsWith("...")) {
          greedy = true;
          name = name.slice(0, -3);
        }
        if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(name)) return null;
        names.push(name);
        regex += greedy ? "(.+)" : "([^/?#]+)";
        rest = rest.slice(end + 1);
      }
    }
    regex += "$";
    const m = new RegExp(regex).exec(url);
    if (!m) return null;
    const vars = {};
    names.forEach((name, i) => {
      try { vars[name] = decodeURIComponent(m[i + 1]); }
      catch (e) { vars[name] = m[i + 1]; }
    });
    return vars;
  }

  function escapeRegExp(s) {
    return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  }

  /** Returns captured vars if the plugin matches this URL, else null. */
  function matchPlugin(plugin, url) {
    for (const m of plugin.match || []) {
      const pattern = typeof m === "string" ? m : m.pattern;
      if (!pattern) continue;
      const vars = matchPattern(pattern, url);
      if (vars) return vars;
    }
    return null;
  }

  // ---------------------------------------------------------- templating

  function substitute(template, vars) {
    return String(template).replace(/\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}/g, (whole, name) => {
      if (!(name in vars)) throw new Error(`変数 ${name} が未定義です`);
      return encodeURIComponent(String(vars[name]));
    });
  }

  // JSONPath-lite: $.a.b, $.a[0].b, $ alone.
  function jsonPath(obj, path) {
    if (path === "$") return obj;
    if (!path.startsWith("$.")) throw new Error(`不正なJSONPath: ${path}`);
    let cur = obj;
    for (const part of path.slice(2).split(".")) {
      const m = part.match(/^([A-Za-z0-9_]+)((?:\[\d+\])*)$/);
      if (!m) throw new Error(`不正なJSONPath: ${path}`);
      if (cur == null) return undefined;
      cur = cur[m[1]];
      const indexes = m[2].match(/\d+/g) || [];
      for (const i of indexes) {
        if (cur == null) return undefined;
        cur = cur[Number(i)];
      }
    }
    return cur;
  }

  // ------------------------------------------------------------- resolve

  /**
   * Run a plugin against a tab URL.
   * fetchFn(url) must resolve to parsed JSON.
   * Returns { title, urls: {label: url, ...} }.
   */
  async function resolvePlugin(plugin, tabUrl, fetchFn) {
    const vars = matchPlugin(plugin, tabUrl);
    if (!vars) throw new Error("このプラグインは現在のURLに一致しません");

    for (const step of plugin.resolve.steps) {
      const url = substitute(step.fetch, vars);
      const json = await fetchFn(url);
      if (step.save) {
        for (const [name, path] of Object.entries(step.save)) {
          vars[name] = jsonPath(json, path);
        }
      }
      if (step.require) {
        for (const [name, expected] of Object.entries(step.require)) {
          if (vars[name] !== expected) {
            throw new Error(step.error || `条件を満たしていません: ${name}`);
          }
        }
      }
    }

    const spec = plugin.resolve.streams;
    // `from` is either "{{var}}" referencing a saved list, or a JSONPath
    // evaluated against the last response — we support the {{var}} form.
    const fromMatch = String(spec.from).match(/^\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}$/);
    if (!fromMatch) throw new Error("resolve.streams.from は {{変数}} 形式である必要があります");
    const list = vars[fromMatch[1]];
    if (!Array.isArray(list)) throw new Error("ストリーム一覧を取得できませんでした");

    const urlField = spec.urlField || "url";
    const labelField = spec.labelField || null;
    const labelBySuffix = spec.labelBySuffix || {};
    const urls = {};

    for (const entry of list) {
      const url = typeof entry === "string" ? entry : entry && entry[urlField];
      if (!url || typeof url !== "string") continue;
      // Skip non-HTTP entries (e.g. webrtc:// variants that some APIs
      // list before the HLS ones with the same quality suffixes).
      if (!/^https?:\/\//i.test(url)) continue;
      let label = null;
      const pathOnly = url.split("?")[0];
      for (const [suffix, name] of Object.entries(labelBySuffix)) {
        if (pathOnly.includes(suffix)) { label = name; break; }
      }
      if (!label && labelField && entry && typeof entry === "object") {
        const raw = entry[labelField];
        if (raw != null && String(raw) !== "") label = String(raw);
      }
      if (!label) label = "abr";
      if (!urls[label]) urls[label] = url;
    }

    if (Object.keys(urls).length === 0) {
      throw new Error("再生URLを取得できませんでした");
    }
    return { title: vars.title ? String(vars.title) : plugin.name, urls };
  }

  const api = { validatePlugin, pluginHosts, matchPlugin, matchPattern, resolvePlugin, jsonPath };
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  global.StreamCastPlugin = api;
})(typeof self !== "undefined" ? self : this);

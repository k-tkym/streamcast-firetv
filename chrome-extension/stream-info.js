// StreamCast stream-info — quality metadata from HLS/DASH manifests.
//
// Parses only what a manifest actually declares (no guessing from URLs):
//   - HLS master playlist: #EXT-X-STREAM-INF RESOLUTION / BANDWIDTH /
//     AVERAGE-BANDWIDTH / FRAME-RATE / CODECS
//   - DASH MPD: video AdaptationSet / Representation width / height /
//     bandwidth / frameRate / codecs
// A media playlist (segments only) yields no variants, so the popup
// simply shows nothing extra for it.
//
// This file is environment-agnostic (browser popup + Node tests).

(function (global) {
  "use strict";

  // ------------------------------------------------------------- helpers

  function toInt(v) {
    if (v == null || v === "") return null;
    const n = Number(v);
    return Number.isFinite(n) && n > 0 ? Math.round(n) : null;
  }

  function toFloat(v) {
    if (v == null || v === "") return null;
    const n = Number(v);
    return Number.isFinite(n) && n > 0 ? n : null;
  }

  // frameRate may be "30000/1001" in DASH manifests.
  function parseFrameRate(v) {
    if (v == null || v === "") return null;
    const s = String(v).trim();
    const m = s.match(/^(\d+(?:\.\d+)?)\s*\/\s*(\d+(?:\.\d+)?)$/);
    if (m) {
      const fps = Number(m[1]) / Number(m[2]);
      return Number.isFinite(fps) && fps > 0 ? fps : null;
    }
    return toFloat(s);
  }

  // ------------------------------------------------------------ HLS master

  // Attribute list parser that respects quoted values containing commas
  // (CODECS="avc1.640028,mp4a.40.2").
  function parseAttributeList(s) {
    const attrs = {};
    let i = 0;
    while (i < s.length) {
      const eq = s.indexOf("=", i);
      if (eq < 0) break;
      const key = s.slice(i, eq).trim().toUpperCase();
      let value;
      if (s[eq + 1] === '"') {
        const end = s.indexOf('"', eq + 2);
        if (end < 0) break;
        value = s.slice(eq + 2, end);
        i = end + 1;
        if (s[i] === ",") i++;
      } else {
        const end = s.indexOf(",", eq + 1);
        if (end < 0) {
          value = s.slice(eq + 1).trim();
          i = s.length;
        } else {
          value = s.slice(eq + 1, end).trim();
          i = end + 1;
        }
      }
      if (key) attrs[key] = value;
    }
    return attrs;
  }

  /**
   * Parse an HLS playlist text.
   * Returns { kind: "master"|"media"|"unknown", variants: [...] }.
   * Each variant: { width, height, bandwidth, averageBandwidth,
   *                 frameRate, codecs } (missing fields are null).
   */
  function parseHls(text) {
    const variants = [];
    let sawSegment = false;
    for (const rawLine of String(text || "").split(/\r?\n/)) {
      const line = rawLine.trim();
      if (line.startsWith("#EXT-X-STREAM-INF:")) {
        const attrs = parseAttributeList(line.slice("#EXT-X-STREAM-INF:".length));
        let width = null;
        let height = null;
        const res = (attrs.RESOLUTION || "").match(/^(\d+)x(\d+)$/i);
        if (res) {
          width = toInt(res[1]);
          height = toInt(res[2]);
        }
        variants.push({
          width,
          height,
          bandwidth: toInt(attrs.BANDWIDTH),
          averageBandwidth: toInt(attrs["AVERAGE-BANDWIDTH"]),
          frameRate: parseFrameRate(attrs["FRAME-RATE"]),
          codecs: attrs.CODECS || null,
        });
      } else if (line.startsWith("#EXTINF")) {
        sawSegment = true;
      }
    }
    const kind = variants.length ? "master" : sawSegment ? "media" : "unknown";
    return { kind, variants: sortVariants(variants) };
  }

  // ----------------------------------------------------------------- DASH

  function parseXmlAttrs(s) {
    const attrs = {};
    const re = /([A-Za-z_][\w.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
    let m;
    while ((m = re.exec(s)) !== null) {
      attrs[m[1]] = m[2] !== undefined ? m[2] : m[3];
    }
    return attrs;
  }

  /**
   * Parse a DASH MPD text (regex-based; no DOM needed).
   * Returns { kind: "dash", variants: [...] } with video representations
   * only. width/height/frameRate/codecs fall back to the AdaptationSet.
   */
  function parseDash(text) {
    const variants = [];
    const xml = String(text || "");
    // Split into AdaptationSet blocks; a bare Representation outside any
    // set is handled by treating the whole document as one block.
    const blocks = [];
    const setRe = /<AdaptationSet\b([^>]*)>([\s\S]*?)<\/AdaptationSet>/g;
    let sm;
    while ((sm = setRe.exec(xml)) !== null) {
      blocks.push({ attrs: parseXmlAttrs(sm[1]), body: sm[2] });
    }
    if (!blocks.length) blocks.push({ attrs: {}, body: xml });

    for (const block of blocks) {
      const set = block.attrs;
      const setMime = (set.mimeType || "").toLowerCase();
      const setType = (set.contentType || "").toLowerCase();
      const repRe = /<Representation\b([^>]*?)(?:\/>|>)/g;
      let rm;
      while ((rm = repRe.exec(block.body)) !== null) {
        const rep = parseXmlAttrs(rm[1]);
        const mime = (rep.mimeType || setMime || "").toLowerCase();
        const width = toInt(rep.width != null ? rep.width : set.width);
        const height = toInt(rep.height != null ? rep.height : set.height);
        const isVideo =
          mime.startsWith("video/") ||
          setType === "video" ||
          (width != null && height != null && !mime.startsWith("audio/") && setType !== "audio");
        if (!isVideo) continue;
        variants.push({
          width,
          height,
          bandwidth: toInt(rep.bandwidth),
          averageBandwidth: null,
          frameRate: parseFrameRate(rep.frameRate != null ? rep.frameRate : set.frameRate),
          codecs: rep.codecs || set.codecs || null,
        });
      }
    }
    return { kind: "dash", variants: sortVariants(variants) };
  }

  // ------------------------------------------------------------ formatting

  function sortVariants(variants) {
    return variants.slice().sort((a, b) => {
      const ah = a.height || 0;
      const bh = b.height || 0;
      if (bh !== ah) return bh - ah;
      return (b.bandwidth || 0) - (a.bandwidth || 0);
    });
  }

  function formatBitrate(bps) {
    if (!bps) return null;
    if (bps >= 1000000) {
      const mbps = bps / 1000000;
      return `${mbps >= 10 ? mbps.toFixed(0) : mbps.toFixed(1)}Mbps`;
    }
    return `${Math.round(bps / 1000)}kbps`;
  }

  function formatVariant(v) {
    const parts = [];
    if (v.height) parts.push(`${v.height}p`);
    else if (v.width) parts.push(`${v.width}w`);
    const rate = formatBitrate(v.bandwidth || v.averageBandwidth);
    if (rate) parts.push(rate);
    if (v.frameRate && v.frameRate >= 48) parts.push(`${Math.round(v.frameRate)}fps`);
    return parts.join("・");
  }

  /**
   * Summarize variants for a candidate row.
   * Returns null when there is nothing declared to show, else
   * { label, detail } where label is e.g. "1080p・6.0Mbps（4画質）"
   * and detail lists every variant, one per line.
   */
  function summarize(variants) {
    const usable = (variants || []).filter(
      (v) => v && (v.height || v.width || v.bandwidth || v.averageBandwidth)
    );
    if (!usable.length) return null;
    const sorted = sortVariants(usable);
    const top = formatVariant(sorted[0]);
    if (!top) return null;
    // Distinct heights (or widths) count as the quality steps; fall back
    // to the variant count when no resolution is declared.
    const steps = new Set(
      sorted.map((v) => v.height || v.width).filter((x) => x != null)
    );
    const count = steps.size || sorted.length;
    const label = count > 1 ? `${top}（${count}画質）` : top;
    const detail = sorted
      .map((v) => {
        const base = formatVariant(v);
        const res = v.width && v.height ? ` ${v.width}x${v.height}` : "";
        const codecs = v.codecs ? ` [${v.codecs}]` : "";
        return base + res + codecs;
      })
      .join("\n");
    return { label, detail, count };
  }

  /** Parse a manifest body by candidate type ("hls" | "dash"). */
  function parseManifest(text, type) {
    if (type === "dash") return parseDash(text);
    if (type === "hls") return parseHls(text);
    return { kind: "unknown", variants: [] };
  }

  const api = {
    parseHls,
    parseDash,
    parseManifest,
    summarize,
    formatVariant,
    formatBitrate,
    parseAttributeList,
  };
  if (typeof module !== "undefined" && module.exports) module.exports = api;
  global.StreamCastStreamInfo = api;
})(typeof self !== "undefined" ? self : this);

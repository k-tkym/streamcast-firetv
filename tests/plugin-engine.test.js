// Node tests for the declarative plugin engine.
// Run: node tests/plugin-engine.test.js
"use strict";

const assert = require("assert");
const engine = require("../chrome-extension/plugin-engine.js");

// Inline example plugin fixture.
const example = {
  id: "example",
  name: "Example",
  version: "1.0.0",
  match: [{ pattern: "https://example.com/watch/{video_id}" }],
  resolve: {
    steps: [
      {
        fetch: "https://example.com/api/video/status?id={{video_id}}",
        save: { stream_id: "$.stream_id", is_live: "$.is_live", title: "$.title" },
        require: { is_live: true },
        error: "配信中ではありません",
      },
      {
        fetch: "https://example.com/api/video/streams?id={{stream_id}}",
        save: { list: "$.streaming_url_list" },
      },
    ],
    streams: {
      from: "{{list}}",
      urlField: "url",
      labelField: "label",
      labelBySuffix: { _abr: "abr", _ss: "1080", _mm: "360", _ll: "144" },
    },
  },
};

async function main() {
  // --- validation: example plugin is valid
  assert.deepStrictEqual(engine.validatePlugin(example), []);

  // --- validation: bad inputs are rejected
  assert.ok(engine.validatePlugin(null).length > 0);
  assert.ok(engine.validatePlugin({}).length >= 3);
  assert.ok(engine.validatePlugin({ id: "x", name: "X", match: [], resolve: {} }).length > 0);
  const badFetch = JSON.parse(JSON.stringify(example));
  badFetch.resolve.steps[0].fetch = "javascript:alert(1)";
  assert.ok(engine.validatePlugin(badFetch).some((e) => e.includes("fetch")));
  const badId = JSON.parse(JSON.stringify(example));
  badId.id = "bad id!";
  assert.ok(engine.validatePlugin(badId).some((e) => e.includes("id")));

  // --- hosts for consent display
  assert.deepStrictEqual(engine.pluginHosts(example), ["example.com"]);

  // --- matching / captures
  assert.deepStrictEqual(
    engine.matchPlugin(example, "https://example.com/watch/abc123"),
    { video_id: "abc123" }
  );
  assert.strictEqual(engine.matchPlugin(example, "https://example.com/"), null);
  assert.strictEqual(
    engine.matchPlugin(example, "https://other.example.net/watch/abc123"),
    null
  );

  // --- resolve with mocked API responses
  const calls = [];
  const mockFetch = async (url) => {
    calls.push(url);
    if (url.includes("/api/video/status")) {
      assert.ok(url.includes("id=abc123"));
      return { stream_id: 42, is_live: true, title: "テスト配信" };
    }
    if (url.includes("/api/video/streams")) {
      assert.ok(url.includes("id=42"));
      return {
        streaming_url_list: [
          // Non-HTTP(S) variants (e.g. WebRTC) must be skipped.
          { url: "webrtc://cdn.example.com/live/abc_main_ss", label: "1080p" },
          { url: "webrtc://cdn.example.com/live/abc_main_mm", label: "360p" },
          { url: "https://cdn.example.com/live/abc_main_ll.m3u8", label: "144p" },
          { url: "https://cdn.example.com/live/abc_main_mm.m3u8", label: "360p" },
          { url: "https://cdn.example.com/live/abc_main_ss.m3u8", label: "1080p" },
          { url: "https://cdn.example.com/live/abc_main_abr202510.m3u8", label: "abr" },
        ],
      };
    }
    throw new Error("unexpected fetch: " + url);
  };

  const result = await engine.resolvePlugin(
    example,
    "https://example.com/watch/abc123",
    mockFetch
  );
  assert.strictEqual(result.title, "テスト配信");
  assert.deepStrictEqual(result.urls, {
    "144": "https://cdn.example.com/live/abc_main_ll.m3u8",
    "360": "https://cdn.example.com/live/abc_main_mm.m3u8",
    "1080": "https://cdn.example.com/live/abc_main_ss.m3u8",
    abr: "https://cdn.example.com/live/abc_main_abr202510.m3u8",
  });
  assert.strictEqual(calls.length, 2);

  // --- not live -> plugin error message
  await assert.rejects(
    engine.resolvePlugin(example, "https://example.com/watch/abc123", async () => ({
      stream_id: 1,
      is_live: false,
      title: "x",
    })),
    /配信中ではありません/
  );

  // --- label fallback when suffixes are unknown
  const generic = {
    id: "generic",
    name: "Generic",
    match: [{ pattern: "https://example.org/watch/{id}" }],
    resolve: {
      steps: [
        {
          fetch: "https://example.org/api?id={{id}}",
          save: { list: "$.data.streams", title: "$.data.title" },
        },
      ],
      streams: { from: "{{list}}", urlField: "src", labelField: "quality" },
    },
  };
  assert.deepStrictEqual(engine.validatePlugin(generic), []);
  const g = await engine.resolvePlugin(
    generic,
    "https://example.org/watch/42",
    async () => ({
      data: {
        title: "動画",
        streams: [
          { src: "https://cdn.example.org/a.m3u8", quality: "720" },
          { src: "https://cdn.example.org/b.m3u8" },
        ],
      },
    })
  );
  assert.deepStrictEqual(g.urls, {
    "720": "https://cdn.example.org/a.m3u8",
    abr: "https://cdn.example.org/b.m3u8",
  });

  console.log("plugin-engine tests: all passed");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});

// CI (.github/workflows/build.yml) currently runs only this file, and
// workflow files cannot be pushed through the connector, so chain the
// stream-info tests from here. Remove this once the workflow lists
// tests/stream-info.test.js as its own step.
require("./stream-info.test.js");

// Node tests for the declarative plugin engine.
// Run: node tests/plugin-engine.test.js
"use strict";

const assert = require("assert");
const fs = require("fs");
const path = require("path");
const engine = require("../chrome-extension/plugin-engine.js");

const showroom = JSON.parse(
  fs.readFileSync(path.join(__dirname, "../plugins/showroom.json"), "utf8")
);

async function main() {
  // --- validation: shipped plugin is valid
  assert.deepStrictEqual(engine.validatePlugin(showroom), []);

  // --- validation: bad inputs are rejected
  assert.ok(engine.validatePlugin(null).length > 0);
  assert.ok(engine.validatePlugin({}).length >= 3);
  assert.ok(engine.validatePlugin({ id: "x", name: "X", match: [], resolve: {} }).length > 0);
  const badFetch = JSON.parse(JSON.stringify(showroom));
  badFetch.resolve.steps[0].fetch = "javascript:alert(1)";
  assert.ok(engine.validatePlugin(badFetch).some((e) => e.includes("fetch")));
  const badId = JSON.parse(JSON.stringify(showroom));
  badId.id = "bad id!";
  assert.ok(engine.validatePlugin(badId).some((e) => e.includes("id")));

  // --- hosts for consent display
  assert.deepStrictEqual(engine.pluginHosts(showroom), ["www.showroom-live.com"]);

  // --- matching / captures
  assert.deepStrictEqual(
    engine.matchPlugin(showroom, "https://www.showroom-live.com/r/nekojita"),
    { url_key: "nekojita" }
  );
  assert.strictEqual(
    engine.matchPlugin(showroom, "https://www.showroom-live.com/"),
    null
  );
  assert.strictEqual(
    engine.matchPlugin(showroom, "https://example.com/r/nekojita"),
    null
  );

  // --- resolve with mocked API responses
  const calls = [];
  const mockFetch = async (url) => {
    calls.push(url);
    if (url.includes("/api/room/status")) {
      assert.ok(url.includes("room_url_key=nekojita"));
      return { room_id: 190685, is_live: true, room_name: "テストルーム" };
    }
    if (url.includes("/api/live/streaming_url")) {
      assert.ok(url.includes("room_id=190685"));
      return {
        streaming_url_list: [
          // WebRTC variants come first in the real API and must be skipped.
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
    showroom,
    "https://www.showroom-live.com/r/nekojita",
    mockFetch
  );
  assert.strictEqual(result.title, "テストルーム");
  assert.deepStrictEqual(result.urls, {
    "144": "https://cdn.example.com/live/abc_main_ll.m3u8",
    "360": "https://cdn.example.com/live/abc_main_mm.m3u8",
    "1080": "https://cdn.example.com/live/abc_main_ss.m3u8",
    abr: "https://cdn.example.com/live/abc_main_abr202510.m3u8",
  });
  assert.strictEqual(calls.length, 2);

  // --- not live -> plugin error message
  await assert.rejects(
    engine.resolvePlugin(showroom, "https://www.showroom-live.com/r/nekojita", async () => ({
      room_id: 1,
      is_live: false,
      room_name: "x",
    })),
    /配信中ではありません/
  );

  // --- label fallback when suffixes are unknown
  const generic = {
    id: "generic",
    name: "Generic",
    match: [{ pattern: "https://example.com/watch/{id}" }],
    resolve: {
      steps: [
        {
          fetch: "https://example.com/api?id={{id}}",
          save: { list: "$.data.streams", title: "$.data.title" },
        },
      ],
      streams: { from: "{{list}}", urlField: "src", labelField: "quality" },
    },
  };
  assert.deepStrictEqual(engine.validatePlugin(generic), []);
  const g = await engine.resolvePlugin(
    generic,
    "https://example.com/watch/42",
    async () => ({
      data: {
        title: "動画",
        streams: [
          { src: "https://cdn.example.com/a.m3u8", quality: "720" },
          { src: "https://cdn.example.com/b.m3u8" },
        ],
      },
    })
  );
  assert.deepStrictEqual(g.urls, {
    "720": "https://cdn.example.com/a.m3u8",
    abr: "https://cdn.example.com/b.m3u8",
  });

  console.log("plugin-engine tests: all passed");
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});

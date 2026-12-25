// Node tests for stream-info (HLS/DASH quality metadata parsing).
// Run: node tests/stream-info.test.js
"use strict";

const assert = require("assert");
const info = require("../chrome-extension/stream-info.js");

// ------------------------------------------------------------- HLS master

const master = [
  "#EXTM3U",
  "#EXT-X-VERSION:6",
  '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="Japanese",URI="https://example.com/audio.m3u8"',
  '#EXT-X-STREAM-INF:BANDWIDTH=200000,AVERAGE-BANDWIDTH=180000,RESOLUTION=256x144,CODECS="avc1.42c00c,mp4a.40.2",AUDIO="audio"',
  "https://example.com/live_144.m3u8",
  '#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,CODECS="avc1.4d401e,mp4a.40.2",AUDIO="audio"',
  "https://example.com/live_360.m3u8",
  '#EXT-X-STREAM-INF:BANDWIDTH=6000000,AVERAGE-BANDWIDTH=5500000,RESOLUTION=1920x1080,FRAME-RATE=59.940,CODECS="avc1.640028,mp4a.40.2",AUDIO="audio"',
  "https://example.com/live_1080.m3u8",
  '#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,FRAME-RATE=29.970,CODECS="avc1.64001f,mp4a.40.2"',
  "https://example.com/live_720.m3u8",
].join("\n");

const hls = info.parseHls(master);
assert.strictEqual(hls.kind, "master");
assert.strictEqual(hls.variants.length, 4);
// Sorted by height desc.
assert.deepStrictEqual(hls.variants.map((v) => v.height), [1080, 720, 360, 144]);
assert.strictEqual(hls.variants[0].width, 1920);
assert.strictEqual(hls.variants[0].bandwidth, 6000000);
assert.strictEqual(hls.variants[0].averageBandwidth, 5500000);
assert.ok(Math.abs(hls.variants[0].frameRate - 59.94) < 0.01);
// Quoted CODECS with a comma must not split the attribute list.
assert.strictEqual(hls.variants[0].codecs, "avc1.640028,mp4a.40.2");

const hlsSummary = info.summarize(hls.variants);
assert.strictEqual(hlsSummary.label, "1080p・6.0Mbps・60fps（4画質）");
assert.strictEqual(hlsSummary.count, 4);
assert.ok(hlsSummary.detail.includes("720p・2.8Mbps 1280x720"));
assert.ok(hlsSummary.detail.includes("144p・200kbps 256x144"));

// ---------------------------------------------------- HLS media playlist

const media = [
  "#EXTM3U",
  "#EXT-X-TARGETDURATION:4",
  "#EXT-X-MEDIA-SEQUENCE:100",
  "#EXTINF:4.000,",
  "https://example.com/seg100.ts",
  "#EXTINF:4.000,",
  "https://example.com/seg101.ts",
].join("\n");

const mediaParsed = info.parseHls(media);
assert.strictEqual(mediaParsed.kind, "media");
assert.strictEqual(mediaParsed.variants.length, 0);
// Nothing declared -> no label (never guess from the URL).
assert.strictEqual(info.summarize(mediaParsed.variants), null);

// ------------------------------------------- HLS master without RESOLUTION

const noRes = [
  "#EXTM3U",
  "#EXT-X-STREAM-INF:BANDWIDTH=1500000",
  "https://example.com/a.m3u8",
  "#EXT-X-STREAM-INF:BANDWIDTH=400000",
  "https://example.com/b.m3u8",
].join("\n");
const noResSummary = info.summarize(info.parseHls(noRes).variants);
assert.strictEqual(noResSummary.label, "1.5Mbps（2画質）");

// Single variant: no （N画質） suffix.
const single = info.summarize(
  info.parseHls("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=854x480\nhttps://example.com/x.m3u8").variants
);
assert.strictEqual(single.label, "480p・2.5Mbps");

// Garbage / empty input must not throw.
assert.strictEqual(info.parseHls("").kind, "unknown");
assert.strictEqual(info.parseHls(null).variants.length, 0);
assert.strictEqual(info.summarize(null), null);
assert.strictEqual(info.summarize([]), null);

// ------------------------------------------------------------------- DASH

const mpd = `<?xml version="1.0" encoding="UTF-8"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic">
  <Period>
    <AdaptationSet mimeType="video/mp4" codecs="avc1.640028" frameRate="30000/1001">
      <Representation id="v1080" bandwidth="6000000" width="1920" height="1080"/>
      <Representation id="v720" bandwidth="2800000" width="1280" height="720"/>
      <Representation id="v360" bandwidth="800000" width="640" height="360"/>
    </AdaptationSet>
    <AdaptationSet mimeType="audio/mp4" codecs="mp4a.40.2">
      <Representation id="a1" bandwidth="128000"/>
    </AdaptationSet>
    <AdaptationSet contentType="text">
      <Representation id="t1" bandwidth="2000"/>
    </AdaptationSet>
  </Period>
</MPD>`;

const dash = info.parseDash(mpd);
assert.strictEqual(dash.kind, "dash");
// Audio/text representations are excluded.
assert.strictEqual(dash.variants.length, 3);
assert.deepStrictEqual(dash.variants.map((v) => v.height), [1080, 720, 360]);
// frameRate/codecs inherited from the AdaptationSet; 30000/1001 -> 29.97.
assert.ok(Math.abs(dash.variants[0].frameRate - 29.97) < 0.01);
assert.strictEqual(dash.variants[0].codecs, "avc1.640028");

const dashSummary = info.summarize(dash.variants);
assert.strictEqual(dashSummary.label, "1080p・6.0Mbps（3画質）");

// Width/height declared on the AdaptationSet, bandwidth per Representation.
const mpdSetLevel = `<MPD><Period>
  <AdaptationSet mimeType="video/webm" width="1280" height="720">
    <Representation id="a" bandwidth="2500000" codecs="vp09.00.31.08"/>
    <Representation id="b" bandwidth="1000000" codecs="vp09.00.21.08"/>
  </AdaptationSet>
</Period></MPD>`;
const setLevel = info.parseDash(mpdSetLevel);
assert.strictEqual(setLevel.variants.length, 2);
assert.strictEqual(setLevel.variants[0].height, 720);
// Same resolution twice = one quality step.
assert.strictEqual(info.summarize(setLevel.variants).label, "720p・2.5Mbps");

// parseManifest dispatch; mp4 is out of scope.
assert.strictEqual(info.parseManifest(master, "hls").kind, "master");
assert.strictEqual(info.parseManifest(mpd, "dash").kind, "dash");
assert.deepStrictEqual(info.parseManifest("whatever", "mp4").variants, []);

// Bitrate formatting edges.
assert.strictEqual(info.formatBitrate(200000), "200kbps");
assert.strictEqual(info.formatBitrate(6000000), "6.0Mbps");
assert.strictEqual(info.formatBitrate(25000000), "25Mbps");
assert.strictEqual(info.formatBitrate(null), null);

console.log("stream-info tests: all passed");

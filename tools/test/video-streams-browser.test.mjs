import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import { after, test } from 'node:test';
import { chromium } from 'playwright-core';

// The document-start script that reports a dashboard's playing camera streams (app/src/main/assets/video-streams.js),
// against a real WebRTC stream between two connections in the page.
const asset = readFileSync(fileURLToPath(new URL('../../app/src/main/assets/video-streams.js', import.meta.url)), 'utf8');
const chrome = process.env.CHROME || '/usr/bin/chromium';
const server = createServer((request, response) => {
  response.setHeader('content-type', 'text/html; charset=utf-8');
  response.end('<!doctype html><body></body>');
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
after(() => new Promise((resolve) => server.close(resolve)));

// The page's timers run a hundred times faster, so a ten-second reading comes every tenth of a second.
function prelude() {
  window.reports = [];
  window.timers = 0;
  window.haPaneldV2 = { postMessage: (raw) => window.reports.push(JSON.parse(raw)) };
  const wait = window.setTimeout;
  window.setTimeout = (run, ms) => { if (ms === 10000) { window.timers++; ms = 100; } return wait(run, ms); };
}

// A card as Home Assistant builds one: the player sits in shadow roots below the element that holds the config.
async function play({ entity, width }) {
  const card = document.body.appendChild(document.createElement('hui-invented-card'));
  card._config = { type: 'invented-camera', entity };
  const video = card.attachShadow({ mode: 'open' }).appendChild(document.createElement('div'))
    .attachShadow({ mode: 'open' }).appendChild(document.createElement('video'));
  video.muted = video.autoplay = true;
  const canvas = Object.assign(document.createElement('canvas'), { width, height: 240 });
  const draw = canvas.getContext('2d');
  setInterval(() => { draw.fillStyle = `hsl(${Math.random() * 360} 80% 50%)`; draw.fillRect(0, 0, width, 240); }, 40);
  const from = new RTCPeerConnection(), to = new RTCPeerConnection();
  from.onicecandidate = (e) => e.candidate && to.addIceCandidate(e.candidate);
  to.onicecandidate = (e) => e.candidate && from.addIceCandidate(e.candidate);
  // The player takes its stream before any track is in it, as Home Assistant's own WebRTC player does.
  const stream = video.srcObject = new MediaStream();
  to.ontrack = (e) => stream.addTrack(e.track);
  from.addTrack(canvas.captureStream(15).getVideoTracks()[0]);
  await from.setLocalDescription();
  // Every sender here gives its track the same name, as a camera server may.
  await to.setRemoteDescription({ type: 'offer', sdp: from.localDescription.sdp.replace(/(msid:\S+) \S+/g, '$1 video') });
  await to.setLocalDescription();
  await from.setRemoteDescription(to.localDescription);
  const end = window.end;
  window.end = () => { end?.(); from.close(); to.close(); };
  return { native: to instanceof RTCPeerConnection, name: RTCPeerConnection.name };
}

test('a playing camera stream is reported with its card, and its end is reported once', { skip: !existsSync(chrome) }, async (t) => {
  const browser = await chromium.launch({ executablePath: chrome, args: ['--no-sandbox', '--autoplay-policy=no-user-gesture-required', '--disable-features=WebRtcHideLocalIpsWithMdns'] });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.addInitScript({ content: `(${prelude})();\n${asset}` });
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  assert.equal(await page.evaluate(() => window.timers), 0, 'no reading is scheduled without a connection');

  assert.deepEqual(await page.evaluate(play, { entity: 'camera.porch', width: 320 }), { native: true, name: 'RTCPeerConnection' });
  await page.waitForFunction(() => window.reports.some((r) => r.payload.streams[0]?.width === 320));
  const report = await page.evaluate(() => window.reports.findLast((r) => r.payload.streams.length));
  assert.equal(report.type, 'videoStreams');
  assert.equal(report.payload.streams.length, 1, 'the sending side is not a stream the panel plays');
  const { card, width, height, fps, kbps, codec } = report.payload.streams[0];
  assert.deepEqual({ card, width, height }, { card: 'camera.porch', width: 320, height: 240 });
  assert.match(codec, /^(VP8|VP9|H264|AV1)$/);
  assert.ok(fps > 0 && kbps > 0, `${fps} fps, ${kbps} kbit/s`);

  await page.evaluate(play, { entity: 'camera.deck', width: 640 });
  await page.waitForFunction(() => window.reports.at(-1).payload.streams.length === 2 && window.reports.at(-1).payload.streams.every((s) => s.width));
  const both = await page.evaluate(() => window.reports.findLast((r) => r.payload.streams.length === 2).payload.streams);
  assert.deepEqual(both.map((s) => [s.card, s.width]), [['camera.porch', 320], ['camera.deck', 640]], 'each camera is named by its own card');

  await page.evaluate(() => window.end());
  await page.waitForFunction(() => window.reports.at(-1).payload.streams.length === 0);
  const settled = await page.evaluate(() => [window.reports.length, window.timers]);
  await page.waitForTimeout(400);
  assert.deepEqual(await page.evaluate(() => [window.reports.length, window.timers]), settled, 'nothing runs once the last connection closed');
});

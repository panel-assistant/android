import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import { after, before, describe, test } from 'node:test';
import { chromium, webkit } from 'playwright-core';

// The document-start script that answers dashboard pages' media requests (app/src/main/assets/page-media.js).
// PAGE_MEDIA_ASSET_FILE runs the same suite against another copy of it.
const asset = readFileSync(process.env.PAGE_MEDIA_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/page-media.js', import.meta.url)), 'utf8');
const chrome = process.env.CHROME || '/usr/bin/chromium';

// Loopback http is a secure context, so the pages have MediaDevices. insecure.test maps to the same server
// in Chromium and is not a secure context.
const server = createServer((request, response) => {
  response.setHeader('content-type', 'text/html; charset=utf-8');
  response.end(`<!doctype html><title>${request.url}</title><body></body>`);
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const port = server.address().port;
const origin = `http://127.0.0.1:${port}`;
after(() => new Promise((resolve) => server.close(resolve)));

const engines = [
  { name: 'chromium', type: chromium, source: 'real', available: existsSync(chrome), launch: { executablePath: chrome, args: [
    '--no-sandbox', '--use-fake-device-for-media-stream', '--use-fake-ui-for-media-stream', '--autoplay-policy=no-user-gesture-required',
    '--host-resolver-rules=MAP insecure.test 127.0.0.1',
  ] } },
  { name: 'webkit', type: webkit, source: 'synthetic', available: existsSync(webkit.executablePath()), launch: {} },
];

// Runs before the asset in every frame, in the same init script so the order is certain. It stands in for the
// browser's own getUserMedia, which the asset then wraps: every request the asset passes on is recorded with
// its constraints object, and the request kinds named in window.gumRefuse are refused with that error name.
// Otherwise it answers from the browser (Chromium's fake devices) or, where there are no fake devices, with
// tracks made from an AudioContext and a canvas. `look` reads a track's own enabled state through the
// prototype getter (what the track carries) beside what the page sees.
function prelude(options) {
  const descriptor = window.MediaStreamTrack && Object.getOwnPropertyDescriptor(MediaStreamTrack.prototype, 'enabled');
  window.tracks = {};
  window.look = (name) => ({ underlying: descriptor.get.call(window.tracks[name]), reported: window.tracks[name].enabled });
  if (options.state !== undefined) window.__panelMicrophoneState = { muted: () => options.state };
  if (options.remove === 'MediaDevices') delete window.MediaDevices;
  if (options.remove === 'getUserMedia' && window.MediaDevices) delete MediaDevices.prototype.getUserMedia;
  if (!window.MediaDevices || typeof MediaDevices.prototype.getUserMedia !== 'function') return;
  const browser = MediaDevices.prototype.getUserMedia;
  window.gumCalls = [];
  window.gumErrors = [];
  window.gumRefuse = {};
  let context;
  const synthetic = (constraints) => {
    const tracks = [];
    if (constraints.audio) tracks.push((context ||= new AudioContext()).createMediaStreamDestination().stream.getAudioTracks()[0]);
    if (constraints.video) {
      const canvas = Object.assign(document.createElement('canvas'), { width: 16, height: 16 });
      canvas.getContext('2d').fillRect(0, 0, 16, 16);
      tracks.push(canvas.captureStream(5).getVideoTracks()[0]);
    }
    return new MediaStream(tracks);
  };
  MediaDevices.prototype.getUserMedia = function (constraints) {
    window.gumCalls.push(constraints);
    const kind = constraints && constraints.audio && constraints.video ? 'both' : constraints && constraints.audio ? 'audio' : 'video';
    const name = window.gumRefuse[kind];
    if (name) {
      const error = name === 'TypeError' ? new TypeError('refused by the test') : new DOMException('refused by the test', name);
      window.gumErrors.push(error);
      return Promise.reject(error);
    }
    return options.source === 'real' ? browser.call(this, constraints) : Promise.resolve(synthetic(constraints));
  };
}

async function open(browser, engine, t, { inject = true, secure = true, url = `${origin}/`, ...options } = {}) {
  const context = await browser.newContext();
  t.after(() => context.close());
  const page = await context.newPage();
  const errors = [];
  page.on('pageerror', (error) => errors.push(error));
  await page.addInitScript({ content: `(${prelude})(${JSON.stringify({ source: engine.source, ...options })});\n${inject ? asset : ''}` });
  await page.goto(url);
  assert.equal(await page.evaluate(() => window.isSecureContext), secure, secure ? 'the test page must be a secure context' : 'the page must not be a secure context');
  t.after(() => assert.deepEqual(errors.map(String), [], 'the page threw nothing'));
  return page;
}

// Injects the asset again by hand and returns what it threw, if anything.
const inject = (page) => page.evaluate((source) => {
  try { (0, eval)(source); return null; } catch (error) { return String(error); }
}, asset);

const look = (where, name) => where.evaluate((key) => window.look(key), name);
const setMuted = (page, value) => page.evaluate((v) => window.__panelMicrophone.setMuted(v), value);
const acquire = (where, name, constraints = { audio: true }) => where.evaluate(async ({ key, constraints }) => {
  const stream = await navigator.mediaDevices.getUserMedia(constraints);
  window.tracks[key] = stream.getAudioTracks()[0];
  window.streams = { ...window.streams, [key]: stream };
}, { key: name, constraints });

// Adds a same-origin frame, in the document or inside an open shadow root as Home Assistant's cards hold
// them, and returns its Playwright frame once it has loaded.
async function addFrame(where, page, id, shadow = false) {
  await where.evaluate(({ id, shadow }) => new Promise((resolve) => {
    const frame = Object.assign(document.createElement('iframe'), { id, src: `/frame.html?${id}` });
    frame.onload = resolve;
    if (!shadow) return document.body.appendChild(frame);
    const host = document.createElement('div');
    host.attachShadow({ mode: 'open' }).appendChild(frame);
    document.body.appendChild(host);
  }), { id, shadow });
  const frame = page.frames().find((candidate) => candidate.url().endsWith(`?${id}`));
  assert.ok(frame, `frame ${id} loaded`);
  return frame;
}

for (const engine of engines) {
  describe(engine.name, () => {
    // Gated per test, as the other dual-engine tests are, so a missing engine shows in the skipped count.
    const engineTest = engine.available ? test : test.skip;
    let browser;
    before(async () => { if (engine.available) browser = await engine.type.launch(engine.launch); });
    after(() => browser?.close());

    for (const name of ['NotAllowedError', 'NotFoundError', 'NotReadableError']) {
      engineTest(`${engine.name}: a call refused the camera (${name}) gets the microphone alone`, async (t) => {
        const page = await open(browser, engine, t);
        const result = await page.evaluate(async (name) => {
          window.gumRefuse = { both: name };
          const audio = { echoCancellation: true };
          const original = { audio, video: { width: 640 } };
          const stream = await navigator.mediaDevices.getUserMedia(original);
          window.tracks.mic = stream.getAudioTracks()[0];
          const [first, second] = window.gumCalls;
          return {
            calls: window.gumCalls.length, first: first === original, secondKeys: Object.keys(second), sameAudio: second.audio === audio,
            audio: stream.getAudioTracks().length, video: stream.getVideoTracks().length, live: stream.getAudioTracks()[0].readyState,
          };
        }, name);
        assert.deepEqual(result, { calls: 2, first: true, secondKeys: ['audio'], sameAudio: true, audio: 1, video: 0, live: 'live' });
        // The audio-only stream is held like any other: the panel's mute reaches it.
        await setMuted(page, true);
        assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true });
        await setMuted(page, false);
        assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
      });
    }

    engineTest(`${engine.name}: when the microphone alone is refused too, the page gets the original error`, async (t) => {
      const page = await open(browser, engine, t);
      const result = await page.evaluate(async () => {
        window.gumRefuse = { both: 'NotAllowedError', audio: 'NotReadableError' };
        const audio = { echoCancellation: true };
        try {
          await navigator.mediaDevices.getUserMedia({ audio, video: true });
          return 'resolved';
        } catch (error) {
          return { name: error.name, original: error === window.gumErrors[0], calls: window.gumCalls.length, second: Object.keys(window.gumCalls[1]), sameAudio: window.gumCalls[1].audio === audio };
        }
      });
      assert.deepEqual(result, { name: 'NotAllowedError', original: true, calls: 2, second: ['audio'], sameAudio: true });
    });

    engineTest(`${engine.name}: other failures of a call reach the page unchanged and are not retried`, async (t) => {
      const page = await open(browser, engine, t);
      const results = await page.evaluate(async () => {
        const out = {};
        for (const name of ['OverconstrainedError', 'AbortError', 'SecurityError', 'TypeError']) {
          window.gumCalls.length = 0; window.gumErrors.length = 0;
          window.gumRefuse = { both: name };
          try { await navigator.mediaDevices.getUserMedia({ audio: true, video: true }); out[name] = 'resolved'; } catch (error) {
            out[name] = { same: error === window.gumErrors[0], calls: window.gumCalls.length };
          }
        }
        return out;
      });
      for (const name of ['OverconstrainedError', 'AbortError', 'SecurityError', 'TypeError']) assert.deepEqual(results[name], { same: true, calls: 1 }, name);
    });

    engineTest(`${engine.name}: refused microphone-only and camera-only requests are not retried`, async (t) => {
      const page = await open(browser, engine, t);
      const results = await page.evaluate(async () => {
        const out = {};
        const cases = { audio: [{ audio: true }, { audio: { echoCancellation: true }, video: false }], video: [{ video: true }, { audio: false, video: true }] };
        for (const [kind, requests] of Object.entries(cases)) {
          for (const [index, constraints] of requests.entries()) {
            window.gumCalls.length = 0; window.gumErrors.length = 0;
            window.gumRefuse = { [kind]: 'NotAllowedError' };
            try { await navigator.mediaDevices.getUserMedia(constraints); out[`${kind}${index}`] = 'resolved'; } catch (error) {
              out[`${kind}${index}`] = { same: error === window.gumErrors[0], calls: window.gumCalls.length };
            }
          }
        }
        return out;
      });
      assert.deepEqual(results, { audio0: { same: true, calls: 1 }, audio1: { same: true, calls: 1 }, video0: { same: true, calls: 1 }, video1: { same: true, calls: 1 } });
    });

    engineTest(`${engine.name}: a call allowed the camera gets both in one request, and the mute holds only the audio`, async (t) => {
      const page = await open(browser, engine, t);
      const result = await page.evaluate(async () => {
        const stream = await navigator.mediaDevices.getUserMedia({ audio: true, video: true });
        window.tracks.mic = stream.getAudioTracks()[0];
        window.tracks.camera = stream.getVideoTracks()[0];
        return { calls: window.gumCalls.length, audio: stream.getAudioTracks().length, video: stream.getVideoTracks().length };
      });
      assert.deepEqual(result, { calls: 1, audio: 1, video: 1 });
      await setMuted(page, true);
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true });
      assert.deepEqual(await look(page, 'camera'), { underlying: true, reported: true }, 'the panel mute leaves video alone');
    });

    engineTest(`${engine.name}: the panel mute silences a track while the page's own mute keeps working`, async (t) => {
      const page = await open(browser, engine, t);
      await acquire(page, 'mic');
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
      // Unmuted, the page's own switch reaches the track directly.
      await page.evaluate(() => { window.tracks.mic.enabled = false; });
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: false });
      await page.evaluate(() => { window.tracks.mic.enabled = true; });
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
      await setMuted(page, true);
      assert.equal(await page.evaluate(() => window.__panelMicrophone.muted()), true);
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true }, 'muted: silent, the page still sees its own setting');
      await page.evaluate(() => { window.tracks.mic.enabled = true; });
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true }, 'the page switching on does not unmute the panel');
      await page.evaluate(() => { window.tracks.mic.enabled = false; });
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: false });
      await setMuted(page, false);
      assert.equal(await page.evaluate(() => window.__panelMicrophone.muted()), false);
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: false }, 'unmuting keeps the page\'s own mute');
      await page.evaluate(() => { window.tracks.mic.enabled = true; });
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
    });

    engineTest(`${engine.name}: track and stream clones follow the panel mute and keep the page's setting`, async (t) => {
      const page = await open(browser, engine, t);
      await acquire(page, 'mic');
      await page.evaluate(() => { window.tracks.before = window.tracks.mic.clone(); });
      await setMuted(page, true);
      assert.deepEqual(await look(page, 'before'), { underlying: false, reported: true }, 'a clone made before the mute follows it');
      // Clones made while muted, with the page wanting sound: silent now, sound after the unmute.
      await page.evaluate(() => {
        window.tracks.during = window.tracks.mic.clone();
        window.tracks.stream = window.streams.mic.clone().getAudioTracks()[0];
        window.distinct = window.tracks.during !== window.tracks.mic && window.tracks.stream !== window.tracks.mic;
      });
      assert.equal(await page.evaluate(() => window.distinct), true);
      for (const name of ['during', 'stream']) assert.deepEqual(await look(page, name), { underlying: false, reported: true }, `${name}: muted clone`);
      // A clone of a track the page switched off is off too, and stays off after the unmute.
      await page.evaluate(() => {
        window.tracks.mic.enabled = false;
        window.tracks.off = window.tracks.mic.clone();
        window.tracks.offStream = window.streams.mic.clone().getAudioTracks()[0];
      });
      await setMuted(page, false);
      for (const name of ['before', 'during', 'stream']) assert.deepEqual(await look(page, name), { underlying: true, reported: true }, `${name}: unmuted clone`);
      for (const name of ['off', 'offStream', 'mic']) assert.deepEqual(await look(page, name), { underlying: false, reported: false }, `${name}: the page's own mute`);
      await page.evaluate(() => { window.tracks.off.enabled = true; });
      assert.deepEqual(await look(page, 'off'), { underlying: true, reported: true });
      await setMuted(page, true);
      for (const name of ['before', 'during', 'stream', 'off']) assert.deepEqual(await look(page, name), { underlying: false, reported: true }, `${name}: muted again`);
    });

    engineTest(`${engine.name}: a stream obtained while the panel is muted starts silent`, async (t) => {
      const page = await open(browser, engine, t);
      await setMuted(page, true);
      await acquire(page, 'mic');
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true });
      await setMuted(page, false);
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
    });

    engineTest(`${engine.name}: the mute reaches same-origin frames, and a new frame starts in the top frame's state`, async (t) => {
      const page = await open(browser, engine, t);
      const child = await addFrame(page, page, 'child');
      const nested = await addFrame(child, page, 'nested');
      await acquire(child, 'mic');
      await acquire(nested, 'mic');
      await setMuted(page, true);
      for (const [label, frame] of [['child', child], ['nested', nested]]) {
        assert.equal(await frame.evaluate(() => window.__panelMicrophone.muted()), true, `${label} follows the top frame`);
        assert.deepEqual(await look(frame, 'mic'), { underlying: false, reported: true }, `${label} track muted`);
      }
      // Frames made after the mute, in the document and inside a shadow root, start muted.
      const later = await addFrame(page, page, 'later');
      const laterShadow = await addFrame(page, page, 'later-shadow', true);
      for (const [label, frame] of [['later', later], ['later-shadow', laterShadow]]) {
        assert.equal(await frame.evaluate(() => window.__panelMicrophone.muted()), true, `${label} starts muted`);
        await acquire(frame, 'mic');
        assert.deepEqual(await look(frame, 'mic'), { underlying: false, reported: true }, `${label} track starts silent`);
      }
      await setMuted(page, false);
      for (const [label, frame] of [['child', child], ['nested', nested], ['later', later]]) {
        assert.deepEqual(await look(frame, 'mic'), { underlying: true, reported: true }, `${label} track unmuted`);
      }
    });

    engineTest(`${engine.name}: the mute reaches a same-origin frame held inside a shadow root`, async (t) => {
      const page = await open(browser, engine, t);
      const frame = await addFrame(page, page, 'card', true);
      await acquire(frame, 'mic');
      await setMuted(page, true);
      assert.equal(await frame.evaluate(() => window.__panelMicrophone.muted()), true);
      assert.deepEqual(await look(frame, 'mic'), { underlying: false, reported: true });
      await setMuted(page, false);
      assert.deepEqual(await look(frame, 'mic'), { underlying: true, reported: true });
    });

    engineTest(`${engine.name}: the panel's own mute state applies from the first script`, async (t) => {
      const page = await open(browser, engine, t, { state: true });
      assert.equal(await page.evaluate(() => window.__panelMicrophone.muted()), true);
      await acquire(page, 'mic');
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true });
      await setMuted(page, false);
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
    });

    engineTest(`${engine.name}: injecting the script twice wraps once`, async (t) => {
      const page = await open(browser, engine, t);
      await page.evaluate(() => { window.first = [MediaDevices.prototype.getUserMedia, MediaStreamTrack.prototype.clone, MediaStream.prototype.clone, window.__panelMicrophone]; });
      assert.equal(await inject(page), null, 'a second injection throws nothing');
      assert.equal(await page.evaluate(() => [MediaDevices.prototype.getUserMedia, MediaStreamTrack.prototype.clone, MediaStream.prototype.clone, window.__panelMicrophone].every((value, i) => value === window.first[i])), true, 'nothing is wrapped again');
      const calls = await page.evaluate(async () => {
        window.gumRefuse = { both: 'NotAllowedError', audio: 'NotReadableError' };
        await navigator.mediaDevices.getUserMedia({ audio: true, video: true }).catch(() => {});
        return window.gumCalls.length;
      });
      assert.equal(calls, 2, 'one request and one audio-only retry, as with a single injection');
      await page.evaluate(() => { window.gumRefuse = {}; });
      await acquire(page, 'mic');
      await setMuted(page, true);
      assert.deepEqual(await look(page, 'mic'), { underlying: false, reported: true });
      await setMuted(page, false);
      assert.deepEqual(await look(page, 'mic'), { underlying: true, reported: true });
    });

    for (const remove of ['MediaDevices', 'getUserMedia']) {
      engineTest(`${engine.name}: without ${remove} the script does nothing and throws nothing`, async (t) => {
        const page = await open(browser, engine, t, { inject: false, remove });
        await page.evaluate(() => { window.first = [MediaStreamTrack.prototype.clone, MediaStream.prototype.clone]; });
        assert.equal(await inject(page), null);
        assert.deepEqual(await page.evaluate(() => ({
          api: typeof window.__panelMicrophone, clones: [MediaStreamTrack.prototype.clone, MediaStream.prototype.clone].every((value, i) => value === window.first[i]),
        })), { api: 'undefined', clones: true });
      });
    }

    if (engine.name === 'chromium') {
      engineTest('chromium: outside a secure context the script does nothing and throws nothing', async (t) => {
        const page = await open(browser, engine, t, { inject: false, secure: false, url: `http://insecure.test:${port}/` });
        assert.equal(await page.evaluate(() => typeof window.MediaDevices), 'undefined');
        await page.evaluate(() => { window.first = [MediaStreamTrack.prototype.clone, MediaStream.prototype.clone]; });
        assert.equal(await inject(page), null);
        assert.deepEqual(await page.evaluate(() => ({
          api: typeof window.__panelMicrophone, clones: [MediaStreamTrack.prototype.clone, MediaStream.prototype.clone].every((value, i) => value === window.first[i]),
        })), { api: 'undefined', clones: true });
      });

      engineTest('chromium: a muted microphone carries silence', async (t) => {
        const page = await open(browser, engine, t);
        await acquire(page, 'mic');
        // The fake microphone beeps; a disabled track carries zeros.
        await page.evaluate(() => {
          const context = new AudioContext();
          const source = context.createMediaStreamSource(window.streams.mic);
          const meter = context.createScriptProcessor(1024, 1, 1);
          window.peak = 0;
          meter.onaudioprocess = (event) => { for (const value of event.inputBuffer.getChannelData(0)) window.peak = Math.max(window.peak, Math.abs(value)); };
          source.connect(meter);
          meter.connect(context.destination);
          window.measure = async (ms) => { await new Promise((resolve) => setTimeout(resolve, 200)); window.peak = 0; await new Promise((resolve) => setTimeout(resolve, ms)); return window.peak; };
        });
        assert.ok(await page.evaluate(() => window.measure(1200)) > 0.05, 'the unmuted fake microphone is heard');
        await setMuted(page, true);
        assert.equal(await page.evaluate(() => window.measure(1200)), 0, 'muted: silence');
        await page.evaluate(() => { window.tracks.mic.enabled = true; });
        assert.equal(await page.evaluate(() => window.measure(1200)), 0, 'the page switching on keeps the silence');
        await setMuted(page, false);
        assert.ok(await page.evaluate(() => window.measure(1200)) > 0.05, 'unmuted: heard again');
      });
    }
  });
}

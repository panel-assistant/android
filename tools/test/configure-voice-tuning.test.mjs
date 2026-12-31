// The Voice card's microphone tuning, in both engines, in the Advanced view that shows the diagnostics: the owner's diagnostics (level, wake-word test, the last
// command and what Assist made of it) and the wizard that measures the room, suggests the gain and sensitivity,
// saves them through the ordinary settings, and puts back what it changed when cancelled.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { drawn, tabTo } from './fixtures/keyboard.mjs';
import { attachUiSocket, loopbackAnswer } from './fixtures/ui-socket.mjs';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';
const SCRIPTS = ['/configure-state.js', '/configure-view.js', '/configure-help.js', '/configure-controls.js', '/configure-brightness.js', '/configure-auto-sleep.js', '/configure-cards.js', '/configure-render.js', '/configure-voice-tuning.js', '/configure.js'];

const page = `<!doctype html><html lang="en"><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
  <button id="tab-basic"></button><button id="tab-adv"></button><input id="cfg-filter" aria-label="Search">
  <div id="cfg-status" class="muted"></div><div id="cfg-groups" class="cards"></div>
  <div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
  <div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>
  <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
  <script>try{localStorage.getItem('ha-paneld.configure.view.v1')||localStorage.setItem('ha-paneld.configure.view.v1','{"advanced":true}')}catch(e){}</script>
  ${SCRIPTS.map((s) => `<script src="${s}"></script>`).join('')}
</body></html>`;

const SCHEMA = [
  { key: 'voice_enabled', type: 'BOOL', group: 'Voice', tier: 'BASIC', available: true, label: 'Voice assistant' },
  { key: 'voice_audio_source', type: 'ENUM', group: 'Voice', tier: 'ADVANCED', available: true, label: 'Audio source', options: ['voice_recognition', 'mic'], optionLabels: ['Voice recognition', 'Microphone'] },
  { key: 'voice_sensitivity', type: 'ENUM', group: 'Voice', tier: 'BASIC', available: true, label: 'Wake word sensitivity', options: ['low', 'normal', 'high'], optionLabels: ['Low', 'Normal', 'High'] },
  { key: 'voice_capture_rate', type: 'ENUM', group: 'Voice', tier: 'ADVANCED', available: true, label: 'Capture rate', options: ['auto', '16000', '48000'], optionLabels: ['Automatic', '16 kHz', '48 kHz'] },
  { key: 'voice_capture_channels', type: 'ENUM', group: 'Voice', tier: 'ADVANCED', available: true, label: 'Capture channels', options: ['auto', '1', '2'], optionLabels: ['Automatic', 'One', 'Two'] },
  { key: 'voice_mic_gain_db', type: 'INT', group: 'Voice', tier: 'ADVANCED', available: true, label: 'Microphone gain', min: -24, max: 24 },
];

/**
 * A panel's voice diagnostics as the coordinator keeps them: one session owns the meter and the wake-word test;
 * the test drives what the microphone "hears" through [voice].
 */
async function panel(extra) {
  const settings = { voice_enabled: 'true', voice_audio_source: 'voice_recognition', voice_sensitivity: 'normal', voice_mic_gain_db: '0', voice_capture_rate: 'auto', voice_capture_channels: 'auto', dashboard_package: 'builtin' };
  const voice = {
    session: null, level: false, test: null, lastTest: { state: 'idle', model: null, peak: null, cutoff: null, fired: 0, remaining_ms: 0 },
    hearing: { rms_dbfs: -60, peak_dbfs: -52, floor_dbfs: -63, clipped: 0 },
    last: null, actions: [], unmarked: 0,
  };
  const writes = [];
  // Settings the panel cannot open (it falls back to its standard route) and writes it refuses, as `key=value`.
  const unopened = new Set(), refuse = new Set();
  // A write held unanswered until the test releases it, as `key=value`: the reply that lands after Cancel.
  const held = { write: null, waiting: false, release: null, open: false };
  // Tuning replies held unanswered after the panel has applied the action, in arrival order: the next `level`,
  // `stop` or `wake_test` whose action is listed in holdNext waits until the test releases it. A held `read`
  // captures the diagnostics at request time, so it can arrive after a newer action has answered.
  const replies = { holdNext: [], waiting: [] };
  const route = () => {
    const rate = settings.voice_capture_rate === 'auto' ? 16000 : Number(settings.voice_capture_rate);
    const channels = settings.voice_capture_channels === 'auto' ? 1 : Number(settings.voice_capture_channels);
    const requested = { source: settings.voice_audio_source, rate_hz: rate, channels, downmix: 'dominance' };
    const fellBack = Object.entries(settings).some(([key, value]) => unopened.has(`${key}=${value}`));
    const active = fellBack ? { source: 'voice_recognition', rate_hz: 16000, channels: 1, downmix: null }
      : { source: requested.source, rate_hz: rate, channels, downmix: channels === 2 ? 'dominance' : null };
    return { requested, active, rebuilds: 0 };
  };
  const json = (post = false) => JSON.stringify({
    session: voice.session,
    level: voice.level ? voice.hearing : null,
    wake_test: voice.test ? { ...voice.test, state: 'running', remaining_ms: 20000 } : voice.lastTest,
    // The panel's POST reply leaves the last command out; only the GET family carries it.
    ...(post ? {} : { last_command: voice.last }),
    route: route(),
  });
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://panel.test');
    const path = url.pathname;
    const send = (body, type = 'application/json', status = 200) => { response.statusCode = status; response.setHeader('content-type', type); response.end(body); };
    const body = async () => { let text = ''; for await (const chunk of request) text += chunk; return new URLSearchParams(text); };
    if (path === '/') return send(url.searchParams.has('socket') ? page.replace('</head><body>', '</head><body data-ui-socket="ui">') : page, 'text/html');
    if (SCRIPTS.includes(path)) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/voice/microphone') return send(JSON.stringify({ presence: 'proven', check: 'not_run', detail: null, muted: false }));
    if (path === '/api/v1/voice/diagnostics' && request.method === 'GET') {
      const reply = json();
      const hold = replies.holdNext.indexOf('read');
      if (hold >= 0) {
        replies.holdNext.splice(hold, 1);
        await new Promise((release) => replies.waiting.push({ action: 'read', release }));
      }
      return send(reply);
    }
    if (path === '/api/v1/voice/diagnostics/audio') {
      if (request.headers['x-voice-ui'] !== '1') return send('{"error":"unmarked"}', 'application/json', 403);
      if (replies.holdNext[0] === 'audio') {
        replies.holdNext.shift();
        await new Promise((release) => replies.waiting.push({ action: 'audio', release }));
      }
      const bytes = voice.audio?.[Number(url.searchParams.get('part'))];
      if (!bytes) return send('{"error":"gone"}', 'application/json', 404);
      return send(JSON.stringify({ at: voice.last.at, rate_hz: 16000, parts: voice.audio.length, pcm: Buffer.from(bytes).toString('base64') }));
    }
    if (path === '/api/v1/voice/diagnostics' && request.method === 'POST') {
      if (request.headers['x-voice-ui'] !== '1') { voice.unmarked += 1; return send('{"error":"unmarked"}', 'application/json', 403); }
      const form = await body();
      const action = form.get('action'), id = form.get('sessionId');
      voice.actions.push(action);
      if (voice.session && voice.session !== id && (voice.level || voice.test)) return send('{"error":"another browser is tuning this panel\'s microphone"}', 'application/json', 409);
      if (action === 'level') { voice.session = id; voice.level = true; }
      if (action === 'wake_test') { voice.session = id; voice.test = { model: 'okay_nabu', peak: null, cutoff: null, fired: 0 }; }
      if (action === 'stop') {
        if (voice.test) voice.lastTest = { ...voice.test, state: 'done', remaining_ms: 0 };
        voice.session = null; voice.level = false; voice.test = null;
      }
      if (action === 'heartbeat' && !(voice.level || voice.test)) return send('{"error":"this tuning session has ended"}', 'application/json', 409);
      const reply = json(true);
      const hold = replies.holdNext.indexOf(action);
      if (hold >= 0) {
        replies.holdNext.splice(hold, 1);
        await new Promise((release) => replies.waiting.push({ action, release }));
      }
      return send(reply, 'application/json', 202);
    }
    if (path === '/api/v1/config/schema') return send(JSON.stringify([...SCHEMA, ...extra]));
    if (path === '/api/v1/config' && request.method === 'POST') {
      const form = await body();
      // The panel saves one request at a time and refuses another that arrives meanwhile.
      if (held.open) return send('{"error":"operation-busy"}', 'application/json', 409);
      for (const [key, value] of form) {
        writes.push(`${key}=${value}`);
        if (refuse.has(`${key}=${value}`)) return send('{"error":"refused"}', 'application/json', 409);
        if (held.write === `${key}=${value}`) { held.write = null; held.open = true; await new Promise((resolve) => { held.waiting = true; held.release = resolve; }); held.open = false; }
        settings[key] = value;
      }
      return send('{}');
    }
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(JSON.stringify({ settings, ha_expose: {}, ha_auth: { configured: false } }));
    if (path === '/api/v1/apps') return send(JSON.stringify({ apps: [] }));
    if (path === '/api/v1/config/home-dashboards') return send(JSON.stringify({ queried: true, items: [], default: { explicit: false, path: '' } }));
    if (['/api/v1/radio', '/api/v1/proximity'].includes(path)) return send(JSON.stringify({ present: false }));
    if (path === '/api/v1/config/discovery') return send('{}');
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  // Answers the oldest held reply for [action].
  const answer = (action) => {
    const at = replies.waiting.findIndex((r) => r.action === action);
    assert.ok(at >= 0, `a ${action} reply is held`);
    replies.waiting.splice(at, 1)[0].release();
  };
  const holding = (action) => replies.waiting.some((r) => r.action === action);
  return { voice, writes, settings, unopened, refuse, held, replies, answer, holding, server, url: `http://127.0.0.1:${server.address().port}` };
}

// The tuning actions the page sent, less the heartbeats that keep a session alive.
const sent = (h) => h.voice.actions.filter((a) => a !== 'heartbeat');
const text = (p, id) => p.evaluate((i) => document.getElementById(i)?.textContent ?? null, id);

async function eventually(what, check, ms = 5000) {
  const until = performance.now() + ms;
  let last;
  while (performance.now() < until) {
    last = await check();
    if (last === true) return;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  assert.fail(`${what} (last: ${JSON.stringify(last)})`);
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];

for (const engine of engines) {
  // Both engines are required here: an engine that cannot launch fails rather than skips.
  async function open(t, { socket = false, extra = [] } = {}) {
    assert.ok(engine.available, `${engine.name} is installed`);
    const browser = await engine.type.launch(engine.launch);
    const h = await panel(extra);
    if (socket) await attachUiSocket(h.server, loopbackAnswer(h.server));
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const p = await browser.newPage({ viewport: { width: 480, height: 1400 } });
    // Uncaught errors and unhandled rejections, recorded in the page so both engines report them alike.
    await p.addInitScript(() => {
      window.__uncaught = [];
      window.addEventListener('error', (e) => window.__uncaught.push(String(e.message)));
      window.addEventListener('unhandledrejection', (e) => window.__uncaught.push(String(e.reason && e.reason.message || e.reason)));
    });
    await p.goto(h.url + (socket ? '/?socket' : ''));
    await p.locator('#voice-tuning').waitFor();
    return { p, h };
  }

  // The browser's sound output, recorded instead of played.
  const recordSound = (p) => p.evaluate(() => {
    window.__sound = { played: [], ended: null, closed: 0 };
    window.AudioContext = class {
      createBuffer(channels, length, rate) { const data = new Float32Array(length); return { rate, channels, data, getChannelData: () => data }; }
      createBufferSource() { return { connect() {}, start() { window.__sound.played.push([this.buffer.rate, ...this.buffer.data]); window.__sound.ended = () => this.onended(); } }; }
      close() { window.__sound.closed += 1; }
    };
  });

  test(`${engine.name}: the sound stops when its Stop button leaves the page`, async (t) => {
    const { p, h } = await open(t);
    await recordSound(p);
    h.voice.last = { at: 1, wake_word: 'okay_nabu', wake_score: 0.98, heard: 'turn on the light', reply: 'Done', outcome: 'action_done', code: null, listen_ms: 900, audio: true };
    h.voice.audio = [[0x00, 0x40]];
    const play = p.locator('#voice-last-play');
    const sound = () => p.evaluate(() => [window.__sound.played.length, window.__sound.closed].join());
    await play.click();
    await eventually('it plays', async () => (await sound()) === '1,0');
    await p.evaluate(() => window.ConfigurePage.render());
    assert.equal(await sound(), '1,0', 'drawing the page again leaves it playing');
    assert.equal(await play.textContent(), 'Stop playing');
    await p.evaluate(() => window.cfgTab(false));
    await eventually('the Basic view has no Stop button', async () => (await sound()) === '1,1' || await sound(), 2500);

    await p.evaluate(() => window.cfgTab(true));
    h.replies.holdNext.push('audio');
    await play.click();
    await eventually('the panel is still answering', async () => h.holding('audio'));
    await p.evaluate(() => { window.ConfigurePage.values.voice_enabled = 'false'; window.ConfigurePage.render(); });
    assert.equal(await play.count(), 0);
    h.answer('audio');
    await eventually('an answer that arrives after voice is off is never played', async () => (await sound()) === '1,2' || await sound());
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
  });

  test(`${engine.name}: the page plays the last command only while the panel says it still holds it`, async (t) => {
    const { p, h } = await open(t);
    await recordSound(p);
    const play = p.locator('#voice-last-play');
    const sound = () => p.evaluate(() => [window.__sound.played.length, window.__sound.closed].join());
    const hide = (hidden) => p.evaluate((value) => {
      Object.defineProperty(document, 'hidden', { configurable: true, get: () => value });
      document.dispatchEvent(new Event('visibilitychange'));
    }, hidden);
    let at = 0;
    const hold = async () => {
      h.voice.last = { at: ++at, wake_word: 'okay_nabu', wake_score: 0.98, heard: `command ${at}`, reply: 'Done', outcome: 'action_done', code: null, listen_ms: 900, audio: true };
      h.voice.audio = [[0x00, 0x40]];
      await eventually('the page shows the command', async () => (await text(p, 'voice-last-heard')).includes(`command ${at}`));
    };
    const drop = () => { h.voice.last = { ...h.voice.last, audio: false }; h.voice.audio = null; };
    const press = () => p.evaluate(() => document.getElementById('voice-last-play').click());

    // Each way the card's own reading pauses as the panel drops the recording: a hidden tab, then a tuning action.
    await hold();
    h.replies.holdNext.push('audio');
    await play.click();
    await eventually('the panel is still answering', async () => h.holding('audio'));
    await hide(true);
    drop();
    h.answer('audio');
    await eventually('dropped behind a hidden tab', async () => (await sound()) === '0,1' || await sound());
    await hide(false);

    await hold();
    h.replies.holdNext.push('level');
    await p.click('#voice-level-toggle');
    await eventually('the action is in flight', async () => h.holding('level'));
    drop();
    // Its first part was read before the drop.
    h.voice.audio = [[0x00, 0x40]];
    await press();
    await eventually('dropped during a tuning action', async () => (await sound()) === '0,2' || await sound());
    h.answer('level');
    await eventually('the page says it is gone', async () => (await text(p, 'voice-tuning-status')).startsWith('That recording is gone.'));

    // A yes that took too long is no fresh yes, however late it arrives.
    await hold();
    await hide(true);
    h.replies.holdNext.push('read');
    await press();
    await eventually('the yes is held', async () => h.holding('read'));
    drop();
    await new Promise((resolve) => setTimeout(resolve, 1100));
    h.answer('read');
    await eventually('a yes over a second old', async () => (await sound()) === '0,3' || await sound());
    await hide(false);

    await hold();
    await play.click();
    await eventually('it plays', async () => (await sound()) === '1,3' || await sound());
    await hide(true);
    drop();
    await eventually('dropped while it plays in a hidden tab', async () => (await sound()) === '1,4' || await sound(), 2500);
    await hide(false);

    await hold();
    await play.click();
    await eventually('it plays again', async () => (await sound()) === '2,4' || await sound());
    await p.route('**/api/v1/voice/diagnostics', (route) => route.abort());
    await eventually('the panel is lost while it plays', async () => (await sound()) === '2,5' || await sound(), 2500);
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
  });

  test(`${engine.name}: the owner plays what Assist heard until the next command starts`, async (t) => {
    const { p, h } = await open(t);
    await recordSound(p);
    const play = p.locator('#voice-last-play');
    assert.equal(await play.isVisible(), false, 'no command yet, nothing to play');
    const last = { at: 1, wake_word: 'okay_nabu', wake_score: 0.98, heard: 'turn on the light', reply: 'Done', outcome: 'action_done', code: null, listen_ms: 900, audio: true };
    h.voice.last = last;
    h.voice.audio = [[0x00, 0x40, 0x00, 0xc0], [0xff, 0x7f]];
    await play.waitFor();
    assert.equal(await play.textContent(), 'Play what Assist heard');
    await play.click();
    await eventually('both parts play as one sound', async () => (await p.evaluate(() => JSON.stringify(window.__sound.played))) === JSON.stringify([[16000, 0.5, -0.5, 32767 / 32768]]));
    assert.equal(await play.textContent(), 'Stop playing');
    await p.evaluate(() => window.__sound.ended());
    assert.equal(await play.textContent(), 'Play what Assist heard');

    // The panel drops the audio as the next command starts: this page stops playing it and offers it no more.
    await play.click();
    await eventually('it plays again', async () => (await p.evaluate(() => window.__sound.played.length)) === 2);
    h.voice.last = { ...last, audio: false };
    h.voice.audio = null;
    await play.waitFor({ state: 'hidden' });
    assert.equal(await p.evaluate(() => window.__sound.closed), 2);

    // Dropped between the page's last look and the press.
    h.voice.last = { ...last, at: 2 };
    await play.waitFor();
    await play.click();
    await eventually('the page says it is gone', async () => (await text(p, 'voice-tuning-status')) === 'That recording is gone. The panel keeps only the last command, until the next one starts.' || await text(p, 'voice-tuning-status'));
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
  });

  test(`${engine.name}: the Voice card shows the last command, the live level and the wake word's score`, async (t) => {
    const { p, h } = await open(t);
    await eventually('nothing heard yet', async () => (await text(p, 'voice-last-heard')) === 'No command heard since voice was turned on.' || await text(p, 'voice-last-heard'));

    h.voice.last = { at: 1, wake_word: 'okay_nabu', wake_score: 0.98, heard: 'turn on the kitchen light', reply: 'Sorry, I could not find that device', outcome: 'error', code: 'no_intent_match', listen_ms: 2100 };
    await eventually('what Assist heard', async () => (await text(p, 'voice-last-heard')) === 'Assist heard: “turn on the kitchen light” Woke at 0.98.' || await text(p, 'voice-last-heard'));
    assert.equal(await text(p, 'voice-last-reply'), 'Replied: Sorry, I could not find that device');
    assert.equal(await text(p, 'voice-last-result'), 'Result: not understood.');
    h.voice.last = { ...h.voice.last, code: 'stt-no-text-recognized', heard: null, reply: null };
    await eventually('a known failure says what to do', async () => (await text(p, 'voice-last-result')) === 'Result: no words were recognised. Speak closer to the panel, or select Tune the microphone.' || await text(p, 'voice-last-result'));
    assert.equal(await text(p, 'voice-last-heard'), 'Assist heard nothing it could transcribe. Woke at 0.98.');

    await p.evaluate(() => {
      const t = window.PaneldTransport, real = t.request;
      t.request = function (op) {
        if (op !== 'voice.diagnostics.set') return real.apply(t, arguments);
        t.request = real;
        return Promise.resolve({ outcome: 'refused', code: 'expired', result: null });
      };
    });
    await p.click('#voice-level-toggle');
    await eventually('a refusal without a body is still a refusal', async () => /could not start that.*expired/.test(await text(p, 'voice-tuning-status')) || await text(p, 'voice-tuning-status'));

    await p.click('#voice-level-toggle');
    h.voice.hearing = { rms_dbfs: -41.3, peak_dbfs: -20, floor_dbfs: -62.6, clipped: 0 };
    await eventually('the live level', async () => (await text(p, 'voice-level-text')) === 'Level -41 dBFS, peak -20 dBFS, room -63 dBFS' || await text(p, 'voice-level-text'));
    assert.equal(await p.evaluate(() => document.getElementById('voice-level').value), -41.3);
    assert.equal(await text(p, 'voice-level-toggle'), 'Stop the level');

    await p.click('#voice-wake-test');
    await eventually('the panel starts the wake word test', async () => h.voice.test !== null || 'not started');
    h.voice.test.peak = 0.81; h.voice.test.cutoff = 0.97; h.voice.test.fired = 1;
    await eventually('the wake word against its cutoff', async () => (await text(p, 'voice-wake-test-text')) === 'Say the wake word. Best score 0.81, needs 0.97; heard 1 times; 20 s left.' || await text(p, 'voice-wake-test-text'));
    await p.click('#voice-wake-test');
    await eventually('the test result stays', async () => (await text(p, 'voice-wake-test-text')) === 'Best score 0.81, needed 0.97; heard 1 times.' || await text(p, 'voice-wake-test-text'));
    assert.deepEqual(h.voice.actions, ['level', 'wake_test', 'stop']);
    assert.equal(h.voice.unmarked, 0, 'every tuning request carries the UI marker');
    assert.equal(h.voice.session, null, 'stopping lets the microphone go');
  });

  test(`${engine.name}: Stop ends the wake test after an older diagnostics reply arrives`, async (t) => {
    const { p, h } = await open(t);
    await eventually('the diagnostics have loaded', async () => (await text(p, 'voice-last-heard')) === 'No command heard since voice was turned on.');
    h.voice.last = { at: 1, heard: 'older command', outcome: 'done' };
    h.replies.holdNext.push('read');
    await eventually('the older diagnostics reply is held', async () => h.holding('read'));
    await p.click('#voice-wake-test');
    await eventually('the test is running', async () => (await text(p, 'voice-wake-test')) === 'Stop the test');
    h.answer('read');
    // Wait for the next poll's distinct score to prove the older snapshot has been consumed.
    h.voice.test.peak = 0.81; h.voice.test.cutoff = 0.97; h.voice.test.fired = 1;
    await eventually('fresh diagnostics show the running test', async () => (await text(p, 'voice-wake-test-text')).includes('Best score 0.81'));
    await p.click('#voice-wake-test');
    await eventually('Stop releases the microphone', async () => h.voice.session === null || JSON.stringify(sent(h)));
    assert.deepEqual(sent(h), ['wake_test', 'stop']);
  });

  test(`${engine.name}: the wizard measures the room, suggests gain and sensitivity, and saves them`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the quiet step', async () => (await text(p, 'voice-tuning-step')) === 'Step 1 of 4: the room' || await text(p, 'voice-tuning-step'));
    assert.deepEqual(h.voice.actions, ['level', 'wake_test'], 'the quiet step meters the room and listens for a false wake');
    assert.equal(await p.locator('#voice-tuning-start').isHidden(), true);

    await eventually('the speaking step', async () => (await text(p, 'voice-tuning-step')) === 'Step 2 of 4: your voice' || await text(p, 'voice-tuning-step'));
    // Spoken from the usual spot, quietly: the command needs lifting towards -20 dBFS.
    h.voice.hearing = { rms_dbfs: -50, peak_dbfs: -40, floor_dbfs: -63, clipped: 0 };
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 9000);
    assert.equal(await text(p, 'voice-tuning-instruction'), 'Go to the far side of the room and say “okay nabu” three times, pausing between each.');
    assert.equal(await p.locator('#voice-tuning-next').isDisabled(), true, 'not heard three times yet');

    // From across the room the wake word comes within reach of its cutoff once, and fires once.
    await eventually('the panel starts the wake word test', async () => h.voice.test !== null || 'not started');
    h.voice.test.peak = 0.9; h.voice.test.cutoff = 0.97; h.voice.test.fired = 1;
    await eventually('the wake score', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 1 of 3. Best score 0.90, needs 0.97.' || await text(p, 'voice-tuning-progress'));
    h.voice.lastTest = { ...h.voice.test, state: 'done', remaining_ms: 0 };
    h.voice.test = null; h.voice.session = h.voice.level ? h.voice.session : null;
    await eventually('the test ran out, so the owner may go on', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the optional source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    assert.equal(await p.locator('#voice-tuning-source').evaluate((s) => s.tagName), 'SELECT', 'the source is chosen from the shared menu');
    await p.click('#voice-tuning-skip');

    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    const suggested = await text(p, 'voice-tuning-progress');
    assert.match(suggested, /Microphone gain: \+20 dB/);
    assert.match(suggested, /Wake word sensitivity: High/);
    await eventually('the suggestions announced', async () => /Microphone gain: \+20 dB/.test(await text(p, 'cfg-msg')) || await text(p, 'cfg-msg'));
    assert.equal(h.writes.length, 0, 'nothing is written before Save');
    await p.click('#voice-tuning-save');
    await eventually('the suggestion is saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    assert.deepEqual(h.writes.sort(), ['voice_mic_gain_db=20', 'voice_sensitivity=high']);
    assert.equal(h.voice.session, null, 'the wizard lets the microphone go');
    assert.equal(h.voice.unmarked, 0);
  });

  test(`${engine.name}: the wizard is worked from the keyboard alone, each step's button in reach`, async (t) => {
    const { p, h } = await open(t);
    const step = (name) => eventually(name, async () => (await text(p, 'voice-tuning-step')) === name || await text(p, 'voice-tuning-step'), 12000);
    const pressable = () => p.waitForFunction(() => document.activeElement.matches('#voice-tuning-wizard button:enabled'), null, { timeout: 5_000 });
    await tabTo(p, p.locator('#voice-tuning-start'));
    // Start gives way to Cancel under the keyboard: Enter again cancels, and once more starts afresh.
    await p.keyboard.press('Enter');
    await step('Step 1 of 4: the room');
    await pressable();
    await p.keyboard.press('Enter');
    await p.locator('#voice-tuning-wizard').waitFor({ state: 'hidden' });
    await p.locator('#voice-tuning-start').waitFor();
    await drawn(p);
    await p.keyboard.press('Enter');
    await step('Step 3 of 4: the wake word');
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await tabTo(p, p.locator('#voice-tuning-next'));
    await p.keyboard.press('Enter');
    await step('Step 4 of 4: compare settings (optional)');
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await tabTo(p, p.locator('#voice-tuning-try'));
    // Try waits out the trial, then can be pressed again from where it is.
    const trials = () => sent(h).filter((action) => action === 'wake_test').length;
    for (let press = 1, before = trials(); press <= 2; press++) {
      await p.keyboard.press('Enter');
      await eventually(`trial ${press}`, async () => trials() === before + press || trials(), 6000);
      await p.waitForFunction(() => document.activeElement.matches('#voice-tuning-try:enabled'), null, { timeout: 5_000 });
    }
  });

  test(`${engine.name}: a wake word held for want of speech is not blamed on sensitivity`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    await eventually('the panel starts the wake word test', async () => h.voice.test !== null || 'not started');
    // It met its cutoff, yet the panel never woke: High would only let more noise match.
    h.voice.lastTest = { ...h.voice.test, peak: 0.99, cutoff: 0.97, fired: 0, state: 'done', remaining_ms: 0 };
    h.voice.test = null; h.voice.session = h.voice.level ? h.voice.session : null;
    await eventually('the test ran out, so the owner may go on', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.match(await text(p, 'voice-tuning-progress'), /Wake word sensitivity: Normal/);
  });

  test(`${engine.name}: over the panel's own socket, a tried microphone is used and then saved`, async (t) => {
    const { p, h } = await open(t, { socket: true, extra: [{ key: 'dashboard_fullscreen', type: 'BOOL', group: 'Dashboard', tier: 'BASIC', available: true, label: 'Fullscreen' }] });
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.lastTest = { ...h.voice.test, peak: 0.6, cutoff: 0.97, fired: 0, state: 'done', remaining_ms: 0 };
    h.voice.test = null;
    await eventually('the test ran out', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the trial listens', async () => h.voice.test !== null || JSON.stringify(sent(h)), 6000);
    assert.equal(h.settings.voice_audio_source, 'mic', 'the panel uses the tried microphone');
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('the score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 3 of 3. Best score 0.99, needs 0.97.' || await text(p, 'voice-tuning-progress'));
    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.match(await text(p, 'voice-tuning-progress'), /Heard best with Audio source: Microphone/);
    // The panel is still saving a switch when Save is pressed.
    h.held.write = 'dashboard_fullscreen=true';
    await p.click('#cfg-dashboard_fullscreen [role=switch]');
    await eventually('the switch is being saved', async () => h.held.waiting);
    await p.click('#voice-tuning-save');
    await new Promise((resolve) => setTimeout(resolve, 500));
    h.held.release();
    await eventually('saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    assert.equal(h.settings.voice_audio_source, 'mic');
    assert.equal(h.settings.voice_mic_gain_db, '24', 'the suggested gain is saved too');
  });

  test(`${engine.name}: a level meter that leaves the page lets the microphone go`, async (t) => {
    const { p, h } = await open(t);
    const search = (words) => p.fill('#cfg-filter', words);
    const view = (advanced) => p.evaluate((on) => window.cfgTab(on), advanced);
    for (const [what, hide, show] of [
      ['a search', () => search('Capture rate'), () => search('')],
      ['the Basic view', () => view(false), () => view(true)],
    ]) {
      await p.click('#voice-level-toggle');
      await eventually('a meter in view is kept', async () => h.voice.session !== null && h.voice.actions.includes('heartbeat'), 8000);
      await hide();
      await p.locator('#voice-level-toggle').waitFor({ state: 'detached' });
      await eventually(`${what} releases the microphone`, async () => h.voice.session === null, 8000);
      await show();
      await eventually(`after ${what}, the meter is off`, async () => (await text(p, 'voice-level-toggle')) === 'Show the microphone level' || await text(p, 'voice-level-toggle'));
    }
  });

  test(`${engine.name}: cancelling the wizard puts back the audio source it tried`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the other source is tried', async () => h.writes.includes('voice_audio_source=mic') && h.voice.test !== null || JSON.stringify([h.writes, h.voice.actions]), 6000);
    await p.click('#voice-tuning-cancel');
    await eventually('cancel restores the source', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    assert.deepEqual(h.writes, ['voice_audio_source=mic', 'voice_audio_source=voice_recognition']);
    assert.equal(h.settings.voice_audio_source, 'voice_recognition');
    assert.equal(h.voice.session, null);
    assert.equal(await p.locator('#voice-tuning-wizard').isHidden(), true);
  });

  test(`${engine.name}: cancelling while a tried setting is still being written waits for it, then puts it back`, async (t) => {
    const { p, h } = await open(t);
    const errors = [];
    p.on('pageerror', (e) => errors.push(e.message));
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    h.held.write = 'voice_audio_source=mic';
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the tried write is pending', async () => h.held.waiting || JSON.stringify(h.writes), 6000);
    await p.click('#voice-tuning-cancel');
    await new Promise((resolve) => setTimeout(resolve, 300));
    assert.notEqual(await text(p, 'voice-tuning-status'), 'Cancelled. The settings are as they were.', 'Cancel does not report before the pending write is answered');
    h.held.release();
    await eventually('cancel restores the source', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    await new Promise((resolve) => setTimeout(resolve, 800));
    assert.deepEqual(h.writes, ['voice_audio_source=mic', 'voice_audio_source=voice_recognition']);
    assert.equal(h.settings.voice_audio_source, 'voice_recognition', 'the panel keeps the setting the wizard started with');
    assert.equal(h.voice.session, null, 'the trial does not start a test after Cancel');
    assert.deepEqual(errors, []);
  });

  test(`${engine.name}: only the wizard can start a test while the first level is pending`, async t => {
    const { p, h } = await open(t);
    h.replies.holdNext.push('level');
    await p.click('#voice-tuning-start');
    await eventually('first level held', async () => h.holding('level') || JSON.stringify(sent(h)));
    const offered = await p.$$eval('#voice-level-toggle, #voice-wake-test, #voice-tuning-start, #voice-tuning-cancel',
      buttons => buttons.filter(button => button.checkVisibility()).map(button => button.id));
    h.answer('level');
    assert.deepEqual(offered, ['voice-tuning-cancel']);
  });

  test(`${engine.name}: the previous Stop cannot supply the new wizard with three wakes`, async t => {
    const { p, h } = await open(t);
    const next = p.locator('#voice-tuning-next');
    const begin = async () => {
      await p.click('#voice-tuning-start');
      await eventually('wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
      assert.equal(await next.isDisabled(), true);
    };
    const wake = async () => {
      h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
      await eventually('three live wakes enable Next', async () => !(await next.isDisabled()));
    };
    await begin();
    await wake();
    await next.click();
    h.replies.holdNext.push('stop');
    await p.click('#voice-tuning-skip');
    await eventually('Skip held', async () => h.holding('stop') || JSON.stringify(sent(h)));
    await p.click('#voice-tuning-cancel');
    await eventually('wizard cancelled', async () => p.locator('#voice-tuning-wizard').isHidden());
    await begin();
    await next.evaluate(button => {
      window.prematureNext = false;
      new MutationObserver(() => { if (!button.disabled) window.prematureNext = true; })
        .observe(button, { attributes: true, attributeFilter: ['disabled'] });
    });
    const stopped = p.waitForResponse(response => response.url().endsWith('/voice/diagnostics') &&
      response.request().method() === 'POST' && response.request().postData()?.includes('action=stop'));
    h.answer('stop');
    await (await stopped).finished();
    await p.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.equal(await p.evaluate(() => window.prematureNext), false, 'the old Stop enabled Next');
    assert.equal(await next.isDisabled(), true);
    await wake();
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
  });

  test(`${engine.name}: a setting can be tried after an earlier try was cancelled, and again once that try has ended`, async (t) => {
    const { p, h } = await open(t);
    const tryButton = p.locator('#voice-tuning-try');
    const offered = () => p.$$eval('#voice-tuning-wizard select, #voice-tuning-wizard button', (all) => all.filter((e) => e.checkVisibility()).map((e) => e.id));
    // No step has begun until the panel answers the first request, so the wizard offers nothing but Cancel.
    const startHeld = async (which, meanwhile = async () => {}) => {
      h.replies.holdNext.push('level');
      await p.click('#voice-tuning-start');
      await eventually(`the ${which} start is held`, async () => h.holding('level') || JSON.stringify(sent(h)));
      await meanwhile();
      assert.deepEqual(await offered(), ['voice-tuning-cancel'], `the ${which} start offers only Cancel`);
      assert.equal(await text(p, 'voice-tuning-step'), '', `the ${which} start names no step`);
      h.answer('level');
      await eventually(`the ${which} quiet step`, async () => (await text(p, 'voice-tuning-step')) === 'Step 1 of 4: the room' || await text(p, 'voice-tuning-step'));
      assert.deepEqual(await offered(), ['voice-tuning-cancel'], `the ${which} quiet step offers only Cancel`);
    };
    const compare = async () => {
      await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
      h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
      await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
      await p.click('#voice-tuning-next');
      await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
      await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    };
    await startHeld('first');
    await compare();
    h.held.write = 'voice_audio_source=mic';
    await tryButton.click();
    await eventually('the tried write is pending', async () => h.held.waiting || JSON.stringify(h.writes), 6000);
    await p.click('#voice-tuning-cancel');
    h.held.release();
    await eventually('the wizard is cancelled', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));

    await startHeld('second');
    await compare();
    assert.equal(await tryButton.isDisabled(), false, 'the cancelled try left the button usable');
    // The try's last step: until its reply lands a second press would be ignored, so the button stays disabled.
    h.replies.holdNext.push('wake_test');
    await tryButton.click();
    await eventually('the try is starting its wake word test', async () => h.holding('wake_test'), 6000);
    assert.equal(await tryButton.isDisabled(), true, 'the try has not ended yet');
    h.answer('wake_test');
    await eventually('the next setting can be tried', async () => !(await tryButton.isDisabled()));

    // Skip's Stop answers only once this wizard was cancelled and another started: its suggestions are not the new one's.
    h.replies.holdNext.push('stop');
    await p.click('#voice-tuning-skip');
    await eventually('the Stop Skip sent is held', async () => h.holding('stop') || JSON.stringify(sent(h)));
    await p.click('#voice-tuning-cancel');
    await eventually('the skipped wizard is cancelled', async () => (await p.locator('#voice-tuning-wizard').isHidden()) || await text(p, 'voice-tuning-status'));
    await startHeld('third', async () => { h.answer('stop'); await new Promise((resolve) => setTimeout(resolve, 500)); });
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
  });

  test(`${engine.name}: skipping to the suggestions while a tried setting is still being written saves over it`, async (t) => {
    const { p, h } = await open(t);
    const errors = [];
    p.on('pageerror', (e) => errors.push(e.message));
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    h.held.write = 'voice_audio_source=mic';
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the tried write is pending', async () => h.held.waiting || JSON.stringify(h.writes), 6000);
    await p.click('#voice-tuning-skip');
    await new Promise((resolve) => setTimeout(resolve, 500));
    // Save at once if the suggestions are already showing while the tried write is still unanswered.
    if ((await text(p, 'voice-tuning-step')) === 'Suggested settings') await p.click('#voice-tuning-save');
    h.held.release();
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-step'));
    if ((await text(p, 'voice-tuning-status')) !== 'Saved.') await p.click('#voice-tuning-save');
    await eventually('saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    await new Promise((resolve) => setTimeout(resolve, 800));
    assert.equal(h.settings.voice_audio_source, 'voice_recognition', 'the unmeasured trial is not left on the panel after Saved');
    assert.deepEqual(h.writes.filter((w) => w.startsWith('voice_audio')), ['voice_audio_source=mic', 'voice_audio_source=voice_recognition']);
    assert.equal(h.voice.session, null, 'the trial does not start a test after Skip');
    assert.deepEqual(errors, []);
  });

  test(`${engine.name}: a tried setting that heard worse than the starting settings is not suggested`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the other source is tried', async () => h.writes.includes('voice_audio_source=mic') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    h.voice.test.peak = 0.4; h.voice.test.cutoff = 0.97; h.voice.test.fired = 0;
    await eventually('the score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 0 of 3. Best score 0.40, needs 0.97.' || await text(p, 'voice-tuning-progress'));
    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.doesNotMatch(await text(p, 'voice-tuning-progress'), /Heard best with/, 'the starting settings heard better');
    await p.click('#voice-tuning-save');
    await eventually('saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    assert.equal(h.settings.voice_audio_source, 'voice_recognition', 'the starting source is kept');
  });

  test(`${engine.name}: a tried setting that heard no better at the score shown is not suggested`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.97107846; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('heard three times', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the other source is tried', async () => h.writes.includes('voice_audio_source=mic') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    h.voice.test.peak = 0.975; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('the score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 3 of 3. Best score 0.97, needs 0.97.' || await text(p, 'voice-tuning-progress'));
    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.doesNotMatch(await text(p, 'voice-tuning-progress'), /Heard best with/, 'a tie keeps the starting settings');
    await p.click('#voice-tuning-save');
    await eventually('saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    assert.equal(h.settings.voice_audio_source, 'voice_recognition', 'the starting source is kept');
  });

  test(`${engine.name}: the comparison tries capture routes one at a time and saves the one that heard best`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.6; h.voice.test.cutoff = 0.97; h.voice.test.fired = 0;
    h.voice.lastTest = { ...h.voice.test, state: 'done', remaining_ms: 0 };
    h.voice.test = null;
    await eventually('the test ran out', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));
    const groups = await p.locator('#voice-tuning-source optgroup').evaluateAll((g) => g.map((x) => x.label));
    assert.deepEqual(groups, ['Audio source', 'Capture rate', 'Capture channels'], 'the capture route settings are offered beside the source');

    // Two channels first: it hears the wake word twice.
    await p.selectOption('#voice-tuning-source', 'voice_capture_channels=2');
    await p.click('#voice-tuning-try');
    await eventually('two channels are tried', async () => h.writes.includes('voice_capture_channels=2') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    h.voice.test.peak = 0.98; h.voice.test.cutoff = 0.97; h.voice.test.fired = 2;
    await eventually('the score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 2 of 3. Best score 0.98, needs 0.97.' || await text(p, 'voice-tuning-progress'));

    // Then 48 kHz on its own: channels go back to where the wizard started, and it hears nothing.
    await p.selectOption('#voice-tuning-source', 'voice_capture_rate=48000');
    await p.click('#voice-tuning-try');
    await eventually('48 kHz is tried alone', async () => h.writes.includes('voice_capture_rate=48000') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    assert.deepEqual(h.writes, ['voice_capture_channels=2', 'voice_capture_channels=auto', 'voice_capture_rate=48000']);
    assert.match(await text(p, 'voice-tuning-source-results'), /^Capture channels: Two: heard 2 of 3, best score 0\.98$/);
    h.voice.test.peak = 0.4; h.voice.test.cutoff = 0.97; h.voice.test.fired = 0;
    await eventually('the second score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 0 of 3. Best score 0.40, needs 0.97.' || await text(p, 'voice-tuning-progress'));

    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.match(await text(p, 'voice-tuning-progress'), /Heard best with Capture channels: Two/);
    h.writes.length = 0;
    await p.click('#voice-tuning-save');
    await eventually('the best route is saved', async () => (await text(p, 'voice-tuning-status')) === 'Saved.' || await text(p, 'voice-tuning-status'));
    assert.deepEqual(h.writes.filter((w) => w.startsWith('voice_capture') || w.startsWith('voice_audio')), ['voice_capture_rate=auto', 'voice_capture_channels=2']);
    assert.equal(h.settings.voice_capture_rate, 'auto');
    assert.equal(h.settings.voice_capture_channels, '2');
    assert.equal(h.settings.voice_audio_source, 'voice_recognition');
  });

  test(`${engine.name}: a setting the panel could not open, or heard beside a refused put-back, is never compared`, async (t) => {
    const { p, h } = await open(t);
    await p.click('#voice-tuning-start');
    await eventually('the wake word step', async () => (await text(p, 'voice-tuning-step')) === 'Step 3 of 4: the wake word' || await text(p, 'voice-tuning-step'), 12000);
    h.voice.test.peak = 0.6; h.voice.test.cutoff = 0.97; h.voice.test.fired = 0;
    h.voice.lastTest = { ...h.voice.test, state: 'done', remaining_ms: 0 };
    h.voice.test = null;
    await eventually('the test ran out', async () => !(await p.locator('#voice-tuning-next').isDisabled()));
    await p.click('#voice-tuning-next');
    await eventually('the source step', async () => (await text(p, 'voice-tuning-step')) === 'Step 4 of 4: compare settings (optional)' || await text(p, 'voice-tuning-step'));

    // 48 kHz is accepted as a setting, but the panel cannot open it and listens on its standard route instead,
    // where the wake word happens to fire three times.
    h.unopened.add('voice_capture_rate=48000');
    await p.selectOption('#voice-tuning-source', 'voice_capture_rate=48000');
    await p.click('#voice-tuning-try');
    await eventually('48 kHz is tried', async () => h.writes.includes('voice_capture_rate=48000') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('the score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 3 of 3. Best score 0.99, needs 0.97.' || await text(p, 'voice-tuning-progress'));

    // Two channels next: the rate goes back first, and two channels open as asked and hear twice.
    await p.selectOption('#voice-tuning-source', 'voice_capture_channels=2');
    await p.click('#voice-tuning-try');
    await eventually('two channels are tried', async () => h.writes.includes('voice_capture_channels=2') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    assert.equal(await text(p, 'voice-tuning-source-results'), 'Capture rate: 48 kHz: the panel could not use this setting, so it was not compared');
    h.voice.test.peak = 0.98; h.voice.test.cutoff = 0.97; h.voice.test.fired = 2;
    await eventually('the second score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 2 of 3. Best score 0.98, needs 0.97.' || await text(p, 'voice-tuning-progress'));

    // Then the other audio source, but the panel refuses to put the channels back, so what it hears next is
    // not the source on its own, however well it hears.
    h.refuse.add('voice_capture_channels=auto');
    await p.selectOption('#voice-tuning-source', 'voice_audio_source=mic');
    await p.click('#voice-tuning-try');
    await eventually('the other source is tried', async () => h.writes.includes('voice_audio_source=mic') && h.voice.test !== null || JSON.stringify(h.writes), 6000);
    h.voice.test.peak = 0.99; h.voice.test.cutoff = 0.97; h.voice.test.fired = 3;
    await eventually('the third score is read', async () => (await text(p, 'voice-tuning-progress')) === 'Heard 3 of 3. Best score 0.99, needs 0.97.' || await text(p, 'voice-tuning-progress'));
    h.refuse.clear();

    await p.click('#voice-tuning-skip');
    await eventually('the suggestions', async () => (await text(p, 'voice-tuning-step')) === 'Suggested settings' || await text(p, 'voice-tuning-step'));
    assert.match(await text(p, 'voice-tuning-source-results'), /Audio source: Microphone: the panel could not use this setting, so it was not compared/);
    assert.match(await text(p, 'voice-tuning-progress'), /Heard best with Capture channels: Two/, 'only a setting heard as asked is suggested');

    await p.click('#voice-tuning-cancel');
    await eventually('cancel restores them', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    assert.equal(h.settings.voice_capture_rate, 'auto');
    assert.equal(h.settings.voice_capture_channels, 'auto', 'the refused put-back is written again');
    assert.equal(h.settings.voice_audio_source, 'voice_recognition');
  });

  // Cancel pressed while the wizard's first request is unanswered. The panel applies level, then Stop,
  // and the level reply lands while Stop's is still outstanding: nothing may start after Stop.
  test(`${engine.name}: Cancel while the wizard is starting starts no wake word test after Stop, and a new wizard runs untouched`, async (t) => {
    const { p, h } = await open(t);
    const pageErrors = [];
    p.on('pageerror', (e) => pageErrors.push(e.message));
    h.replies.holdNext.push('level', 'stop');
    await p.click('#voice-tuning-start');
    await eventually('the level reply is held', async () => h.holding('level') || JSON.stringify(sent(h)));
    await p.click('#voice-tuning-cancel');
    await eventually('Cancel sends Stop and its reply is held', async () => h.holding('stop') || JSON.stringify(sent(h)));
    h.answer('level');
    await new Promise((resolve) => setTimeout(resolve, 500));
    assert.deepEqual(sent(h), ['level', 'stop'], 'the late level reply sends no wake word test');
    h.answer('stop');
    await eventually('cancelled', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    await new Promise((resolve) => setTimeout(resolve, 800));
    assert.deepEqual(sent(h), ['level', 'stop'], 'no wake word test after Cancel');
    assert.equal(h.voice.test, null, 'the panel answers the wake word again');
    assert.equal(h.voice.session, null);
    assert.equal(await p.locator('#voice-tuning-wizard').isHidden(), true, 'the wizard stays closed');
    assert.equal(await p.locator('#voice-tuning-start').isHidden(), false);
    assert.equal(await text(p, 'voice-level-toggle'), 'Show the microphone level', 'the late level reply does not leave the meter on');
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
    assert.deepEqual(pageErrors, []);

    // A wizard cancelled before its level reply lands, then a new wizard: the old reply must not drive the new one.
    h.voice.actions.length = 0;
    h.replies.holdNext.push('level', 'stop');
    await p.click('#voice-tuning-start');
    await eventually('the second level reply is held', async () => h.holding('level') || JSON.stringify(sent(h)));
    await p.click('#voice-tuning-cancel');
    await eventually('Stop is held', async () => h.holding('stop') || JSON.stringify(sent(h)));
    h.answer('stop');
    await eventually('cancelled again', async () => (await p.locator('#voice-tuning-wizard').isHidden()) || await text(p, 'voice-tuning-status'));
    await p.click('#voice-tuning-start');
    await eventually('the new wizard reaches the quiet step', async () => (await text(p, 'voice-tuning-step')) === 'Step 1 of 4: the room' && sent(h).length === 4 || JSON.stringify(sent(h)));
    assert.deepEqual(sent(h), ['level', 'stop', 'level', 'wake_test']);
    h.answer('level');
    await new Promise((resolve) => setTimeout(resolve, 500));
    assert.deepEqual(sent(h), ['level', 'stop', 'level', 'wake_test'], 'the old wizard\'s reply sends nothing for the new one');
    await eventually('the new wizard keeps its own timing', async () => (await text(p, 'voice-tuning-step')) === 'Step 2 of 4: your voice' || await text(p, 'voice-tuning-step'), 5000);
    assert.equal(await p.locator('#voice-tuning-wizard').isHidden(), false);
    await p.click('#voice-tuning-cancel');
    await eventually('the new wizard cancels', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
    assert.deepEqual(pageErrors, []);

    // The owner's own diagnostics still work after it all.
    h.voice.actions.length = 0;
    await p.click('#voice-wake-test');
    await eventually('the wake word test starts', async () => (await text(p, 'voice-wake-test')) === 'Stop the test' || await text(p, 'voice-wake-test'));
    await p.click('#voice-wake-test');
    await eventually('and stops', async () => h.voice.session === null && sent(h).join() === 'wake_test,stop' || JSON.stringify(sent(h)));
  });

  test(`${engine.name}: Cancel while the wake word step's test is starting leaves the wizard closed`, async (t) => {
    const { p, h } = await open(t);
    const pageErrors = [];
    p.on('pageerror', (e) => pageErrors.push(e.message));
    await p.click('#voice-tuning-start');
    await eventually('the speaking step', async () => (await text(p, 'voice-tuning-step')) === 'Step 2 of 4: your voice' || await text(p, 'voice-tuning-step'), 6000);
    h.replies.holdNext.push('wake_test');
    await eventually('the step 3 test reply is held', async () => h.holding('wake_test') || JSON.stringify(sent(h)), 9000);
    await p.click('#voice-tuning-cancel');
    await eventually('cancelled', async () => (await text(p, 'voice-tuning-status')) === 'Cancelled. The settings are as they were.' || await text(p, 'voice-tuning-status'));
    h.answer('wake_test');
    await new Promise((resolve) => setTimeout(resolve, 800));
    assert.equal(await p.locator('#voice-tuning-wizard').isHidden(), true, 'the wizard stays closed');
    assert.equal(await text(p, 'voice-tuning-status'), 'Cancelled. The settings are as they were.');
    assert.equal(await text(p, 'voice-wake-test'), 'Test the wake word', 'the late reply is not taken for a running test');
    assert.deepEqual(sent(h), ['level', 'wake_test', 'wake_test', 'stop'], 'nothing starts after Stop');
    assert.deepEqual(await p.evaluate(() => window.__uncaught), []);
    assert.deepEqual(pageErrors, []);
  });
}

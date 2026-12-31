import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

// Talk on a card that plays a camera. The app is stood in for by window.haPaneldV2, which answers as it does; whether
// the camera takes sound by window.takes, which Home Assistant's camera/webrtc/offer answers from.
const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
const ACTIONS = [{ action: 'UNLOCK', title: 'Unlock' }, { action: 'COMING', title: 'On my way' }];

function prepare() {
  const host = document.querySelector('home-assistant');
  host.attachShadow({ mode: 'open' }).innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>';
  Object.assign(window, { asked: [], offers: [], sessions: 0, takes: true, offered: true, removed: 0, answers: [], refuse: false, left: 0, listeners: new Set() });
  window.say = (message) => window.listeners.forEach((heard) => heard({ data: JSON.stringify(message) }));
  window.haPaneldV2 = {
    addEventListener: (_, heard) => window.listeners.add(heard), removeEventListener: (_, heard) => window.listeners.delete(heard),
    postMessage(m) {
      m = JSON.parse(m);
      if (m.type === 'talkQuery') queueMicrotask(() => window.say({ type: 'talkState', offered: window.offered }));
      if (m.type === 'talkStop') queueMicrotask(() => window.say({ type: 'talkEnded', reason: 'hung_up' }));
      if (m.type === 'notificationCallback') window.asked.push(`tap ${m.payload.action || 'dismiss'}`);
      if (/^call(Ring|RingEnd|Answer)$/.test(m.type)) window.asked.push(m.type);
      if (/^talk(Start|Stop)$|^notificationLive$/.test(m.type)) window.asked.push(m.type === 'talkStart' ? `${m.type} ${m.payload.camera}` : m.type === 'talkStop' ? m.type : `live ${m.payload.live}`);
    },
  };
  // The browser's own offer where it has one: what Home Assistant is sent is then a real one.
  window.RTCPeerConnection ||= class { addTransceiver(_, { direction }) { this.direction = direction; } createOffer() { return Promise.resolve({ sdp: `m=audio 9 UDP/TLS/RTP/SAVPF 0\r\na=${this.direction}\r\n` }); } close() {} };
  const picture = async () => {
    const c = Object.assign(document.createElement('canvas'), { width: 960, height: 960 }); c.getContext('2d').fillRect(0, 0, 960, 960);
    return new Response(await new Promise((done) => c.toBlob(done, 'image/png')));
  };
  host.hass = {
    themes: { darkMode: false }, auth: { data: { hassUrl: 'http://ha.test' } }, connected: true, states: {},
    callApi: (_, path) => Promise.resolve({ entity_id: path.slice(7), state: 'idle', attributes: { supported_features: 2 } }),
    fetchWithAuth: async (path) => Object.defineProperty(await picture(), 'url', { value: 'http://ha.test' + path }),
    connection: {
      addEventListener() {}, removeEventListener() {},
      subscribeMessage(cb, message, options) {
        if (message.type === 'panel_assistant/call/answer') {
          window.answers.push([message.call, options]); window.call = cb;
          if (window.stuck) return new Promise((done) => { window.unstick = () => done(() => { window.left++; return Promise.resolve(); }); });
          return window.refuse ? Promise.reject(new Error('not_found')) : Promise.resolve(() => { window.left++; return Promise.resolve(); });
        }
        if (message.type !== 'camera/webrtc/offer') { window.q = cb; queueMicrotask(() => cb({ type: 'current', notifications: {} })); return Promise.resolve(() => {}); }
        window.offers.push(message); window.sessions++;
        queueMicrotask(() => { cb({ type: 'session', session_id: 's' }); cb(window.takes ? { type: 'answer', answer: 'v=0' } : { type: 'error', code: 'webrtc_offer_failed', message: 'codecs not matched' }); });
        return Promise.resolve(() => { window.sessions--; return Promise.resolve(); });
      },
    },
    callService(_, __, data) { window.removed++; window.q({ type: 'removed', notifications: { [data.notification_id]: null } }); return Promise.resolve(); },
  };
  customElements.define('ha-camera-stream', class extends HTMLElement {
    connectedCallback() {
      const v = document.createElement('video'), since = performance.now(); v.style.cssText = 'display:block;width:100%;height:100%';
      Object.defineProperties(v, { videoWidth: { get: () => (performance.now() - since > 500 ? 960 : 0) }, videoHeight: { get: () => 960 } });
      v.getVideoPlaybackQuality = () => ({ totalVideoFrames: Math.floor((performance.now() - since) / 1000 * 24), droppedVideoFrames: 0 });
      this.attachShadow({ mode: 'open' }).appendChild(v);
    }
  });
}
async function page(browser, { width = 480, height = 480, setup } = {}) {
  const p = await (await browser.newContext({ viewport: { width, height } })).newPage();
  await p.clock.install();
  await p.route('http://ha.test/', (route) => route.fulfill({ contentType: 'text/html', body: '<!doctype html><body style="margin:0"><home-assistant></home-assistant>' }));
  await p.goto('http://ha.test/');
  await p.evaluate(prepare);
  if (setup) await p.evaluate(setup);
  await p.addScriptTag({ content: asset });
  await p.evaluate(() => window.__panelNotifications.screen(true));
  await p.clock.runFor(20);
  return p;
}
const notify = (p, id, message = 'The doorbell rang.') => p.evaluate(({ id, message }) => window.q({ type: 'added', notifications: { [id]: { notification_id: id, title: 'Someone is at the door', message } } }), { id, message });
const ring = async (p, id, value = {}) => { await notify(p, id); return p.evaluate((v) => window.__panelNotifications.show(v), { id, prominence: 'active', camera: 'camera.door', actions: ACTIONS, ...value }); };
const say = (p, type, more = {}) => p.evaluate((m) => window.say(m), { type, ...more });
const look = (p) => p.evaluate(() => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  const card = s.getElementById('notification-arrival'), talk = s.getElementById('notification-talk');
  return {
    card: !card.hidden, title: s.getElementById('notification-title').textContent, message: s.getElementById('notification-message').textContent,
    live: !card.hidden && s.getElementById('notification-badge').textContent === 'Live',
    off: Array.from(s.querySelectorAll('button')).filter((b) => b.offsetParent !== null && b.disabled).map((b) => b.textContent.trim()),
    talk: talk.offsetParent === null ? null : talk.textContent + (talk.disabled ? ' (off)' : ''), count: s.getElementById('notification-count').textContent,
    buttons: Array.from(s.querySelectorAll('button')).filter((b) => b.offsetParent !== null).map((b) => { const r = b.getBoundingClientRect(); return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, cut: b.scrollWidth > b.clientWidth + 1 }; }),
    asked: window.asked, offers: window.offers, sessions: window.sessions,
  };
});
/** Page time moves on by ms, with room between for the pictures the browser really draws. */
const pass = async (p, ms) => { for (let left = ms; left > 0; left -= 1000) { await p.clock.runFor(Math.min(left, 1000)); await new Promise((r) => setTimeout(r, 5)); } };
const until = async (p, done, what) => {
  for (let i = 0; i < 60; i++) { const now = await look(p); if (done(now)) return now; await pass(p, 100); }
  assert.fail(`${what}: ${JSON.stringify(await look(p))}`);
};
const press = (p, id) => p.evaluate((id) => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById(id).click(), id);
/** Every button but Talk, pressed as if the card had not yet turned it off. */
const pressAll = (p) => p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.querySelectorAll('button').forEach((b) => { if (b.offsetParent !== null && b.id !== 'notification-talk') { b.disabled = false; b.click(); } }));
/** A live card with Talk on it, settled. */
const ready = async (p, value) => { await ring(p, 'door', value); await until(p, (s) => s.live && s.talk === 'Talk', 'Talk'); await pass(p, 700); };
/** In a conversation for longer than a double tap takes. */
const talking = async (p, value) => { await ready(p, value); await press(p, 'notification-talk'); await say(p, 'talkConnected'); await pass(p, 700); };

for (const engine of Object.keys(engines)) {
  const check = (name, options, run) => test(`${engine}: ${name}`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    await run(await page(browser, options));
  });

  check('Talk asks the app, and Hang up ends it', {}, async (p) => {
    await ready(p);
    const before = await look(p);
    assert.equal(before.offers.length, 1);
    assert.deepEqual([before.offers[0].entity_id, /a=sendonly/.test(before.offers[0].offer), before.sessions], ['camera.door', true, 0], 'asked by an offer that only sends, and given up at once');
    await press(p, 'notification-talk');
    assert.equal((await look(p)).talk, 'Connecting…');
    await say(p, 'talkConnected');
    assert.equal((await look(p)).talk, 'Hang up');
    await pass(p, 700); await press(p, 'notification-talk');
    const after = await look(p);
    assert.deepEqual([after.talk, after.card, after.asked], ['Talk', true, ['live true', 'talkStart camera.door', 'talkStop', 'live true']]);
  });

  check('the next card of the same camera has Talk too, without asking the camera again', {}, async (p) => {
    await ready(p);
    await press(p, 'notification-dismiss');
    await until(p, (s) => !s.card, 'dismissed');
    await ring(p, 'again');
    const now = await until(p, (s) => s.live && s.talk === 'Talk', 'Talk');
    assert.equal(now.offers.length, 1);
  });

  const RING = { camera: undefined, actions: undefined, timeout: 30, prominence: 'time-sensitive', call: 'kitchen-1' };
  const words = async (p) => { const { talk, title, message, card, asked } = await look(p); return { talk, title, message, card, asked: asked.filter((said) => !said.startsWith('live')) }; };
  const called = async (p, value = {}) => { await ring(p, 'call', { ...RING, ...value }); await pass(p, 700); };
  const takeBack = (p) => p.evaluate(() => window.q({ type: 'removed', notifications: { call: null } }));

  check('a call rings until Answer, talks hands-free, and Hang up ends it at the other end', {}, async (p) => {
    await called(p);
    assert.equal((await look(p)).talk, 'Answer');
    await pass(p, 6000);
    assert.deepEqual((await words(p)).asked, ['callRing', 'callRing', 'callRing'], 'every 3 s');
    await press(p, 'notification-talk');
    assert.deepEqual((await words(p)).asked.slice(-2), ['callRingEnd', 'callAnswer']);
    assert.equal(await p.evaluate(() => window.answers.length), 0, 'the panel opens its microphone first');
    await say(p, 'talkConnected');
    assert.deepEqual(await p.evaluate(() => window.answers), [['kitchen-1', { resubscribe: false }]]);
    // Home Assistant takes the ring back from every panel once one has answered.
    await takeBack(p);
    await p.evaluate(() => window.call({ kind: 'talking', caller: 'Kitchen' }));
    await pass(p, 40000);
    const talking = await words(p);
    assert.deepEqual([talking.talk, talking.title, talking.message, talking.asked.length], ['Hang up', 'Kitchen', 'In a call', 5], 'it no longer rings, and has no end of its own');
    assert.equal((await look(p)).buttons.length, 1, 'Hang up alone');
    await press(p, 'notification-talk');
    assert.deepEqual([(await words(p)).card, (await words(p)).asked.at(-1), await p.evaluate(() => window.left)], [false, 'talkStop', 1]);
  });

  check('the other end hanging up, or the panel closing its microphone, ends it', {}, async (p) => {
    await called(p);
    await press(p, 'notification-talk'); await say(p, 'talkConnected'); await takeBack(p);
    await p.evaluate(() => window.call({ kind: 'end' }));
    assert.deepEqual([(await words(p)).card, (await words(p)).asked.at(-1)], [false, 'talkStop']);
    await notify(p, 'again'); await p.evaluate((v) => window.__panelNotifications.show(v), { ...RING, camera: undefined, id: 'again', call: 'kitchen-2' }); await pass(p, 700);
    await press(p, 'notification-talk'); await say(p, 'talkConnected');
    const left = await p.evaluate(() => window.left);
    await say(p, 'talkEnded', { reason: 'muted' });
    assert.deepEqual([(await words(p)).card, await p.evaluate(() => window.left)], [false, left + 1], 'Panel Assistant is told');
  });

  check('Decline takes the ring back, and nobody opens a microphone', {}, async (p) => {
    await called(p);
    const buttons = await p.evaluate(() => Array.from(document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.querySelectorAll('button')).filter((b) => b.offsetParent !== null).map((b) => b.querySelector('.lbl').textContent));
    assert.deepEqual(buttons, ['Answer', 'Decline']);
    await p.evaluate(() => {
      const hass = document.querySelector('home-assistant').hass, dismiss = hass.callService;
      hass.callService = (...args) => { window.finish = () => dismiss(...args); };
    });
    await press(p, 'notification-dismiss');
    assert.deepEqual((await words(p)).asked, ['callRing', 'callRingEnd'], 'before Home Assistant removes the card');
    await pass(p, 5000);
    await p.evaluate(() => window.finish());
    const after = await words(p);
    assert.deepEqual([after.card, after.asked, await p.evaluate(() => window.removed)], [false, ['callRing', 'callRingEnd'], 1]);
  });

  for (const [why, end] of [
    ['Home Assistant taking the call back', takeBack],
    ['removing the renderer', (p) => p.evaluate(() => window.__panelNotifications.teardown())],
    ['leaving the dashboard', (p) => p.evaluate(() => window.dispatchEvent(new Event('pagehide')))],
  ]) check(`${why} stops the ring immediately`, {}, async (p) => {
    await called(p);
    await end(p);
    assert.deepEqual(await p.evaluate(() => window.asked), ['callRing', 'callRingEnd']);
    await pass(p, 5000);
    assert.equal(await p.evaluate(() => window.asked.length), 2);
  });

  check('a call taken elsewhere, or a microphone that is muted, opens nothing', {}, async (p) => {
    await called(p);
    await press(p, 'notification-talk');
    await say(p, 'talkEnded', { reason: 'muted' });
    assert.equal((await look(p)).talk, 'Microphone muted (off)');
    await pass(p, 3100);
    assert.equal((await look(p)).talk, 'Answer', 'it still rings');
    assert.deepEqual((await words(p)).asked, ['callRing', 'callRingEnd', 'callAnswer', 'callRing']);
    await p.evaluate(() => { window.refuse = true; });
    await press(p, 'notification-talk'); await say(p, 'talkConnected');
    await takeBack(p);
    assert.deepEqual([(await words(p)).card, (await words(p)).asked.at(-1)], [false, 'talkStop']);
    await pass(p, 5000);
    assert.equal((await words(p)).asked.at(-1), 'talkStop', 'and stays quiet');
  });

  check('a screen that goes dark as the microphone opens answers nothing', {}, async (p) => {
    await called(p);
    await press(p, 'notification-talk');
    await p.evaluate(() => { window.__panelNotifications.screen(false); window.say({ type: 'talkConnected' }); });
    assert.deepEqual([await p.evaluate(() => window.answers.length), (await words(p)).asked.at(-1)], [0, 'talkStop']);
  });

  check('an answer Home Assistant never takes gives the microphone back', {}, async (p) => {
    await called(p);
    await p.evaluate(() => { window.stuck = true; });
    await press(p, 'notification-talk'); await say(p, 'talkConnected');
    await pass(p, 9000);
    assert.notEqual((await words(p)).asked.at(-1), 'talkStop');
    await pass(p, 2000);
    assert.equal((await words(p)).asked.filter((a) => a === 'talkStop').length, 1);
    await p.evaluate(() => window.unstick());
    await pass(p, 100);
    assert.equal(await p.evaluate(() => window.left), 1, 'one that comes too late is let go');
  });

  check('a call shows its caller, goes on without the picture, and ends with the lit screen', {}, async (p) => {
    await called(p, { camera: 'camera.kitchen' });
    await until(p, (s) => s.live && s.talk === 'Answer', 'the caller');
    assert.equal((await look(p)).offers.length, 0, 'the camera is not asked whether it takes sound');
    await press(p, 'notification-talk'); await say(p, 'talkConnected'); await takeBack(p);
    await pass(p, 130000);
    assert.deepEqual([(await look(p)).live, (await look(p)).talk], [true, 'Hang up'], 'for as long as the call lasts');
    await p.evaluate(() => window.__panelNotifications.screen(false));
    assert.equal((await words(p)).asked.at(-1), 'talkStop');
  });

  check('no Talk for a camera that takes no sound', { setup: () => { window.takes = false; } }, async (p) => {
    await ring(p, 'door'); await until(p, (s) => s.live, 'live');
    const now = await look(p);
    assert.deepEqual([now.talk, now.offers.length, now.sessions], [null, 1, 0]);
  });

  check('no Talk, and no question to the camera, on a panel that cannot talk', { setup: () => { window.offered = false; } }, async (p) => {
    await ring(p, 'door'); await until(p, (s) => s.live, 'live');
    const now = await look(p);
    assert.deepEqual([now.talk, now.offers.length], [null, 0]);
  });

  check('a finger already on its way does not open the microphone when Talk appears under it', {}, async (p) => {
    await ring(p, 'door'); await until(p, (s) => s.talk === 'Talk', 'Talk');
    await press(p, 'notification-talk');
    assert.ok(!(await look(p)).asked.some((a) => a.startsWith('talkStart')));
  });

  check('card, picture and countdown wait for the conversation', {}, async (p) => {
    await talking(p, { timeout: 60 });
    const left = (await look(p)).count;
    assert.equal(left, '', 'nothing counts down');
    await pass(p, 5 * 60_000);
    let now = await look(p);
    assert.deepEqual([now.card, now.live, now.talk], [true, true, 'Hang up'], 'five minutes on');
    await press(p, 'notification-talk');
    now = await look(p);
    assert.match(now.count, /^0:5\d$/, 'the time it had left');
    await pass(p, 60_000);
    assert.equal((await look(p)).card, false);
  });

  check('talking again after the picture\'s time was up brings the picture back', {}, async (p) => {
    await ready(p); await pass(p, 125_000);
    assert.equal((await look(p)).live, false);
    await press(p, 'notification-talk'); await say(p, 'talkConnected');
    await until(p, (s) => s.live && s.talk === 'Hang up', 'live again');
  });

  check('Home Assistant taking the notification back leaves the card until Hang up', {}, async (p) => {
    await talking(p);
    await p.evaluate(() => window.q({ type: 'removed', notifications: { door: null } }));
    let now = await look(p);
    assert.deepEqual([now.card, now.live, now.talk, now.off], [true, true, 'Hang up', ['Unlock', 'On my way', 'Dismiss']]);
    await press(p, 'notification-talk');
    now = await look(p);
    assert.deepEqual([now.card, now.asked.filter((a) => a === 'talkStop').length], [false, 1]);
  });

  for (const [kind, actions, off, after] of [
    ['a card of text alone', undefined, ['Dismiss'], [true, 'New text', []]],
    ['a card with buttons', ACTIONS, ['Unlock', 'On my way', 'Dismiss'], [false]], // its buttons were not sent for the new text
  ]) check(`nothing but Hang up works on ${kind} whose notification was replaced meanwhile`, {}, async (p) => {
    await talking(p, { actions });
    assert.deepEqual((await look(p)).off, []);
    await notify(p, 'door', 'New text');
    let now = await look(p);
    assert.deepEqual([now.message, now.talk, now.off], ['The doorbell rang.', 'Hang up', off]);
    await pressAll(p);
    now = await look(p);
    assert.deepEqual([now.card, now.talk, now.asked.filter((a) => a.startsWith('tap'))], [true, 'Hang up', []]);
    assert.equal(await p.evaluate(() => window.removed), 0, 'nobody has seen the new text yet');
    await press(p, 'notification-talk');
    now = await look(p);
    assert.deepEqual([now.card, now.message, now.off].slice(0, after.length), after);
  });

  check('new text is not lost when a critical card ends the conversation', {}, async (p) => {
    await talking(p, { actions: undefined });
    await notify(p, 'door', 'New text');
    await notify(p, 'fire', 'Kitchen'); await p.evaluate(() => window.__panelNotifications.show({ id: 'fire', prominence: 'critical' }));
    assert.equal((await look(p)).message, 'Kitchen');
    await press(p, 'notification-dismiss');
    await until(p, (s) => s.card && s.message === 'New text', 'the new text');
  });

  check('a second camera opened by a gesture ends the conversation with the first and takes its place', {}, async (p) => {
    const open = (id) => p.evaluate((camera) => window.__panelNotifications.camera(camera), id);
    await open('camera.door'); await until(p, (s) => s.live && s.talk === 'Talk', 'Talk'); await pass(p, 700);
    await press(p, 'notification-talk'); await say(p, 'talkConnected');
    assert.equal(await open('camera.back'), true);
    const now = await until(p, (s) => s.live && s.talk === 'Talk' && s.title === 'back', 'the second camera');
    assert.equal(now.asked.filter((a) => a === 'talkStop').length, 1);
    await pass(p, 700); await press(p, 'notification-talk');
    assert.equal((await look(p)).asked.at(-1), 'talkStart camera.back');
  });

  check('another card waits behind a conversation, but a critical one ends it', {}, async (p) => {
    await talking(p);
    await notify(p, 'post'); await p.evaluate(() => window.__panelNotifications.show({ id: 'post', prominence: 'time-sensitive' }));
    assert.deepEqual((await look(p)).talk, 'Hang up');
    await p.evaluate(() => window.q({ type: 'added', notifications: { fire: { notification_id: 'fire', title: 'Smoke', message: 'Kitchen' } } }));
    await p.evaluate(() => window.__panelNotifications.show({ id: 'fire', prominence: 'critical' }));
    const now = await look(p);
    assert.deepEqual([now.title, now.asked.at(-2), now.asked.at(-1)], ['Smoke', 'talkStop', 'live false']);
  });

  for (const [why, end, talk = null] of [
    ['Dismiss', (p) => press(p, 'notification-dismiss'), 'Talk (off)'], // the card waits for Home Assistant to take it back
    ['a dark screen', (p) => p.evaluate(() => window.__panelNotifications.screen(false))],
    ['notifications switched off', (p) => p.evaluate(() => window.__panelNotifications.clear())],
  ]) check(`${why} ends the conversation`, {}, async (p) => {
    await talking(p); await end(p);
    const now = await look(p);
    assert.deepEqual([now.asked.filter((a) => a === 'talkStop').length, now.talk], [1, talk]);
  });

  check('the button says why there is no conversation, then offers it again', {}, async (p) => {
    await ready(p);
    for (const [reason, said, connected] of [['muted', 'Microphone muted'], ['busy', 'Microphone in use'], ['refused', 'Could not connect'], ['lost', 'Could not connect'], ['lost', 'Connection lost', true]]) {
      await press(p, 'notification-talk'); if (connected) await say(p, 'talkConnected'); await say(p, 'talkEnded', { reason });
      assert.equal((await look(p)).talk, `${said} (off)`);
      await pass(p, 3100);
      assert.equal((await look(p)).talk, 'Talk');
    }
  });

  for (const [width, height] of [[480, 480], [720, 720], [1280, 800], [800, 1280], [1920, 1080]]) {
    check(`every button is whole and on the screen at ${width} by ${height}`, { width, height }, async (p) => {
      await ready(p, { actions: [...ACTIONS, { action: 'IGNORE', title: 'Ask to come back later' }] });
      const fits = async (what) => {
        const { buttons } = await look(p);
        assert.equal(buttons.length, 5, what);
        for (const b of buttons) assert.ok(b.left >= 0 && b.top >= 0 && b.right <= width && b.bottom <= height && !b.cut, `${what}: ${JSON.stringify(b)}`);
      };
      await fits('Talk');
      await press(p, 'notification-talk'); await fits('Connecting');
      await say(p, 'talkConnected'); await fits('Hang up');
      if (process.env.SHOTS) await p.screenshot({ path: `${process.env.SHOTS}/${engine}-${width}x${height}.png` });
    });
  }
}

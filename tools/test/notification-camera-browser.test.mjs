import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

// A notification card that plays the camera its sender named. Home Assistant's player is stood in for by an element of
// the same name whose video reports the size and frames a test gives it (window.stream); its still by window.still.
const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
const ACTIONS = [{ action: 'UNLOCK', title: 'Unlock' }, { action: 'COMING', title: 'On my way' }];

function prepare() {
  const host = document.querySelector('home-assistant');
  host.attachShadow({ mode: 'open' }).innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>';
  Object.assign(window, { posts: [], fetched: [], sizes: [], stateReads: [], urls: new Set(), drawing: new Set(), players: 0, hiddenPage: false,
    still: { width: 960, height: 960 }, stream: { width: 960, height: 960, fps: 24 } });
  window.haPaneldV2 = { postMessage(m) { m = JSON.parse(m); if (m.type === 'notificationLive') window.posts.push(m.payload.live); } };
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => window.hiddenPage });
  const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
  URL.createObjectURL = (b) => { const u = create(b); window.urls.add(u); return u; };
  URL.revokeObjectURL = (u) => { window.urls.delete(u); revoke(u); };
  // A picture is being drawn from its request until the page has decoded it or given it up.
  const decode = Image.prototype.decode;
  Image.prototype.decode = function () { return decode.call(this).finally(() => window.drawing.delete(window.drawing.values().next().value)); };
  const picture = async ({ width, height }) => {
    const c = Object.assign(document.createElement('canvas'), { width, height }); c.getContext('2d').fillRect(0, 0, width, height);
    return new Response(await new Promise((done) => c.toBlob(done, 'image/png')));
  };
  host.hass = {
    themes: { darkMode: false }, auth: { data: { hassUrl: 'http://ha.test' } }, connected: true,
    states: new Proxy({}, { get(_, id) { window.stateReads.push(String(id)); } }),
    callApi: (method, path) => { window.fetched.push(`${method} ${path}`); return window.state === null ? Promise.reject(new Error('404')) : Promise.resolve({ entity_id: path.slice(7), state: window.state || 'idle', attributes: { supported_features: window.features ?? 2 } }); },
    fetchWithAuth: async (path, { signal }) => {
      window.fetched.push(path.split('?')[0]);
      let shape = path.startsWith('/api/camera_proxy/') ? window.still : { width: 64, height: 64 };
      // As Home Assistant does with a still cut from the camera's video: exactly the size asked for, whatever its shape.
      const [width, height] = ['width', 'height'].map((side) => Number(new URL(path, 'http://ha.test').searchParams.get(side)));
      if (shape?.cut) { window.sizes.push(width ? `${width}x${height}` : 'its own'); if (width) shape = { width, height }; }
      if (shape === 'never') await new Promise(() => {});
      if (!shape) throw new Error('no picture');
      window.drawing.add(signal); signal.addEventListener('abort', () => window.drawing.delete(signal));
      let reply = await picture(shape);
      if (shape.heavy) reply = new Response(new Blob([await reply.blob(), new Uint8Array(2.5 * 1024 * 1024)]));
      return Object.defineProperty(reply, 'url', { value: 'http://ha.test' + path });
    },
    connection: { addEventListener() {}, removeEventListener() {},
      subscribeMessage(cb) { window.q = cb; queueMicrotask(() => cb({ type: 'current', notifications: window.listed || {} })); return Promise.resolve(() => {}); } },
    callService(_, __, data) { window.q({ type: 'removed', notifications: { [data.notification_id]: null } }); return Promise.resolve(); },
  };
  customElements.define('ha-camera-stream', class extends HTMLElement {
    connectedCallback() {
      window.players++; const stream = window.stream, shadow = this.attachShadow({ mode: 'open' });
      if (!stream) return;
      const video = ({ width, height, fps, starts = 500 }) => {
        const v = document.createElement('video'), since = performance.now(), at = () => performance.now() - since;
        v.style.cssText = 'display:block;width:100%;height:100%';
        Object.defineProperties(v, { videoWidth: { get: () => (fps && at() > starts ? width : 0) }, videoHeight: { get: () => height } });
        v.getVideoPlaybackQuality = () => ({ totalVideoFrames: Math.floor(at() / 1000 * 24), droppedVideoFrames: Math.floor(at() / 1000 * (24 - fps)) });
        return v;
      };
      const image = () => { const c = Object.assign(document.createElement('canvas'), { width: 8, height: 8 }); return Object.assign(new Image(), { src: c.toDataURL() }); };
      const media = (kind) => (kind === 'image' ? image() : video(kind));
      shadow.appendChild(media(stream));
      // Home Assistant's player starts with one kind of stream and moves to another when that is ready.
      if (stream.next) setTimeout(() => shadow.replaceChildren(media(stream.next)), stream.next.after ?? 7000);
    }
  });
}
async function page(browser, { width = 480, height = 480, setup, lit = true } = {}) {
  const p = await (await browser.newContext({ viewport: { width, height } })).newPage();
  await p.clock.install({ time: 0 });
  await p.route('http://ha.test/', (route) => route.fulfill({ contentType: 'text/html', body: '<!doctype html><body style="margin:0"><home-assistant></home-assistant>' }));
  await p.goto('http://ha.test/');
  await p.clock.pauseAt(60000);   // from here only the test moves the page's time
  await p.evaluate(prepare);
  if (setup) await p.evaluate(setup);
  await p.addScriptTag({ content: asset });
  if (lit !== null) await p.evaluate((on) => window.__panelNotifications.screen?.(on), lit);
  await p.clock.runFor(20);
  return p;
}
const ring = async (p, id, value = {}) => {
  await p.evaluate(({ id }) => window.q({ type: 'added', notifications: { [id]: { notification_id: id, title: 'Someone is at the door', message: 'The doorbell rang.' } } }), { id });
  return p.evaluate((v) => window.__panelNotifications.show(v), { id, prominence: 'active', camera: 'camera.door', ...value });
};
/** Page time moves on by ms, then waits for the pictures the browser really draws and decodes: they take none of it. */
const step = async (p, ms) => {
  await p.clock.runFor(ms);
  for (const end = Date.now() + 10000; await p.evaluate(() => window.drawing.size); await new Promise((r) => setTimeout(r, 5))) assert.ok(Date.now() < end, 'a picture is drawn');
};
const pass = async (p, ms) => { for (let left = ms; left > 0; left -= 1000) await step(p, Math.min(left, 1000)); };
const look = (p) => p.evaluate(() => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  const card = s.getElementById('notification-arrival'), box = (e) => { const r = (e || s.host).getBoundingClientRect(); return { left: r.left, top: r.top, right: r.right, bottom: r.bottom, width: r.width, height: r.height }; };
  const still = s.getElementById('notification-still'), camera = s.getElementById('notification-live'), players = s.querySelectorAll('ha-camera-stream');
  return {
    card: !card.hidden, players: players.length, muted: players[0]?.muted, entity: players[0]?.stateObj?.entity_id,
    picture: card.hasAttribute('data-layout'), layout: card.getAttribute('data-layout'), badge: s.getElementById('notification-badge')?.textContent ?? '',
    still: !!still?.getAttribute('src') && getComputedStyle(still).visibility === 'visible', image: !s.getElementById('notification-image').hidden,
    title: s.getElementById('notification-title').textContent, box: box(card), camera: box(camera), view: box(s.getElementById('notification-view')),
    words: box(s.querySelector('.content')), message: box(s.getElementById('notification-message')),
    buttons: Array.from(s.querySelectorAll('button')).filter((b) => b.offsetParent !== null).map(box),
    posts: window.posts, urls: window.urls.size, opened: window.players, fetched: window.fetched, stateReads: window.stateReads,
  };
});
const until = async (p, done, what) => {
  for (let i = 0; i < 60; i++) { const now = await look(p); if (done(now)) return now; await step(p, 100); await new Promise((r) => setTimeout(r, 10)); }
  assert.fail(`${what}: ${JSON.stringify(await look(p))}`);
};
const isLive = (s) => s.badge === 'Live' && s.picture;

for (const engine of Object.keys(engines)) {
  const check = (name, options, run) => test(`${engine}: ${name}`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    await run(await page(browser, options));
  });

  check('a card shows its camera, a still first and then live, and ends the stream when it goes', {}, async (p) => {
    assert.equal(await ring(p, 'door', { actions: ACTIONS }), true);
    const still = await until(p, (s) => s.still, 'a still');
    assert.equal(still.badge, 'Not live');
    const live = await until(p, isLive, 'live');
    assert.deepEqual([live.players, live.muted, live.entity, live.still], [1, true, 'camera.door', false]);
    assert.deepEqual(live.posts, [true], 'the app keeps the screen on');
    assert.deepEqual(live.stateReads, [], 'the panel learns no entity from a card');
    await p.evaluate(() => window.q({ type: 'removed', notifications: { door: null } }));
    const gone = await look(p);
    assert.deepEqual([gone.card, gone.players, gone.urls, gone.posts], [false, 0, 0, [true, false]]);
  });

  check('one camera plays at a time', {}, async (p) => {
    await ring(p, 'front'); await until(p, isLive, 'first');
    await ring(p, 'back', { camera: 'camera.back' });
    const second = await until(p, (s) => isLive(s) && s.entity === 'camera.back', 'second');
    assert.equal(second.players, 1);
    await p.evaluate(() => window.q({ type: 'removed', notifications: { back: null } }));
    const first = await until(p, (s) => isLive(s) && s.entity === 'camera.door', 'the card behind it returns');
    assert.equal(first.players, 1);
  });

  check('a dark page plays nothing, and the wake opens a new stream', { setup: () => { window.hiddenPage = true; } }, async (p) => {
    await ring(p, 'door');
    await pass(p, 3000);
    const dark = await look(p);
    assert.deepEqual([dark.card, dark.opened, dark.posts, dark.fetched], [true, 0, [], []]);
    const turn = (hidden) => p.evaluate((h) => { window.hiddenPage = h; document.dispatchEvent(new Event('visibilitychange')); }, hidden);
    await turn(false); await until(p, isLive, 'live after the wake');
    await turn(true);
    const again = await look(p);
    assert.deepEqual([again.card, again.players, again.picture, again.posts], [true, 0, false, [true, false]]);
    await turn(false);
    assert.equal((await until(p, isLive, 'live after the second wake')).opened, 2);
  });

  for (const [name, fps] of [['shows one frame a second', 1], ['connects and never shows a frame', 0]]) {
    check(`a stream that ${name} gives way to a still that stays fresh`, { setup: `window.stream.fps = ${fps}` }, async (p) => {
      await ring(p, 'door');
      await until(p, (s) => s.still || isLive(s), 'a picture');
      await pass(p, 31000);
      const settled = await until(p, (s) => s.players === 0, 'the player is closed');
      assert.deepEqual([settled.badge, settled.still, settled.card], ['Not live', true, true]);
      const before = settled.fetched.length;
      await pass(p, 10000);
      const later = await look(p);
      assert.ok(later.fetched.length > before, 'the still is refreshed');
      assert.deepEqual([later.players, later.opened], [0, 1], 'the stream is not tried again on this card');
      assert.ok(later.urls <= 2, 'one still, and at most the next one');
      await p.evaluate(() => window.q({ type: 'removed', notifications: { door: null } }));
      await until(p, (s) => s.urls === 0, 'every still is released');
    });
  }

  check('a camera stays live when the player moves to another stream', { setup: () => { window.stream.next = { width: 960, height: 960, fps: 24, starts: 0 }; } }, async (p) => {
    await ring(p, 'door'); await until(p, isLive, 'live');
    await pass(p, 40000);
    const later = await look(p);
    assert.deepEqual([isLive(later), later.players, later.opened], [true, 1, 1]);
  });

  check('a moment with no picture while the player moves does not end the stream', { setup: () => { window.stream.next = { width: 960, height: 960, fps: 24, after: 5400, starts: 600 }; } }, async (p) => {
    await ring(p, 'door'); await until(p, isLive, 'live');
    await pass(p, 20000);
    const later = await look(p);
    assert.deepEqual([isLive(later), later.players], [true, 1]);
  });

  check('a stream the player moves to that cannot keep up gives way to a still', { setup: () => { window.stream.next = { width: 960, height: 960, fps: 1, starts: 0 }; } }, async (p) => {
    await ring(p, 'door'); await until(p, isLive, 'live');
    await pass(p, 14000);
    const settled = await until(p, (s) => s.players === 0, 'the player is closed');
    assert.deepEqual([settled.badge, settled.still], ['Not live', true]);
  });

  check('a snapshot the player repeats for a stream it cannot play is not called live', { setup: () => { window.stream = 'image'; } }, async (p) => {
    await ring(p, 'door');
    const settled = await until(p, (s) => s.opened === 1 && s.players === 0 && s.still, 'the player is closed');
    assert.equal(settled.badge, 'Not live');
  });

  for (const [name, next, ms] of [['a snapshot', 'image', 8000], ['one frame a second', { width: 960, height: 960, fps: 1, starts: 0 }, 13500]]) {
    check(`a camera that falls back to ${name} stops being called live before the next still`, { setup: `window.stream.next = ${JSON.stringify(next)}` }, async (p) => {
      await ring(p, 'door'); await until(p, isLive, 'live');
      await p.evaluate(() => { window.still = 'never'; });
      await pass(p, ms);
      const late = await look(p);
      assert.deepEqual([late.badge, late.picture, late.card], ['Not live', true, true]);
    });
  }

  check('a camera without a stream is live as the image it plays', { setup: () => { window.stream = 'image'; window.features = 0; } }, async (p) => {
    await ring(p, 'door'); await until(p, isLive, 'live');
    await pass(p, 12000);
    assert.ok(isLive(await look(p)));
  });

  check('a camera that takes 25 seconds to start still goes live', { setup: () => { window.stream.starts = 25000; } }, async (p) => {
    await ring(p, 'door');
    await pass(p, 24000);
    assert.equal((await look(p)).badge, 'Not live');
    await pass(p, 2000);
    await until(p, isLive, 'live');
  });

  check('a camera with no picture at all leaves the sender\'s own, or the text', { setup: () => { window.still = null; window.state = null; } }, async (p) => {
    await ring(p, 'door', { image: '/local/door.png' });
    const image = await until(p, (s) => s.image, 'the picture sent with it');
    assert.deepEqual([image.picture, image.players, image.posts], [false, 0, [true, false]]);
    await ring(p, 'plain');
    await until(p, (s) => s.posts.length === 4, 'given up');
    const text = await look(p);
    assert.deepEqual([text.card, text.title, text.picture, text.image], [true, 'Someone is at the door', false, false]);
  });

  check('a wake tries the camera again in place of the sender\'s picture', { setup: () => { window.still = null; window.state = null; } }, async (p) => {
    // Read in the same turn as the wake: a camera that gives nothing hands back to the picture at once.
    const wakes = () => p.evaluate(() => {
      window.__panelNotifications.screen(false); window.__panelNotifications.screen(true);
      return !document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-image').hidden;
    });
    await ring(p, 'door', { image: '/local/door.png' });
    await until(p, (s) => s.image, 'the picture sent with it');
    for (const wake of [1, 2, 3]) {
      assert.equal(await wakes(), false, `wake ${wake} starts with the camera`);
      const back = await until(p, (s) => s.image, `the picture after wake ${wake}`);
      assert.deepEqual([back.urls, back.picture, back.players], [1, false, 0], 'one picture is kept');
    }
    await p.evaluate(() => { window.still = { width: 960, height: 960 }; window.state = 'idle'; });
    await wakes();
    const live = await until(p, isLive, 'live once the camera answers');
    assert.deepEqual([live.image, live.players], [false, 1], 'nothing stands beside the video');
  });

  check('live time is limited, and the card stays', {}, async (p) => {
    await ring(p, 'door', { actions: ACTIONS });
    await until(p, isLive, 'live');
    await pass(p, 110000);
    assert.ok(isLive(await look(p)), 'still live before two minutes');
    await pass(p, 12000);
    const over = await until(p, (s) => s.players === 0, 'ended');
    assert.deepEqual([over.card, over.badge, over.posts], [true, 'Not live', [true, false]]);
    const { length } = over.fetched;
    await pass(p, 10000);
    assert.equal((await look(p)).fetched.length, length, 'nothing is asked of the camera after that');
  });

  check('the stream ends at two minutes even when the camera gives no last still', {}, async (p) => {
    await ring(p, 'door');
    await until(p, isLive, 'live');
    await p.evaluate(() => { window.still = 'never'; });
    await pass(p, 119000);
    await until(p, (s) => s.posts.length === 2, 'the end of the two minutes');
    const over = await look(p);
    assert.deepEqual([over.players, over.badge, over.card], [0, 'Not live', true]);
  });

  check('new text under an old id never brings back the camera or picture sent before', {}, async (p) => {
    const say = (id, message) => p.evaluate(({ id, message }) => window.q({ type: 'updated', notifications: { [id]: { notification_id: id, title: 'News', message } } }), { id, message });
    await ring(p, 'door', { image: '/local/door.png' });
    await until(p, isLive, 'live');
    await ring(p, 'over', { camera: undefined, prominence: 'critical' });
    await say('door', 'The bin lorry is early.');
    await p.evaluate(() => window.q({ type: 'removed', notifications: { over: null } }));
    await pass(p, 3000);
    const back = await look(p);
    assert.deepEqual([back.card, back.title, back.picture, back.players, back.opened, back.image], [true, 'News', false, 0, 1, false]);
    assert.ok(!back.fetched.includes('/local/door.png'), 'the old picture is not fetched');
  });

  const restored = () => {
    const record = { notification_id: 'door', title: 'Someone is at the door', message: 'The doorbell rang.' };
    window.listed = { door: record };
    localStorage.setItem('__panelNotificationsHeld', JSON.stringify([{ id: 'door', prominence: 'active', actions: [], camera: 'camera.door', deadlineWall: null, message: record.message, title: record.title, shown: true }]));
  };
  check('a card restored after a reload plays its camera again', { setup: restored }, async (p) => { assert.equal((await until(p, isLive, 'live')).entity, 'camera.door'); });

  check('a card restored in the dark plays nothing until the app says the screen is lit', { setup: restored, lit: null }, async (p) => {
    const quiet = async (what) => { await pass(p, 3000); const s = await look(p); assert.deepEqual([s.card, s.players, s.opened, s.fetched], [true, 0, 0, []], what); };
    const screen = (on) => p.evaluate((v) => window.__panelNotifications.screen?.(v), on);
    await quiet('before the app has said anything');
    await screen(false);
    await quiet('told it is dark, in a page the browser still shows');
    await screen(true);
    await until(p, isLive, 'live');
    await screen(false);
    const dark = await look(p);
    assert.deepEqual([dark.players, dark.posts], [0, [true, false]], 'the screen going dark ends it at once');
  });

  // A gesture opens a camera with no notification behind it.
  const open = (p, id = 'camera.front_door') => p.evaluate((camera) => window.__panelNotifications.camera(camera), id);
  const press = (p, id) => p.evaluate((button) => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById(button).click(), id);

  for (const [what, size, asked] of [
    ['', { width: 1280, height: 720 }, ['its own', '720x405']],
    [', also one too large to show', { width: 3840, height: 2160 }, ['its own', '720x405', '720x405']],
    [', also one too heavy to load', { width: 1280, height: 720, heavy: true }, ['its own', '720x405', '720x405']],
  ]) check(`the first picture has the camera's shape on a tall screen${what}`, { width: 720, height: 1440, setup: `Object.assign(window, { stream: null, still: ${JSON.stringify({ ...size, cut: true })} })` }, async (p) => {
    await ring(p, 'door');
    const first = await until(p, (s) => s.still, 'a still');
    assert.ok(Math.abs(first.view.width / first.view.height - 16 / 9) < 0.02, JSON.stringify(first.view));
    await pass(p, 3500);
    const later = await look(p);
    assert.ok(Math.abs(later.view.width / later.view.height - 16 / 9) < 0.02, JSON.stringify(later.view));
    assert.deepEqual((await p.evaluate(() => window.sizes)).slice(0, asked.length), asked);
  });

  check('a gesture shows its camera live under its own name, and Close ends it', { setup: () => {
    const host = document.querySelector('home-assistant'), read = host.hass.callApi;
    host.hass.callApi = (...a) => read(...a).then((s) => ({ ...s, attributes: { ...s.attributes, friendly_name: 'Porch' } }));
  } }, async (p) => {
    assert.equal(await open(p), true);
    const live = await until(p, isLive, 'live');
    assert.deepEqual([live.title, live.entity, live.players, live.buttons.length, live.posts], ['Porch', 'camera.front_door', 1, 1, [true]]);
    assert.equal(await p.evaluate(() => localStorage.getItem('__panelNotificationsHeld')), null, 'a reloaded dashboard does not bring it back');
    assert.equal(await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.querySelector('.pill').getClientRects().length), 0, 'it is not called a notification');
    await open(p, 'camera.back');
    const second = await until(p, (s) => isLive(s) && s.entity === 'camera.back', 'another camera takes its place');
    assert.equal(second.players, 1);
    await press(p, 'notification-close');
    const gone = await look(p);
    assert.deepEqual([gone.card, gone.players, gone.urls], [false, 0, 0]);
  });

  check('a camera a gesture opened leaves by itself when its time is up', {}, async (p) => {
    await open(p); await until(p, isLive, 'live');
    await pass(p, 121_000);
    const gone = await look(p);
    assert.deepEqual([gone.card, gone.players, gone.posts.at(-1)], [false, 0, false]);
  });

  check('a gesture whose camera Home Assistant no longer has says so', { setup: () => { window.state = null; window.still = null; window.stream = null; } }, async (p) => {
    await open(p, 'camera.old_porch');
    const text = () => p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-message').textContent);
    await until(p, (s) => s.card && s.title === 'old porch' && !s.picture, 'the card');
    await pass(p, 2000);
    assert.equal(await text(), 'This camera is not available right now.');
    assert.equal((await look(p)).players, 0);
    await p.evaluate(() => { window.__panelNotifications.screen(false); window.state = 'idle'; window.still = window.stream = { width: 960, height: 960, fps: 24 }; window.__panelNotifications.screen(true); });
    await until(p, isLive, 'live once it is back');
    assert.equal(await text(), '', 'a live camera is not called unavailable');
  });

  check('a gesture camera takes no alert\'s place, before or after it opens', {}, async (p) => {
    const alerts = () => p.evaluate(() => JSON.parse(localStorage.getItem('__panelNotificationsHeld')).map((entry) => entry.id));
    await ring(p, 'smoke', { prominence: 'critical', camera: undefined, actions: ACTIONS });
    for (let i = 1; i <= 6; i++) await ring(p, `note-${i}`, { camera: undefined });
    assert.equal(await open(p), true);
    await ring(p, 'note-7', { camera: undefined });
    assert.equal(await open(p), true);
    assert.deepEqual(await alerts(), ['smoke', 'note-1', 'note-2', 'note-3', 'note-4', 'note-5', 'note-6', 'note-7']);
    assert.equal((await look(p)).buttons.length, 3, 'the critical card keeps its buttons');
    await ring(p, 'note-8', { camera: undefined });
    assert.equal((await alerts()).length, 8, 'the limit still holds for alerts');
  });

  check('a gesture camera gives way to a doorbell and is refused for anything but a camera', {}, async (p) => {
    for (const bad of ['light.door', 'camera.', "camera.a');x("]) assert.equal(await open(p, bad), false, bad);
    await open(p); await until(p, isLive, 'live');
    await ring(p, 'door', { prominence: 'time-sensitive', camera: 'camera.door', actions: ACTIONS });
    const bell = await until(p, (s) => isLive(s) && s.entity === 'camera.door', 'the doorbell');
    assert.deepEqual([bell.title, bell.players, bell.buttons.length], ['Someone is at the door', 1, 3]);
  });

  check('only a camera entity is accepted', {}, async (p) => {
    for (const camera of ['light.door', 'camera.', 'camera.Door', 'camera.a/../b', ['camera.door'], 7]) assert.equal(await ring(p, `bad-${camera}`, { camera }), false, String(camera));
  });

  // The card narrows itself to fit its height, and then its own words or buttons can take another line.
  for (const [size, shape] of [['1280x800', '1280x720'], ['1920x1080', '1440x1080'], ['720x720', '1440x1080']]) {
    const [width, height] = size.split('x').map(Number), [w, h] = shape.split('x').map(Number);
    check(`words that wrap as the card narrows keep it on a ${size} panel`, { width, height, setup: `window.stream = {width: ${w}, height: ${h}, fps: 24}; window.still = {width: ${w}, height: ${h}}` }, async (p) => {
      for (let n = 0; n < 12; n++) {
        const label = (length) => 'Unlock the side garden gate for the parcel now please and thank you'.slice(0, length).trim();
        await ring(p, `n${n}`, { actions: [0, 1, 2].map((k) => ({ action: `A${k}`, title: label(12 + n * 3 + k) })) });
        const s = await until(p, (now) => isLive(now) && now.buttons.length === 4, `labels of ${12 + n * 3}`);
        assert.ok(s.box.bottom <= height - 15, `labels of ${12 + n * 3}: the card ends at ${s.box.bottom} of ${height}`);
        for (const b of s.buttons) assert.ok(b.height >= 48 && b.right <= s.box.right && b.bottom <= s.box.bottom, 'every button is whole');
        assert.ok(Math.abs(s.view.width / s.view.height - w / h) < 0.02 && s.camera.height >= height * 0.3, 'the picture keeps its shape and its room');
        await p.evaluate((id) => window.q({ type: 'removed', notifications: { [id]: null } }), `n${n}`);
      }
    });
  }

  const REST = ' the delivery driver about the garden gate and the front door. Please leave the parcel out';
  for (const [size, shape] of [['480x480', '960x1280'], ['480x480', '960x960'], ['480x480', '1280x720'], ['800x480', '960x1280'], ['1280x800', '960x1280']]) {
    const [width, height] = size.split('x').map(Number), [w, h] = shape.split('x').map(Number);
    check(`the longest labels leave a ${shape} picture and every button on a ${size} panel`, { width, height, setup: `window.stream = {width: ${w}, height: ${h}, fps: 24}; window.still = {width: ${w}, height: ${h}}` }, async (p) => {
      for (const [id, titles] of [['words', ['Unlock', 'Notify', 'Remind'].map((verb) => (verb + REST).slice(0, 96))], ['wide', ['\u9580', '\u9235', '\u7bb1'].map((sign) => sign.repeat(96))]]) {
        await ring(p, id, { actions: titles.map((title, k) => ({ action: `A${k}`, title })), prominence: id === 'wide' ? 'critical' : 'active' });
        const s = await until(p, (now) => isLive(now) && now.buttons.length === 4, id);
        assert.ok(s.box.bottom <= height - 15 && s.box.right <= width - 15, `${id}: the card ends at ${s.box.bottom} of ${height}`);
        for (const b of s.buttons) assert.ok(b.height >= 48 && b.left >= s.box.left && b.right <= s.box.right && b.bottom <= s.box.bottom, `${id}: every button is whole`);
        assert.ok(s.camera.height >= height * 0.3, `${id}: room for the picture: ${s.camera.height} of ${height}`);
        assert.deepEqual(await p.evaluate(() => [...document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.querySelectorAll('.notification-action')].map((b) => b.textContent)), titles, 'a label is shortened on the screen only');
      }
    });
  }

  for (const [size, shape, layout] of [
    ['480x480', '1280x720', 'below'], ['480x480', '960x960', 'over'], ['480x480', '960x1280', 'over'],
    ['1280x800', '1280x720', 'below'], ['1280x800', '960x960', 'over'], ['1280x800', '960x1280', 'over'],
    ['800x1280', '1280x720', 'below'], ['800x1280', '960x960', 'below'], ['800x1280', '960x1280', 'below'],
  ]) {
    const [width, height] = size.split('x').map(Number), [w, h] = shape.split('x').map(Number);
    check(`a ${shape} camera on a ${size} panel has the words ${layout === 'over' ? 'over' : 'under'} its picture`, { width, height, setup: `window.stream = {width: ${w}, height: ${h}, fps: 24}; window.still = {width: ${w}, height: ${h}}` }, async (p) => {
      for (const [id, actions] of [['two', ACTIONS], ['three', [{ action: 'A', title: 'Unlock the garden gate' }, { action: 'B', title: 'Leave the parcel' }, { action: 'C', title: 'Porch light on' }]]]) {
        await ring(p, id, { actions, timeout: 170 });
        const s = await until(p, (now) => isLive(now) && now.buttons.length === actions.length + 1, id);
        if (id === 'two') assert.equal(s.layout, layout);
        assert.ok(s.box.left >= 15 && s.box.top >= 15 && s.box.right <= width - 15 && s.box.bottom <= height - 15, 'inside the panel');
        assert.ok(Math.abs(s.view.width / s.view.height - w / h) < 0.02, 'the picture keeps its shape');
        assert.ok(s.view.left <= s.camera.left + 1 && s.view.right >= s.camera.right - 1 && s.view.top <= s.camera.top + 1 && s.view.bottom >= s.camera.bottom - 1, 'the picture fills its space');
        assert.ok(s.camera.height >= height * 0.3, `room for the picture: ${s.camera.height}`);
        for (const b of s.buttons) assert.ok(b.height >= 48 && b.left >= s.box.left && b.right <= s.box.right && b.bottom <= s.box.bottom, 'every button is whole and can be pressed');
        if (s.layout === 'below') assert.ok(s.words.top >= s.camera.bottom - 1);
      }
    });
  }
}

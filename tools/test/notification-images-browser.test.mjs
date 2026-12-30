import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { deflateSync } from 'node:zlib';
import { createServer } from 'node:http';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
// Two origins on one real server: 127.0.0.1 plays the configured HA, localhost somewhere else.
let HA, ELSEWHERE, routes = {};
const requests = [];
const server = createServer((req, res) => {
  const origin = `http://${req.headers.host}`;
  const url = new URL(req.url, origin);
  requests.push({ url: url.href, authorization: req.headers.authorization || null });
  if (url.pathname === '/') { res.writeHead(200, { 'content-type': 'text/html' }); return res.end('<!doctype html><home-assistant></home-assistant>'); }
  const handler = routes[origin.startsWith('http://localhost') ? 'elsewhere' + url.pathname : url.pathname];
  if (!handler) { res.writeHead(404); return res.end(); }
  return handler(res);
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
HA = `http://127.0.0.1:${server.address().port}`; ELSEWHERE = `http://localhost:${server.address().port}`;
test.after(() => server.close());
const send = (type, body, status = 200, headers = {}) => (res) => { res.writeHead(status, { 'content-type': type, ...headers }); res.end(body); };

function crc32(bytes) {
  let crc = ~0;
  for (const byte of bytes) { crc ^= byte; for (let k = 0; k < 8; k++) crc = (crc >>> 1) ^ (0xedb88320 & -(crc & 1)); }
  return ~crc >>> 0;
}
function chunk(type, data) {
  const out = Buffer.alloc(12 + data.length);
  out.writeUInt32BE(data.length, 0); out.write(type, 4, 'latin1'); data.copy(out, 8);
  out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length);
  return out;
}
/** A real, decodable RGB PNG; `claim` rewrites only the header dimensions. */
function png(width, height, claim) {
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(claim?.width ?? width, 0); ihdr.writeUInt32BE(claim?.height ?? height, 4);
  ihdr[8] = 8; ihdr[9] = 2;
  const rows = Buffer.alloc((width * 3 + 1) * height);
  for (let y = 0; y < height; y++) for (let x = 0; x < width; x++) rows[y * (width * 3 + 1) + 1 + x * 3] = 200;
  return Buffer.concat([Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]), chunk('IHDR', ihdr), chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))]);
}
/** JPEG header only: SOI, APP0, SOF0 with the given dimensions. Enough for the pre-decode check. */
function jpegHeader(width, height) {
  return Buffer.from([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10, 0x4a, 0x46, 0x49, 0x46, 0, 1, 1, 0, 0, 1, 0, 1, 0, 0,
    0xff, 0xc0, 0x00, 0x11, 0x08, height >> 8, height & 255, width >> 8, width & 255, 3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1]);
}

async function page(browser, table) {
  routes = table; requests.length = 0;
  const context = await browser.newContext({ viewport: { width: 480, height: 480 } });
  const p = await context.newPage();
  await p.goto(HA + '/');
  await p.evaluate((ha) => {
    const root = document.querySelector('home-assistant');
    root.attachShadow({ mode: 'open' }).innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>';
    window.notificationEvents = [];
    window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
    window.fetches = [];
    window.objectUrls = { created: 0, revoked: 0, live: new Set() };
    const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
    URL.createObjectURL = (blob) => { const u = create(blob); window.objectUrls.created++; window.objectUrls.live.add(u); return u; };
    URL.revokeObjectURL = (u) => { if (window.objectUrls.live.delete(u)) window.objectUrls.revoked++; revoke(u); };
    window.haOrigin = ha;
    root.hass = {
      auth: { data: { hassUrl: ha } },
      // Stands in for the frontend's owner: same concatenation and bearer header, init passed through.
      fetchWithAuth(path, init = {}) {
        window.fetches.push({ path, signal: init.signal });
        if (window.fetchOverride) return window.fetchOverride(path, init);
        return fetch(ha + path, { ...init, headers: { authorization: 'Bearer test-token' } });
      },
      connected: true,
      connection: {
        addEventListener() {}, removeEventListener() {},
        subscribeMessage(cb) { window.queueUpdate = cb; queueMicrotask(() => cb({ type: 'current', notifications: {} })); return Promise.resolve(() => {}); },
      },
      callService(domain, service, data) { window.queueUpdate({ type: 'removed', notifications: { [data.notification_id]: null } }); return Promise.resolve(); },
    };
  }, HA);
  await p.addScriptTag({ content: asset });
  await p.waitForFunction(() => window.notificationEvents.at(-1)?.payload.ready === true);
  return { page: p, requests, context };
}
const add = (p, id, message = 'Someone is at the door.') => p.evaluate(({ id, message }) => window.queueUpdate({ type: 'added', notifications: { [id]: { notification_id: id, title: 'Doorbell', message } } }), { id, message });
const show = (p, id, image, prominence = 'critical') => p.evaluate((v) => window.__panelNotifications.show(v), { id, prominence, image });
const imageState = (p) => p.evaluate(() => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  const img = s.getElementById('notification-image');
  return { visible: !img.hidden && !!img.getAttribute('src'), natural: img.naturalWidth, name: img.alt, message: s.getElementById('notification-message').textContent, card: !s.getElementById('notification-arrival').hidden };
});
const urls = (p) => p.evaluate(() => ({ created: window.objectUrls.created, revoked: window.objectUrls.revoked, live: window.objectUrls.live.size }));
const settled = (p) => p.evaluate(() => new Promise((r) => setTimeout(r, 50)));

for (const engine of Object.keys(engines)) {
  test(`${engine}: a same-HA image is fetched once with the HA credential, shown, and released with its arrival`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const { page: p } = await page(browser, {
      '/api/camera_proxy/camera.porch': send('image/png', png(32, 24)),
    });
    await add(p, 'door');
    assert.equal(await show(p, 'door', '/api/camera_proxy/camera.porch'), true);
    await p.waitForFunction(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-image').hidden === false);
    const state = await imageState(p);
    assert.equal(state.visible, true); assert.equal(state.natural, 32); assert.equal(state.name, 'Picture');
    assert.equal(state.message, 'Someone is at the door.');
    const imageRequests = requests.filter((r) => r.url.includes('camera_proxy'));
    assert.equal(imageRequests.length, 1, 'one fetch');
    assert.equal(imageRequests[0].authorization, 'Bearer test-token');
    assert.deepEqual(await urls(p), { created: 1, revoked: 0, live: 1 });
    await p.evaluate(() => window.queueUpdate({ type: 'removed', notifications: { door: null } }));
    assert.deepEqual(await urls(p), { created: 1, revoked: 1, live: 0 }, 'dismissal revokes the object URL');
    // A revised HA record (same id, new content) drops the image fetched for the old revision.
    await add(p, 'rev', 'First');
    await show(p, 'rev', '/api/camera_proxy/camera.porch');
    await p.waitForFunction(() => window.objectUrls.live.size === 1);
    await add(p, 'rev', 'Second');
    assert.deepEqual(await urls(p), { created: 2, revoked: 2, live: 0 });
    const revised = await imageState(p);
    assert.equal(revised.visible, false); assert.equal(revised.message, 'Second'); assert.equal(revised.card, true);
  });

  test(`${engine}: malformed, oversize, slow and redirected images are refused before decode and keep the text`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const { page: p } = await page(browser, {
      '/big-png': send('image/png', png(4, 4, { width: 1025, height: 4 })),
      '/big-jpeg': send('image/jpeg', jpegHeader(800, 1100)),
      '/svg': send('image/png', '<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"/>'),
      '/truncated': send('image/png', png(4, 4).subarray(0, 20)),
      '/gif': send('image/gif', Buffer.from('GIF89a\x01\x00\x01\x00\x00\x00\x00;', 'latin1')),
      '/huge': send('image/png', Buffer.concat([png(4, 4), Buffer.alloc(2 * 1024 * 1024)])),
      '/redirect': (res) => { res.writeHead(302, { location: `${ELSEWHERE}/img` }); res.end(); },
      // Another origin that permits CORS, so only the panel's own origin check can refuse it.
      'elsewhere/img': send('image/png', png(4, 4), 200, { 'access-control-allow-origin': '*' }),
      '/server-error': send('image/png', png(4, 4), 500),
    });
    const cases = ['/big-png', '/big-jpeg', '/svg', '/truncated', '/gif', '/huge', '/redirect', '/server-error'];
    for (const [index, path] of cases.entries()) {
      const id = `bad${index}`;
      await add(p, id, `Text for ${path}`);
      assert.equal(await show(p, id, path), true, `${path}: arrival still admitted`);
      await p.waitForFunction((n) => window.fetches.length === n, index + 1);
      await settled(p); await settled(p);
      const state = await imageState(p);
      assert.equal(state.visible, false, `${path}: no image`);
      assert.equal(state.card, true, `${path}: card stays`);
      assert.equal(state.message, `Text for ${path}`, `${path}: canonical text kept`);
      assert.deepEqual(await urls(p), { created: 0, revoked: 0, live: 0 }, `${path}: nothing decoded`);
    }
    assert.equal(requests.filter((r) => r.url === `${ELSEWHERE}/img`).length, 1, 'followed redirect observed, then refused by origin');
    assert.equal(requests.find((r) => r.url === `${ELSEWHERE}/img`).authorization, null, 'credential not forwarded off-origin');
    // A stream with no Content-Length and no end is cut off at the byte bound, not read on.
    await p.evaluate(() => {
      window.pulled = 0;
      window.fetchOverride = (path, init) => Promise.resolve({
        ok: true, url: '' + window.haOrigin + path,
        body: new ReadableStream({ pull(c) { window.pulled += 65536; c.enqueue(new Uint8Array(65536)); }, cancel() { window.streamCancelled = true; } }),
      });
    });
    await add(p, 'stream', 'Endless');
    await show(p, 'stream', '/endless');
    await p.waitForFunction(() => window.streamCancelled === true);
    assert.ok(await p.evaluate(() => window.pulled) <= 2 * 1024 * 1024 + 3 * 65536, 'stream read stops near 2 MiB');
    assert.equal((await imageState(p)).message, 'Endless');
    // A fetch that never answers is aborted at the 10-second deadline.
    await p.evaluate(() => { window.fetchOverride = (path, init) => new Promise((_, reject) => init.signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')))); });
    await p.clock.install();
    await add(p, 'slow', 'Slow image');
    await show(p, 'slow', '/slow');
    await p.waitForFunction(() => window.fetches.at(-1).path === '/slow');
    assert.equal(await p.evaluate(() => window.fetches.at(-1).signal.aborted), false);
    await p.clock.fastForward(10001);
    assert.equal(await p.evaluate(() => window.fetches.at(-1).signal.aborted), true, 'deadline aborts the fetch');
    assert.equal((await imageState(p)).card, true, 'a critical card outlives its image deadline');
    // Paths that could leave this HA are refused before any fetch.
    const before = await p.evaluate(() => window.fetches.length);
    for (const bad of ['//elsewhere.test/a.png', 'http://elsewhere.test/a.png', '@elsewhere.test/a', '/a\\b', '/a b']) {
      await add(p, 'path', 'x');
      assert.equal(await show(p, 'path' + bad.length, bad), false, bad);
    }
    assert.equal(await p.evaluate(() => window.fetches.length), before);
  });

  test(`${engine}: replacement, dismissal, expiry, disconnect and document change abort the fetch and leave no URL`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const { page: p } = await page(browser, {});
    await p.evaluate(() => {
      window.release = [];
      // Holds each response until released, so a completion can arrive after its owner left.
      window.fetchOverride = (path, init) => new Promise((resolve, reject) => {
        init.signal.addEventListener('abort', () => reject(new DOMException('aborted', 'AbortError')));
        window.release.push(() => resolve(new Response(window.pngBytes, { headers: { 'content-type': 'image/png' } })));
      }).then((r) => Object.defineProperty(r, 'url', { value: window.haOrigin + path }));
    });
    await p.evaluate((b64) => { window.pngBytes = Uint8Array.from(atob(b64), (c) => c.charCodeAt(0)); }, png(8, 8).toString('base64'));
    const lastAborted = () => p.evaluate(() => window.fetches.at(-1).signal.aborted);
    // Replacement by a higher-ranked arrival.
    await add(p, 'a'); await show(p, 'a', '/a', 'active');
    await add(p, 'b'); await show(p, 'b', '/b', 'critical');
    assert.equal(await p.evaluate(() => window.fetches[0].signal.aborted), true, 'replacement aborts');
    // A late completion for the replaced item cannot attach to the newer one.
    await p.evaluate(() => window.release[0]());
    await settled(p);
    assert.equal(await p.evaluate(() => window.objectUrls.created), 0, 'late completion creates nothing');
    await p.evaluate(() => window.release[1]());
    await p.waitForFunction(() => window.objectUrls.live.size === 1);
    // Dismissing b brings back a, whose new fetch dismissing it aborts: nothing is left held.
    await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-dismiss').click());
    await p.waitForFunction(() => window.objectUrls.live.size === 0);
    await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-dismiss').click());
    assert.equal(await lastAborted(), true, 'dismissing the returned card aborts its fetch');
    // A fetch owner that ignores the abort (a token refresh, say) still cannot attach late.
    await p.evaluate(() => { window.ignoring = null; window.savedOverride = window.fetchOverride; window.fetchOverride = (path) => new Promise((resolve) => { window.ignoring = () => resolve(new Response(window.pngBytes)); }).then((r) => Object.defineProperty(r, 'url', { value: window.haOrigin + path })); });
    await add(p, 'g'); await show(p, 'g', '/g', 'critical');
    await p.evaluate(() => window.queueUpdate({ type: 'removed', notifications: { g: null } }));
    await p.evaluate(() => window.ignoring());
    await settled(p);
    assert.equal(await p.evaluate(() => window.objectUrls.created), 1, 'late completion after removal creates nothing');
    await p.evaluate(() => { window.fetchOverride = window.savedOverride; });
    await add(p, 'b2'); await show(p, 'b2', '/b2', 'critical');
    await p.evaluate(() => window.release.at(-1)());
    await p.waitForFunction(() => window.objectUrls.live.size === 1);
    // Dismissal, with the picture shown.
    await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-dismiss').click());
    await p.waitForFunction(() => window.objectUrls.live.size === 0);
    // Dismissal while the fetch is in flight.
    await add(p, 'c'); await show(p, 'c', '/c');
    await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-dismiss').click());
    assert.equal(await lastAborted(), true, 'dismissal aborts');
    // Expiry of the presentation.
    await p.clock.install();
    await add(p, 'd'); await p.evaluate((v) => window.__panelNotifications.show(v), { id: 'd', prominence: 'active', image: '/d', timeout: 5 });
    await p.clock.fastForward(5001);
    assert.equal(await lastAborted(), true, 'expiry aborts');
    // Disconnect.
    await add(p, 'e'); await show(p, 'e', '/e', 'critical');
    await p.evaluate(() => window.queueUpdate({ type: 'current', notifications: {} }));
    assert.equal(await lastAborted(), true, 'reconnect snapshot aborts');
    // Document change: the renderer is torn down while an image is shown.
    await p.evaluate(() => window.queueUpdate({ type: 'added', notifications: { f: { notification_id: 'f', message: 'x' } } }));
    await show(p, 'f', '/f');
    await p.evaluate(() => window.release.at(-1)());
    await p.waitForFunction(() => window.objectUrls.live.size === 1);
    await p.evaluate(() => window.__panelNotifications.teardown());
    assert.deepEqual(await urls(p), { created: 3, revoked: 3, live: 0 }, 'every object URL revoked');
  });
}

for (const engine of Object.keys(engines)) {
  test(`${engine}: real HA serves the image only with the dashboard's own credential`, { skip: !process.env.NOTIFICATIONS_HA_URL || !process.env.NOTIFICATIONS_HA_TOKEN_FILE || !process.env.NOTIFICATIONS_HA_IMAGE }, async (t) => {
    const url = process.env.NOTIFICATIONS_HA_URL.replace(/\/$/, '');
    const imagePath = process.env.NOTIFICATIONS_HA_IMAGE;
    const { owner: token } = JSON.parse(readFileSync(process.env.NOTIFICATIONS_HA_TOKEN_FILE, 'utf8'));
    assert.equal((await fetch(url + imagePath)).status, 401, 'the image path needs authentication');
    const browser = await launch(engine);
    const id = `panel_image_${engine}_${Date.now()}`;
    t.after(async () => {
      try {
        const done = await fetch(url + '/api/services/persistent_notification/dismiss', { method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ notification_id: id }) });
        assert.ok(done.ok);
      } finally { await browser.close(); }
    });
    const p = await browser.newPage({ viewport: { width: 480, height: 480 } }); p.setDefaultTimeout(20000);
    await p.addInitScript(({ token, url }) => {
      if (location.origin !== url) return;
      localStorage.hassTokens = JSON.stringify({ access_token: token, token_type: 'Bearer', expires_in: 172800, hassUrl: url, clientId: url + '/', expires: Date.now() + 172800000, refresh_token: '' });
      window.notificationEvents = [];
      window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
    }, { token, url });
    await p.goto(url + '/profile/general');
    await p.locator('#ha-launch-screen').waitFor({ state: 'detached' });
    await p.evaluate(() => { const c = URL.createObjectURL.bind(URL), r = URL.revokeObjectURL.bind(URL); window.live = new Set(); URL.createObjectURL = (b) => { const u = c(b); window.live.add(u); return u; }; URL.revokeObjectURL = (u) => { window.live.delete(u); r(u); }; });
    await p.addScriptTag({ content: asset });
    await p.waitForFunction(() => window.notificationEvents.at(-1)?.payload.ready === true);
    await p.evaluate((id) => document.querySelector('home-assistant').hass.callService('persistent_notification', 'create', { notification_id: id, title: 'Doorbell', message: 'Someone is at the door.' }), id);
    assert.equal(await p.evaluate(({ id, imagePath }) => window.__panelNotifications.show({ id, prominence: 'critical', image: imagePath }), { id, imagePath }), true);
    const img = p.locator('#notification-image');
    await img.waitFor({ state: 'visible' });
    assert.ok(await img.evaluate((node) => node.naturalWidth > 0 && node.complete));
    assert.equal(await p.locator('#notification-message').textContent(), 'Someone is at the door.');
    if (process.env.NOTIFICATIONS_EVIDENCE_DIR) await p.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-real-image.png` });
    await p.evaluate((id) => document.querySelector('home-assistant').hass.callService('persistent_notification', 'dismiss', { notification_id: id }), id);
    await p.locator('#notification-arrival').waitFor({ state: 'hidden' });
    assert.equal(await p.evaluate(() => window.live.size), 0, 'native dismissal revoked the object URL');
    const config = await p.evaluate(() => document.querySelector('home-assistant').hass.config.version);
    console.log(JSON.stringify({ engine, browser: browser.version(), ha: config, realImage: true }));
  });
}

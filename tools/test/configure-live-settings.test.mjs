// Live settings on the Configure page, in both engines at phone width. There is no Save button: each
// finished gesture sends one `settings` op for its key, and changes made anywhere else (a Panel Assistant
// entity, another browser) reach the open page through the `config` family within a second. While a
// key's send is scheduled or in flight it ignores pushed values; a refused send puts the panel's value
// back and says why on the row; a setting the dashboard does not show yet says so.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';
const SCRIPTS = ['configure-state.js', 'configure-view.js', 'configure-help.js', 'configure-controls.js', 'configure-brightness.js',
  'configure-auto-sleep.js', 'configure-cards.js', 'configure-render.js', 'configure.js'];

// The production shell's Configure markup (ConfigurePage.kt): no save bar; #cfg-msg is a live region.
function page(strings) {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge({ strings })}</head><body>
    <div id="cfg-status" class="muted"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <div id="cfg-all-cards"><div id="cfg-groups" class="cards"></div></div>
    <div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${SCRIPTS.map((name) => `<script src="/${name}"></script>`).join('')}
  </body></html>`;
}

const field = (key, label, group, extra = {}) => ({ key, label, group, type: 'BOOL', tier: 'BASIC', available: true, ...extra });
const SCHEMA = [
  field('dashboard_fullscreen', 'Fullscreen', 'Dashboard'),
  field('kiosk_lock', 'Lock Android to dashboard', 'Behaviour', { tier: 'ADVANCED' }),
  field('dashboard_theme', 'Theme', 'Dashboard', { type: 'ENUM', options: ['auto', 'light', 'dark'] }),
  field('panel_id', 'Panel ID', 'Identity', { type: 'STRING', maxLength: 63 }),
  field('ha_url', 'Home Assistant address', 'Identity', { type: 'STRING', maxLength: 255 }),
  field('ha_token', 'Access token', 'Identity', { type: 'PASSWORD', secret: true }),
  field('camera_fps', 'Frame rate', 'Camera', { type: 'INT', min: 1, max: 30, step: 1 }),
  field('camera_kbps', 'Bitrate (kbps)', 'Camera', { type: 'INT', min: 250, max: 8000, step: 250 }),
];

// A fake panel. `state` is what Home Assistant (or anyone) last left on it; the test changes it directly to
// stand for a change made elsewhere. `onPost` decides each settings write; by default it applies.
async function harness({ onPost, strings, discovery = {} } = {}) {
  const state = {
    settings: { dashboard_fullscreen: false, kiosk_lock: false, dashboard_theme: 'auto', panel_id: 'office_panel', ha_url: '', ha_token: '', camera_fps: 15, camera_kbps: 2000 },
    ha_expose: {}, ha_auth: { configured: false }, apply_pending: {}, apply_stalled: [], renderer_pending: [],
  };
  const posts = [];
  let documents = 0, reads = 0;
  const apply = async (form) => {
    for (const [key, value] of form) {
      const current = state.settings[key];
      state.settings[key] = typeof current === 'boolean' ? value === 'true' : typeof current === 'number' ? Number(value) : value;
    }
    return { status: 200, body: { ok: true, status: 'saved', applied: [...form.keys()], pending: [], rejected: [], message: '' } };
  };
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(typeof body === 'string' ? body : JSON.stringify(body)); };
    if (path === '/') { documents++; return send(page(strings), 'text/html'); }
    if (SCRIPTS.includes(path.slice(1))) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(SCHEMA);
    if (path === '/api/v1/config' && request.method === 'POST') {
      let raw = '';
      for await (const chunk of request) raw += chunk;
      const form = new URLSearchParams(raw);
      posts.push(Object.fromEntries(form));
      const reply = await (onPost || apply)(form, { apply, state });
      response.statusCode = reply.status;
      return send({ ...reply.body, ...state });
    }
    if (path === '/api/v1/config/values') reads++;
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(state);
    if (path === '/api/v1/apps') return send({ apps: [] });
    if (path === '/api/v1/config/home-dashboards') return send({ queried: true, items: [], default: { explicit: false, path: '' } });
    if (path === '/api/v1/radio') return send({ present: false });
    if (path === '/api/v1/config/discovery') return send(discovery);
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, state, posts, documents: () => documents, reads: () => reads, url: `http://127.0.0.1:${server.address().port}`, apply };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];

async function open(engine, t, options) {
  const h = await harness(options);
  const browser = await engine.type.launch(engine.launch);
  t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
  const p = await browser.newPage({ viewport: { width: 390, height: 844 } });
  await p.goto(h.url);
  await p.locator('#cfg-camera_kbps input').waitFor();
  return { ...h, p };
}

const toggle = (p, key) => p.locator(`#cfg-${key} [role=switch]`);
const checked = (p, key) => toggle(p, key).getAttribute('aria-checked');
// Waits pin what happens, not how fast: on a loaded CI runner a browser's timers slip. The latency promise
// (a change shows within a second) is measured on a real panel; see the lane checkpoint.
const until = async (what, predicate, ms = 2000) => {
  const end = performance.now() + ms;
  for (;;) {
    if (await predicate()) return;
    if (performance.now() > end) assert.fail(`${what} within ${ms} ms`);
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
};

for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;

  engineTest(`${engine.name}: a toggle sends its one setting at once`, async (t) => {
    const h = await open(engine, t);
    await toggle(h.p, 'dashboard_fullscreen').click();
    await until('one settings write', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ dashboard_fullscreen: 'true' }]);
    assert.equal(h.state.settings.dashboard_fullscreen, true);
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'true');
    await h.p.waitForTimeout(300);
    assert.equal(h.documents(), 1, 'a send does not reload the page');
  });

  engineTest(`${engine.name}: a change made elsewhere shows on the page without reloading`, async (t) => {
    const h = await open(engine, t);
    await new Promise((resolve) => setTimeout(resolve, 700));   // the family's first update has arrived
    h.state.settings.dashboard_fullscreen = true;
    h.state.settings.camera_kbps = 3000;
    await until('the pushed values on the rows', async () => await checked(h.p, 'dashboard_fullscreen') === 'true' &&
      await h.p.locator('#cfg-camera_kbps input').inputValue() === '3000');
    assert.equal(h.documents(), 1, 'the page follows the change without a document reload');
    assert.deepEqual(h.posts, [], 'a pushed value is not sent back');
  });

  engineTest(`${engine.name}: repeated stepper presses send once, a second after the last; typing sends on leaving`, async (t) => {
    const h = await open(engine, t);
    const fps = h.p.locator('#cfg-camera_fps input');
    await fps.focus();
    for (let i = 0; i < 3; i++) { await h.p.keyboard.press('ArrowUp'); await h.p.waitForTimeout(150); }
    await h.p.waitForTimeout(500);
    assert.deepEqual(h.posts, [], 'nothing is sent while presses may still follow');
    await until('one write after the debounce', () => h.posts.length === 1, 1500);
    assert.deepEqual(h.posts, [{ camera_fps: '18' }]);
    await fps.fill('24');
    await h.p.waitForTimeout(1300);
    assert.equal(h.posts.length, 1, 'typed digits wait for the field to be committed');
    await h.p.keyboard.press('Tab');
    await until('the typed value after leaving the field', () => h.posts.length === 2);
    assert.deepEqual(h.posts[1], { camera_fps: '24' });
  });

  // On a real panel the microphone family, the brightness load and the voice catalogue each re-render the
  // form whenever they answer; the same render entry is called here between presses and keystrokes.
  engineTest(`${engine.name}: a re-render from another card neither pulls focus out of a field nor sends early`, async (t) => {
    const h = await open(engine, t);
    const rerender = () => h.p.evaluate(() => window.ConfigurePage.render());
    const fps = h.p.locator('#cfg-camera_fps input');
    await fps.focus();
    await h.p.keyboard.press('ArrowUp');
    await rerender();
    await h.p.keyboard.press('ArrowUp');
    await rerender();
    await h.p.keyboard.press('ArrowUp');
    await h.p.waitForTimeout(500);
    assert.deepEqual(h.posts, [], 'no send while presses may still follow');
    await until('one write after the debounce', () => h.posts.length === 1, 1500);
    assert.deepEqual(h.posts, [{ camera_fps: '18' }]);
    const id = h.p.locator('#cfg-panel_id input');
    await id.click();
    await h.p.keyboard.press('End');
    await h.p.keyboard.type('_x');
    await rerender();
    await h.p.keyboard.type('y');
    assert.equal(await h.p.evaluate(() => document.activeElement && document.activeElement.closest('#cfg-panel_id') !== null), true, 'focus stays in the field');
    await h.p.keyboard.press('Tab');
    await until('the typed value after leaving the field', () => h.posts.length === 2);
    assert.deepEqual(h.posts[1], { panel_id: 'office_panel_xy' });
  });

  // Selecting a field's text and then typing replaces it, even when a re-render lands between the two.
  engineTest(`${engine.name}: a re-render keeps a field's selected text selected`, async (t) => {
    const h = await open(engine, t);
    const id = h.p.locator('#cfg-panel_id input');
    await id.click();
    await id.evaluate((el) => el.select());
    await h.p.evaluate(() => window.ConfigurePage.render());
    await h.p.keyboard.type('kitchen_panel');
    await h.p.keyboard.press('Tab');
    await until('the typed value after leaving the field', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ panel_id: 'kitchen_panel' }]);
  });

  engineTest(`${engine.name}: a discovered address nobody sent goes with the token`, async (t) => {
    const h = await open(engine, t, { discovery: { ha_url: 'http://ha.local:8123' } });
    const address = h.p.locator('#cfg-ha_url input');
    await until('the discovered address offered', async () => await address.inputValue() === 'http://ha.local:8123');
    assert.deepEqual(h.posts, [], 'an offered address is not sent on its own');
    await h.p.locator('#cfg-ha_token input').fill('first-token');
    await h.p.keyboard.press('Tab');
    await until('the token sent', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ ha_token: 'first-token', ha_url: 'http://ha.local:8123' }]);
  });

  engineTest(`${engine.name}: two quick taps reach the panel in order, one at a time`, async (t) => {
    let answer;
    const answered = new Promise((resolve) => { answer = resolve; });
    const h = await open(engine, t, { onPost: async (form, { apply }) => { await answered; return apply(form); } });
    const fullscreen = toggle(h.p, 'dashboard_fullscreen');
    await fullscreen.click();
    await fullscreen.click();
    await until('the first tap sent', () => h.posts.length > 0);
    await h.p.waitForTimeout(300);
    assert.deepEqual(h.posts, [{ dashboard_fullscreen: 'true' }], 'the second tap waits for the first answer');
    answer();
    await until('the latest tap sent after the first answer', () => h.posts.length === 2, 3000);
    assert.deepEqual(h.posts[1], { dashboard_fullscreen: 'false' });
    await until('the panel and the row on the last tap', async () => h.state.settings.dashboard_fullscreen === false &&
      await checked(h.p, 'dashboard_fullscreen') === 'false', 3000);
  });

  // The first answer is slow; meanwhile a second value is committed and a third is only being typed.
  const slowFirst = () => {
    let count = 0;
    return async (form, { apply }) => { if (++count === 1) await new Promise((resolve) => setTimeout(resolve, 1000)); return apply(form); };
  };

  engineTest(`${engine.name}: a value committed while another is in flight goes as committed, not as the field reads later`, async (t) => {
    const h = await open(engine, t, { onPost: slowFirst() });
    const fps = h.p.locator('#cfg-camera_fps input');
    await fps.fill('16'); await fps.press('Tab');
    await h.p.waitForTimeout(100);
    await fps.fill('17'); await fps.press('Tab');
    await fps.fill('18');
    await until('the committed value after the first answer', () => h.posts.length === 2, 3000);
    await h.p.waitForTimeout(300);
    assert.deepEqual(h.posts, [{ camera_fps: '16' }, { camera_fps: '17' }], 'an unfinished value is never sent');
    assert.equal(h.state.settings.camera_fps, 17);
    assert.equal(await fps.inputValue(), '18', 'the draft stays in the field');
    assert.equal(await fps.evaluate((el) => el === document.activeElement), true);
    await fps.press('Tab');
    await until('the draft sent once committed', () => h.posts.length === 3, 3000);
    assert.deepEqual(h.posts[2], { camera_fps: '18' });
  });

  engineTest(`${engine.name}: steps begun after a queued value are still sent`, async (t) => {
    const h = await open(engine, t, { onPost: slowFirst() });
    const fps = h.p.locator('#cfg-camera_fps input');
    await fps.fill('16'); await fps.press('Tab');
    await h.p.waitForTimeout(100);
    await fps.fill('17'); await fps.press('Tab');
    await fps.focus();
    await h.p.keyboard.press('ArrowUp');
    await h.p.keyboard.press('ArrowUp');
    await until('the stepped value after the debounce', () => h.posts.length === 3, 4000);
    assert.deepEqual(h.posts, [{ camera_fps: '16' }, { camera_fps: '17' }, { camera_fps: '19' }]);
    await until('the panel on the last step', () => h.state.settings.camera_fps === 19, 3000);
  });

  // A step begun while a value was in flight, then overtaken by typed text the page refuses, leaves no hold
  // behind: the row follows a change made elsewhere afterwards.
  engineTest(`${engine.name}: after a refused typed value the row follows changes made elsewhere`, async (t) => {
    let release;
    const h = await open(engine, t, {
      onPost: async (form, { apply }) => { await new Promise((resolve) => { release = resolve; }); return apply(form); },
    });
    // Observe the browser's settings reply, not just the fake panel applying the write.
    await h.p.evaluate(() => {
      const request = window.PaneldTransport.request;
      window.PaneldTransport.request = (...args) => {
        const reply = request(...args);
        if (args[0] === 'settings') reply.then(() => { window.firstReplyReceived = true; });
        return reply;
      };
    });
    const fps = h.p.locator('#cfg-camera_fps input');
    await fps.fill('16'); await fps.press('Tab');
    await until('the first value in flight', () => h.posts.length === 1);
    // The new typing must overtake the step debounce regardless of runner load.
    const now = Date.now();
    await h.p.clock.install({ time: now });
    await h.p.clock.pauseAt(now + 10000);
    await fps.focus();
    await h.p.keyboard.press('ArrowUp');
    release();
    await until('the first reply processed', () => h.p.evaluate(() => window.firstReplyReceived));
    assert.equal(h.state.settings.camera_fps, 16);
    await fps.fill('99'); await fps.press('Tab');
    await h.p.clock.resume();
    const message = h.p.locator('#cfg-camera_fps .cfg-row-message');
    await until('the range named on the row', async () => (await message.count()) === 1);
    assert.deepEqual(h.posts, [{ camera_fps: '16' }], 'the step was overtaken and the refused value never sent');
    // The refusal puts back what the panel holds (the first value, applied meanwhile), so the next update
    // changes nothing on the row and the message stays.
    assert.equal(await fps.inputValue(), '16');
    const reads = h.reads();
    await until('an update from the panel after the refusal', () => h.reads() >= reads + 2, 3000);
    assert.equal(await message.count(), 1, 'the range stays named on the row');
    assert.equal(await fps.inputValue(), '16');
    h.state.settings.camera_fps = 22;
    await until('the change made elsewhere on the row', async () => await fps.inputValue() === '22', 3000);
  });

  // The first value is applied while a second is queued behind it; the panel refuses the second. The row
  // goes back to the value the panel now holds, as the panel stored it (a Panel ID is stored as its slug),
  // so the next update leaves the refusal on the row.
  const queuedRefusals = [
    { title: 'a refused queued value puts back the value applied before it', key: 'camera_fps', first: '16', stored: '16', second: '17', reason: 'Frame rate is busy' },
    { title: 'a refused queued value puts back the value as the panel stored it', key: 'panel_id', first: 'Porch Display', stored: 'porch_display', second: '!!!', reason: 'panel_id: must contain a letter or digit',
      store: (state) => { state.settings.panel_id = state.settings.panel_id.toLowerCase().replace(/[^a-z0-9]+/g, '_'); } },
    { title: 'a refused queued value puts back the address as the panel stored it', key: 'ha_url', first: 'http://homeassistant.local:8123/', stored: 'http://homeassistant.local:8123', second: '!!!', reason: 'ha_url: must be an http or https address',
      store: (state) => { state.settings.ha_url = state.settings.ha_url.replace(/\/+$/, ''); } },
    // A reply's settings can come from a snapshot taken before the write; only normalised values are read from it.
    { title: 'a refused queued value keeps the applied value over a stale reply', key: 'camera_fps', first: '16', stored: '16', second: '17', reason: 'Frame rate is busy',
      stale: true },
  ];
  for (const c of queuedRefusals) {
    engineTest(`${engine.name}: ${c.title}`, async (t) => {
      let count = 0, release;
      const h = await open(engine, t, {
        onPost: async (form, { apply, state }) => {
          if (++count > 1) {
            if (c.stale) state.settings[c.key] = Number(c.first);
            return { status: 400, body: { ok: false, message: c.reason } };
          }
          await new Promise((resolve) => { release = resolve; });
          const before = state.settings[c.key];
          const reply = await apply(form);
          if (c.store) c.store(state);
          // The panel's reads lag the write until after the refusal, and its reply carries the old value.
          if (c.stale) { state.settings[c.key] = before; reply.body.settings = { ...state.settings }; }
          return reply;
        },
      });
      const input = h.p.locator(`#cfg-${c.key} input`);
      const message = h.p.locator(`#cfg-${c.key} .cfg-row-message`);
      await input.fill(c.first); await input.press('Tab');
      await until('the first value in flight', () => h.posts.length === 1);
      await input.fill(c.second); await input.press('Tab');
      release();   // the second value was committed while the first was still in flight
      await until('the refusal on the row', async () => (await message.count()) === 1, 4000);
      assert.deepEqual(h.posts, [{ [c.key]: c.first }, { [c.key]: c.second }]);
      assert.equal(String(h.state.settings[c.key]), c.stored);
      assert.equal(await input.inputValue(), c.stored, 'the row shows what the panel holds');
      const reads = h.reads();
      await until('an update from the panel after the refusal', () => h.reads() >= reads + 2, 3000);
      assert.equal(await message.count(), 1, 'the refusal stays on the row');
      assert.equal(await message.textContent(), `Not saved: ${c.reason}`);
      assert.equal(await input.inputValue(), c.stored);
    });
  }

  engineTest(`${engine.name}: a sent secret is not shown back`, async (t) => {
    const h = await open(engine, t, { onPost: async (form, { state }) => ({ status: 200, body: { ok: true, status: 'saved', applied: [...form.keys()], pending: [], rejected: [] } }) });
    const token = h.p.locator('#cfg-ha_token input');
    await token.fill('secret-token');
    await token.press('Tab');
    await until('the token sent', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ ha_token: 'secret-token' }]);
    await until('the field blank again', async () => await token.inputValue() === '');
    await h.p.evaluate(() => window.ConfigurePage.render());
    assert.equal(await token.inputValue(), '', 'a later render does not bring it back');
  });

  engineTest(`${engine.name}: a change that was stored is not called unsaved when only the dashboard step failed`, async (t) => {
    const h = await open(engine, t, { onPost: async (form) => ({ status: 500, body: { ok: false, status: 'saved-partial', applied: [], pending: [...form.keys()], rejected: ['renderer'], message: 'Settings were saved, but these post-commit effects failed: renderer.' } }) });
    await toggle(h.p, 'dashboard_fullscreen').click();
    await until('the note on the row', async () => (await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').count()) === 1);
    assert.match(await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').textContent(), /^Saved, but /);
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'true', 'the stored value stays');
  });

  engineTest(`${engine.name}: a stored change whose entity-learning step failed is not called unsaved`, async (t) => {
    const h = await open(engine, t, { onPost: async (form) => ({ status: 500, body: { ok: false, status: 'saved-partial', applied: [...form.keys()], pending: [], rejected: ['dashboard_entity_learning_effect'], message: 'Settings were saved, but these post-commit effects failed: dashboard_entity_learning_effect.' } }) });
    await toggle(h.p, 'dashboard_fullscreen').click();
    await until('the note on the row', async () => (await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').count()) === 1);
    assert.match(await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').textContent(), /^Saved, but /);
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'true', 'the stored value stays');
  });

  engineTest(`${engine.name}: a refused dashboard lock restores the switch and gives the translated reason`, async (t) => {
    const strings = {
      'configure.kiosk.root': 'Root access required',
      'configure.kiosk.stopping': 'Restart underway',
      'configure.kiosk.marker': 'Recovery file unavailable',
      'configure.kiosk.policy': 'Android refused the lock',
    };
    let error;
    const h = await open(engine, t, {
      strings,
      onPost: async () => ({ status: 500, body: { ok: false, status: 'commit-failed', error, message: 'Server fallback' } }),
    });
    await h.p.evaluate(() => window.cfgTab(true));
    const row = h.p.locator('#cfg-kiosk_lock .cfg-row-message');
    for (const code of ['root', 'stopping', 'marker', 'policy', 'other']) {
      error = `kiosk-${code}`;
      const count = h.posts.length;
      await toggle(h.p, 'kiosk_lock').click();
      await until('lock refusal', async () => h.posts.length > count && await checked(h.p, 'kiosk_lock') === 'false' && await row.isVisible());
      assert.deepEqual(h.posts[count], { kiosk_lock: 'true' });
      if (code === 'other') {
        assert.match(await row.textContent(), /^Not saved\. The panel could not make this change/);
      } else {
        const message = `Not saved: ${strings['configure.kiosk.' + code]}`;
        assert.equal(await row.textContent(), message);
        await until('the refusal announced', async () => await h.p.locator('#cfg-msg').textContent() === message);
      }
    }
  });

  engineTest(`${engine.name}: a refused change puts the panel's value back and says why`, async (t) => {
    const h = await open(engine, t, { onPost: async () => ({ status: 400, body: { ok: false, message: 'Fullscreen is not available on this panel' } }) });
    await toggle(h.p, 'dashboard_fullscreen').click();
    await until('the refusal on the row', async () => (await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').count()) === 1);
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'false');
    assert.equal(await h.p.locator('#cfg-dashboard_fullscreen .cfg-row-message').textContent(), 'Not saved: Fullscreen is not available on this panel');
    await until('the refusal announced', async () => await h.p.locator('#cfg-msg').textContent() === 'Not saved: Fullscreen is not available on this panel');
  });

  engineTest(`${engine.name}: a pushed value does not overwrite a change in flight`, async (t) => {
    let release;
    const h = await open(engine, t, {
      onPost: async (form, { apply, state }) => {
        state.settings.camera_kbps = 3000;   // someone else changes another setting while ours is in flight
        await new Promise((resolve) => { release = resolve; });
        return apply(form);
      },
    });
    await toggle(h.p, 'dashboard_fullscreen').click();
    await until('the other change pushed during the send', async () => await h.p.locator('#cfg-camera_kbps input').inputValue() === '3000');
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'true', 'the stale pushed value does not undo the change in flight');
    release();
    await until('the settled row', async () => h.state.settings.dashboard_fullscreen === true);
    await h.p.waitForTimeout(300);
    assert.equal(await checked(h.p, 'dashboard_fullscreen'), 'true');
  });

  engineTest(`${engine.name}: a setting the dashboard does not show yet says so until it does`, async (t) => {
    const h = await open(engine, t);
    const note = h.p.locator('#cfg-dashboard_theme .renderer-pending-status');
    h.state.renderer_pending = ['dashboard_theme'];
    await until('the not-on-screen note', async () => (await note.count()) === 1);
    assert.equal(await note.textContent(), 'Saved; not on the dashboard yet.');
    h.state.renderer_pending = [];
    await until('the note to go once the dashboard shows it', async () => (await note.count()) === 0);
  });

  engineTest(`${engine.name}: typing keeps focus and text while a push arrives; the push lands on leaving`, async (t) => {
    const h = await open(engine, t);
    const id = h.p.locator('#cfg-panel_id input');
    await id.click();
    await h.p.keyboard.type('_x');
    h.state.settings.camera_kbps = 4000;
    await h.p.waitForTimeout(1200);
    assert.equal(await id.evaluate((el) => el === document.activeElement), true, 'the field keeps focus');
    assert.equal(await id.inputValue(), 'office_panel_x');
    await h.p.keyboard.press('Tab');
    await until('the typed value sent and the pushed one shown', async () => h.posts.length === 1 &&
      await h.p.locator('#cfg-camera_kbps input').inputValue() === '4000');
    assert.deepEqual(h.posts, [{ panel_id: 'office_panel_x' }]);
  });
}

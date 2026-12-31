// The System card while Panel Assistant sets its central values (system_central), in both engines at phone and laptop
// widths. A setting that follows All panels says "From All panels."; one this panel keeps its own value for shows the
// "This panel" pill, the All panels value and a Reset, which names the setting through the settings save
// (system_own_clear) so the panel follows All panels again. Keep ADB off made this panel's own by Network ADB says so.
// CPU profile, Network ADB and REST API stay per panel, and with no central values the card is exactly today's.
// The household Bluetooth proxy switch (bluetooth_central) says the same on its own row, and its Reset names its own group.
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
const LANGUAGES = ['auto', 'en', 'de', 'fr'];

function page() {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
    <div id="cfg-status" class="muted"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <div id="cfg-all-cards"><div id="cfg-groups" class="cards"></div></div>
    <div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${SCRIPTS.map((name) => `<script src="/${name}"></script>`).join('')}
  </body></html>`;
}

const field = (key, label, extra = {}) => ({ key, label, group: 'System', type: 'BOOL', tier: 'BASIC', available: true, ...extra });
const SCHEMA = [
  field('ui_language', 'Interface language', { type: 'ENUM', options: LANGUAGES, default: 'auto' }),
  field('notifications_enabled', 'Panel notifications'),
  field('dashboard_network_warning', 'Show network warning on dashboard'),
  field('cpu_governor', 'CPU profile', { type: 'ENUM', options: ['Auto', 'Performance', 'Efficiency'], default: 'Auto' }),
  field('rest_api', 'REST API'),
  field('network_adb', 'Network ADB'),
  field('adb_keep_off', 'Keep ADB off'),
  field('bluetooth_proxy', 'Bluetooth proxy'),
  field('voice_thinking_sound', 'Thinking sound', { group: 'Voice' }),
  field('kiosk_lock', 'Lock Android to dashboard'),
];
const FLEET = { ui_language: 'de', notifications_enabled: true, dashboard_network_warning: true, adb_keep_off: true };

// A fake panel that keeps its own set as the app does: a save that changes a value to the All panels value follows
// again, to any other value makes it this panel's own, and an unchanged value changes nothing; system_own_clear drops
// the key from the own set and the panel takes the All panels value.
async function harness({ fleet = FLEET, own = ['ui_language', 'adb_keep_off'], networkAdb = true, bluetooth = null } = {}) {
  const state = {
    settings: {
      ui_language: 'fr', notifications_enabled: true, dashboard_network_warning: true, cpu_governor: 'Auto',
      rest_api: false, network_adb: networkAdb, adb_keep_off: false, bluetooth_proxy: false,
      voice_thinking_sound: true, kiosk_lock: false,
    },
    ha_expose: {}, ha_auth: { configured: false }, apply_pending: {}, apply_stalled: [], renderer_pending: [],
    renderer_central: null,
    system_central: fleet ? { fleet, own, unavailable: [] } : null,
    bluetooth_central: bluetooth && { fleet: { bluetooth_proxy: true }, own: bluetooth, unavailable: [] },
    assist_central: fleet ? { fleet: { voice_thinking_sound: false }, own: ['voice_thinking_sound'], unavailable: [] } : null,
    behaviour_central: fleet ? { fleet: { kiosk_lock: true }, own: ['kiosk_lock'], unavailable: [] } : null,
  };
  const posts = [];
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(typeof body === 'string' ? body : JSON.stringify(body)); };
    if (path === '/') return send(page(), 'text/html');
    if (SCRIPTS.includes(path.slice(1))) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(SCHEMA);
    if (path === '/api/v1/config' && request.method === 'POST') {
      let raw = '';
      for await (const chunk of request) raw += chunk;
      const form = new URLSearchParams(raw);
      posts.push(Object.fromEntries(form));
      const central = state.system_central;
      for (const [key, value] of form) {
        if (key === 'assist_own_clear') {
          state.assist_central.own = [];
          state.settings[value] = state.assist_central.fleet[value];
          continue;
        }
        if (key === 'behaviour_own_clear') {
          state.behaviour_central.own = [];
          state.settings[value] = state.behaviour_central.fleet[value];
          continue;
        }
        if (key === 'system_own_clear') {
          central.own = central.own.filter((k) => k !== value);
          state.settings[value] = central.fleet[value];
          if (value === 'adb_keep_off' && central.fleet[value] === true) state.settings.network_adb = false;
          continue;
        }
        if (key === 'bluetooth_own_clear') {
          state.bluetooth_central.own = [];
          state.settings[value] = state.bluetooth_central.fleet[value];
          continue;
        }
        const current = state.settings[key];
        if (String(current) === value) continue;
        state.settings[key] = typeof current === 'boolean' ? value === 'true' : value;
        if (central && key in central.fleet) {
          const next = central.own.filter((k) => k !== key);
          if (String(central.fleet[key]) !== value) next.push(key);
          central.own = next;
        }
      }
      return send({ ok: true, status: 'saved', applied: [...form.keys()], pending: [], rejected: [], message: '', ...state });
    }
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(state);
    if (path === '/api/v1/apps') return send({ apps: [] });
    if (path === '/api/v1/config/home-dashboards') return send({ queried: true, items: [], default: { explicit: false, path: '' } });
    if (path === '/api/v1/radio' || path === '/api/v1/proximity') return send({ present: false });
    if (path === '/api/v1/config/discovery') return send({});
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, state, posts, url: `http://127.0.0.1:${server.address().port}` };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];

async function open(engine, t, options = {}, width = 390) {
  const h = await harness(options);
  const browser = await engine.type.launch(engine.launch);
  t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
  const p = await browser.newPage({ viewport: { width, height: 900 } });
  await p.goto(h.url);
  await p.locator('#cfg-ui_language').waitFor();
  return { ...h, p };
}

const line = (p, key) => p.locator(`#cfg-${key}-central`);
const until = async (what, predicate, ms = 3000) => {
  const end = performance.now() + ms;
  for (;;) {
    if (await predicate()) return;
    if (performance.now() > end) assert.fail(`${what} within ${ms} ms`);
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
};

// Every element of a row stays inside it and the page does not scroll sideways.
async function layout(p, key) {
  return p.locator(`#cfg-${key}`).evaluate((row) => {
    const box = row.getBoundingClientRect();
    return {
      rowOverflow: [...row.querySelectorAll('*')].filter((child) => {
        const b = child.getBoundingClientRect();
        return b.width > 0 && (b.left < box.left - 1 || b.right > box.right + 1);
      }).map((child) => child.className || child.tagName),
      pageOverflow: document.documentElement.scrollWidth > document.documentElement.clientWidth + 1,
    };
  });
}

for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;

  engineTest(`${engine.name}: following and own rows say where their value comes from`, async (t) => {
    const h = await open(engine, t);
    assert.equal(await line(h.p, 'notifications_enabled').textContent(), 'From All panels.');
    assert.equal(await line(h.p, 'dashboard_network_warning').textContent(), 'From All panels.');
    const language = line(h.p, 'ui_language');
    assert.equal(await language.locator('.pill.dot').textContent(), 'This panel');
    // The language is named as the menu names it, not by its wire value.
    assert.match(await language.textContent(), /All panels: Deutsch\./);
    assert.equal(await h.p.locator('#cfg-ui_language-central-reset').getAttribute('aria-label'),
      'Reset Interface language to the All panels value');
    const keepOff = line(h.p, 'adb_keep_off');
    assert.match(await keepOff.textContent(), /All panels: On\. Set when Network ADB was turned on\./);
    for (const key of ['cpu_governor', 'rest_api', 'network_adb']) {
      assert.equal(await line(h.p, key).count(), 0, `${key} stays per panel`);
    }
  });

  engineTest(`${engine.name}: Keep ADB off says why it is this panel's own only when Network ADB is on`, async (t) => {
    const h = await open(engine, t, { networkAdb: false });
    const keepOff = line(h.p, 'adb_keep_off');
    assert.match(await keepOff.textContent(), /All panels: On\./);
    assert.doesNotMatch(await keepOff.textContent(), /Network ADB/);
  });

  engineTest(`${engine.name}: Reset names the setting and the row follows All panels again`, async (t) => {
    const h = await open(engine, t);
    await h.p.locator('#cfg-ui_language-central-reset').click();
    await until('one settings write', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ system_own_clear: 'ui_language' }]);
    await until('the follow line', async () => await line(h.p, 'ui_language').textContent() === 'From All panels.');

    await h.p.locator('#cfg-adb_keep_off-central-reset').click();
    await until('the second write', () => h.posts.length === 2);
    assert.deepEqual(h.posts[1], { system_own_clear: 'adb_keep_off' });
    await until('the Keep ADB off follow line', async () => await line(h.p, 'adb_keep_off').textContent() === 'From All panels.');
    assert.deepEqual(h.state.system_central.own, []);
  });

  engineTest(`${engine.name}: a panel that keeps its own Bluetooth proxy choice says so until it is reset`, async (t) => {
    const h = await open(engine, t, { bluetooth: ['bluetooth_proxy'] });
    assert.match(await line(h.p, 'bluetooth_proxy').textContent(), /All panels: On\./);
    await h.p.locator('#cfg-bluetooth_proxy-central-reset').click();
    await until('the follow line', async () => await line(h.p, 'bluetooth_proxy').textContent() === 'From All panels.');
    assert.deepEqual(h.posts, [{ bluetooth_own_clear: 'bluetooth_proxy' }]);
    assert.deepEqual(h.state.system_central.own, ['ui_language', 'adb_keep_off'], 'the System choices stay');
  });

  engineTest(`${engine.name}: this panel's own thinking sound says so and resets to All panels`, async (t) => {
    const h = await open(engine, t);
    assert.match(await line(h.p, 'voice_thinking_sound').textContent(), /This panel\s*All panels: Off\./);
    await h.p.locator('#cfg-voice_thinking_sound-central-reset').click();
    await until('the follow line', async () => await line(h.p, 'voice_thinking_sound').textContent() === 'From All panels.');
    assert.deepEqual(h.posts, [{ assist_own_clear: 'voice_thinking_sound' }]);
  });

  engineTest(`${engine.name}: a panel unlocked by its owner says so and resets to All panels`, async (t) => {
    const h = await open(engine, t);
    assert.match(await line(h.p, 'kiosk_lock').textContent(), /This panel\s*All panels: On\./);
    await h.p.locator('#cfg-kiosk_lock-central-reset').click();
    await until('the follow line', async () => await line(h.p, 'kiosk_lock').textContent() === 'From All panels.');
    assert.deepEqual(h.posts, [{ behaviour_own_clear: 'kiosk_lock' }]);
  });

  engineTest(`${engine.name}: with no central values the card is today's`, async (t) => {
    const h = await open(engine, t, { fleet: null });
    assert.equal(await h.p.locator('[id$="-central"]').count(), 0);
    assert.equal(await h.p.locator('.renderer-central-follow, .renderer-central-own').count(), 0);
  });

  for (const width of [390, 1280]) {
    engineTest(`${engine.name}: the central lines fit their rows at ${width} px`, async (t) => {
      const h = await open(engine, t, {}, width);
      for (const key of ['ui_language', 'notifications_enabled', 'dashboard_network_warning', 'adb_keep_off']) {
        const result = await layout(h.p, key);
        assert.deepEqual(result.rowOverflow, [], `${key} overflows its row`);
        assert.equal(result.pageOverflow, false, `${key}: page scrolls sideways`);
      }
    });
  }
}

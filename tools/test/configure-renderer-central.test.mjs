// The Built-in renderer card while Panel Assistant sets its central values (renderer_central), in both engines at
// phone and laptop widths. A setting that follows All panels says "From All panels."; one this panel keeps its own
// value for shows the "This panel" pill, the All panels value and a Reset, which names the setting through the
// settings save (renderer_own_clear) so the panel follows All panels again, even when both values are equal. A setting outside the four, and the whole card
// with no central values, show exactly what they did before; a setting the panel does not offer has no row at all.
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
const THEMES = ['Follow Home Assistant', 'Dark', 'Light', 'Ambient'];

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

const field = (key, label, extra = {}) => ({ key, label, group: 'Dashboard', type: 'BOOL', tier: 'BASIC', available: true, ...extra });
const SCHEMA = [
  field('dashboard_theme', 'Dashboard theme', { type: 'ENUM', options: THEMES, default: 'Follow Home Assistant' }),
  field('dashboard_idle_return_min', 'Idle return to home (min)', { type: 'INT', min: 0, max: 1440, step: 1 }),
  field('dashboard_fullscreen', 'Hide Android system bars', { available: false }),
  field('dashboard_native_kiosk', 'Hide Home Assistant navigation'),
  field('dashboard_zoom', 'Zoom (%)', { type: 'INT', min: 50, max: 300, step: 1 }),
];
const FLEET = { dashboard_theme: 'Light', dashboard_idle_return_min: 10, dashboard_fullscreen: true, dashboard_native_kiosk: false };

// A fake panel that keeps its own set as the app does: a save that changes a value to the All panels value follows
// again, to any other value makes it this panel's own, and an unchanged value changes nothing; renderer_own_clear
// drops the key from the own set and the panel takes the All panels value.
async function harness({ fleet = FLEET, theme = 'Dark' } = {}) {
  const state = {
    settings: {
      dashboard_package: 'builtin', dashboard_theme: theme, dashboard_idle_return_min: 10,
      dashboard_fullscreen: false, dashboard_native_kiosk: true, dashboard_zoom: 100,
    },
    ha_expose: {}, ha_auth: { configured: false }, apply_pending: {}, apply_stalled: [], renderer_pending: [],
    renderer_central: fleet ? { fleet, own: ['dashboard_theme', 'dashboard_native_kiosk'], unavailable: ['dashboard_fullscreen'], ambient: false } : null,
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
      const central = state.renderer_central;
      for (const [key, value] of form) {
        if (key === 'renderer_own_clear') {
          central.own = central.own.filter((k) => k !== value);
          state.settings[value] = central.fleet[value];
          continue;
        }
        const current = state.settings[key];
        if (String(current) === value) continue;
        state.settings[key] = typeof current === 'boolean' ? value === 'true' : typeof current === 'number' ? Number(value) : value;
        if (central && key in central.fleet) {
          const own = central.own.filter((k) => k !== key);
          if (String(central.fleet[key]) !== value) own.push(key);
          central.own = own;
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
  await p.locator('#cfg-dashboard_theme').waitFor();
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

  engineTest(`${engine.name}: following, own and unoffered rows say where their value comes from`, async (t) => {
    const h = await open(engine, t);
    assert.equal(await line(h.p, 'dashboard_idle_return_min').textContent(), 'From All panels.');
    const theme = line(h.p, 'dashboard_theme');
    assert.equal(await theme.locator('.pill.dot').textContent(), 'This panel');
    assert.match(await theme.textContent(), /All panels: Light\./);
    assert.equal(await h.p.locator('#cfg-dashboard_theme-central-reset').getAttribute('aria-label'),
      'Reset Dashboard theme to the All panels value');
    assert.match(await line(h.p, 'dashboard_native_kiosk').textContent(), /All panels: Off\./);
    assert.equal(await h.p.locator('#cfg-dashboard_fullscreen').count(), 0, 'a setting this panel does not offer has no row');
    assert.equal(await line(h.p, 'dashboard_zoom').count(), 0, 'zoom stays per panel');
  });

  engineTest(`${engine.name}: Reset names the setting and the row follows All panels again`, async (t) => {
    const h = await open(engine, t);
    await h.p.locator('#cfg-dashboard_theme-central-reset').click();
    await until('one settings write', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ renderer_own_clear: 'dashboard_theme' }]);
    await until('the follow line', async () => await line(h.p, 'dashboard_theme').textContent() === 'From All panels.');
    assert.equal(await h.p.locator('#cfg-dashboard_theme select').inputValue(), 'Light');

    await h.p.locator('#cfg-dashboard_native_kiosk-central-reset').click();
    await until('the second write', () => h.posts.length === 2);
    assert.deepEqual(h.posts[1], { renderer_own_clear: 'dashboard_native_kiosk' });
    await until('the kiosk follow line', async () => await line(h.p, 'dashboard_native_kiosk').textContent() === 'From All panels.');
  });

  engineTest(`${engine.name}: Reset follows All panels again when this panel's own value equals it`, async (t) => {
    const h = await open(engine, t, { theme: 'Light' });
    assert.match(await line(h.p, 'dashboard_theme').textContent(), /All panels: Light\./);
    await h.p.locator('#cfg-dashboard_theme-central-reset').click();
    await until('one settings write', () => h.posts.length === 1);
    assert.deepEqual(h.posts, [{ renderer_own_clear: 'dashboard_theme' }]);
    await until('the follow line', async () => await line(h.p, 'dashboard_theme').textContent() === 'From All panels.');
    assert.deepEqual(h.state.renderer_central.own, ['dashboard_native_kiosk']);
  });

  engineTest(`${engine.name}: with no central values the card is today's`, async (t) => {
    const h = await open(engine, t, { fleet: null });
    assert.equal(await h.p.locator('[id$="-central"]').count(), 0);
    assert.equal(await h.p.locator('.renderer-central-follow, .renderer-central-own').count(), 0);
  });

  for (const width of [390, 1280]) {
    engineTest(`${engine.name}: the central lines fit their rows at ${width} px`, async (t) => {
      const h = await open(engine, t, {}, width);
      for (const key of ['dashboard_theme', 'dashboard_idle_return_min', 'dashboard_native_kiosk']) {
        const result = await layout(h.p, key);
        assert.deepEqual(result.rowOverflow, [], `${key} overflows its row`);
        assert.equal(result.pageOverflow, false, `${key}: page scrolls sideways`);
      }
    });
  }
}

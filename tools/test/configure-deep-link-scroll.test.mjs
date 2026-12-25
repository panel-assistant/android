// A link straight to a setting (/configure#cfg-<key>) must land on that setting in both engines. In the
// single-column regime off-screen cards lay out at a placeholder height; a jump computed on that geometry
// drifts once the cards above render at their real height, which Chromium's scroll anchoring hides and
// WebKit does not. A link followed on the page already open must land there too, below the sticky header.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { loadCatalogues, startLayoutServer } from './language-layout/harness.mjs';
import { PAGES } from './language-layout/pages/index.mjs';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';
const TARGET = 'g11_f11';
const HEADER = '<div class="topbar"><div style="height:88px">Panel</div></div>';

function page() {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
    <span id="hardened-approval-description"></span><span id="hardened-approval-conditional-description"></span>
    <button id="tab-basic"></button><button id="tab-adv"></button>
    ${HEADER}<p id="notice"><a href="#cfg-ha-oauth">sign-in row</a> <a href="#cfg-g11_adv">advanced setting</a>
    <a href="#cfg-log_ship_enabled">log shipping</a> <a href="#cfg-auto_brightness_minimum_percent">minimum level</a> <a href="#cfg-tall">tall setting</a></p><input id="cfg-filter">
    <div id="cfg-status" class="muted"></div><div id="cfg-groups" class="cards"></div>
    <div id="proximity-learning-mount"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    <script src="/configure-state.js"></script><script src="/configure-view.js"></script><script src="/configure-help.js"></script><script src="/configure-controls.js"></script><script src="/configure-brightness.js"></script><script src="/configure-auto-sleep.js"></script><script src="/configure-cards.js"></script><script src="/configure-render.js"></script><script src="/configure.js"></script><script src="/proximity-learning.js"></script>
  </body></html>`;
}

function installPage() {
  return `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
    ${HEADER}<div style="height:3000px">Cards above</div><div class="card" id="cfg-tame"><button>Apply</button><div style="height:900px">Packages</div></div><div style="height:3000px">Cards below</div>
    <p><a href="#cfg-tame">Vendor packages</a></p>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script><script src="/install.js"></script></body></html>`;
}

// Twelve groups of twelve settings with long help, so every card is far taller than the 300px placeholder. The
// sign-in row is drawn under the address, and the last group has a setting that Basic view hides. As on a panel, every
// Logging setting is advanced, and the brightness limits are drawn only while auto brightness is on.
function schema() {
  const fields = [{ key: 'ha_url', label: 'Home Assistant URL', group: 'Home Assistant connection', type: 'TEXT', tier: 'BASIC', available: true, help: '' }];
  for (let g = 0; g < 12; g++) for (let f = 0; f < 12; f++) fields.push({
    key: `g${g}_f${f}`, label: `Setting ${g}.${f}`, group: `Group ${g}`, type: 'BOOL', tier: 'BASIC', available: true,
    help: 'A deliberately long help text that wraps over several lines on a narrow panel so the card is tall. '.repeat(3),
  });
  fields.push({ key: 'g11_adv', label: 'Setting 11.advanced', group: 'Group 11', type: 'BOOL', tier: 'ADVANCED', available: true, help: '' });
  fields.push({ key: 'log_ship_enabled', label: 'Ship logs', group: 'Logging', type: 'BOOL', tier: 'ADVANCED', available: true, help: '' });
  fields.push({ key: 'auto_brightness', label: 'Auto brightness', group: 'Display', type: 'BOOL', tier: 'BASIC', available: true, help: '' });
  fields.push({ key: 'auto_brightness_minimum_percent', label: 'Minimum level', group: 'Display', type: 'INT', min: 4, max: 99, tier: 'ADVANCED', available: true, help: '' });
  fields.push({ key: 'tall', label: 'A label that wraps over many lines. '.repeat(60), group: 'Group 5', type: 'BOOL', tier: 'BASIC', available: true, help: '' });
  return fields;
}

// Auto-sleep on, from the panel's own sensor: its card is kept between draws and links to the proximity card.
const AUTO_SLEEP = {
  settings: { presence_mode: 'automatic', auto_sleep: 'true' },
  fields: [
    { key: 'presence_mode', label: 'Activity source', group: 'Behaviour', type: 'ENUM', tier: 'BASIC', available: true, options: ['automatic', 'off'], help: '' },
    { key: 'auto_sleep', label: 'Sleep on its own', group: 'Behaviour', type: 'BOOL', tier: 'BASIC', available: true, help: '' },
  ],
};

async function harness({ settings = {}, fields = [] } = {}) {
  const writes = [];
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    if (request.method !== 'GET') writes.push(path);
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(body); };
    if (path === '/') return send(page(), 'text/html');
    if (path === '/install') return send(installPage(), 'text/html');
    if (['/configure-state.js', '/configure-view.js', '/configure-help.js', '/configure-controls.js', '/configure-brightness.js', '/configure-auto-sleep.js', '/configure-cards.js', '/configure-render.js', '/configure.js', '/install.js'].includes(path) || path === '/proximity-learning.js') return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(JSON.stringify([...schema(), ...fields]));
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(JSON.stringify({ settings: { ha_url: 'http://ha.invalid:8123', auto_brightness: 'false', auto_brightness_minimum_percent: '12', ...settings }, ha_expose: {}, ha_auth: { configured: false } }));
    if (path === '/api/v1/apps') return send(JSON.stringify({ apps: [] }));
    if (path === '/api/v1/config/home-dashboards') return send(JSON.stringify({ queried: true, items: [], default: { explicit: false, path: '' } }));
    if (['/api/v1/radio', '/api/v1/proximity'].includes(path)) return send(JSON.stringify({ present: false }));
    if (path === '/api/v1/config/discovery') return send('{}');
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, writes, url: `http://127.0.0.1:${server.address().port}` };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];

/** A whole page of a slow panel: cards are drawn as they near the window, and grow when a reply matching [slow] arrives. */
async function slowPage(t, name, slow) {
  const { catalogues, locales } = await loadCatalogues();
  const page = PAGES.find((item) => item.name === name);
  const server = await startLayoutServer([{ ...page, async api(url, ...rest) {
    if (slow.test(url.pathname)) await new Promise((resolve) => setTimeout(resolve, 2500));
    return page.api(url, ...rest);
  } }], catalogues, locales);
  t.after(() => { server.closeAllConnections(); return new Promise((resolve) => server.close(resolve)); });
  return `http://127.0.0.1:${server.address().port}${page.path}?lang=en`;
}
const installPageSlow = (t) => slowPage(t, 'install', /\/install\/versions$/);

/** Fails unless [target] starts below the header and its own control can be pressed: on screen, under nothing. */
async function assertPressable(p, target, what) {
  await p.waitForTimeout(600);
  const seen = await p.evaluate((id) => {
    const row = document.getElementById(id); if (!row) return { missing: id };
    const control = row.querySelector('.fctl > *, button'); const top = row.getBoundingClientRect().top;
    const box = control.getBoundingClientRect(); const header = document.querySelector('.topbar').getBoundingClientRect().bottom;
    const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2);
    return { ok: top >= header && box.bottom <= window.innerHeight && control.contains(hit), row: top, control: box.top, header, scrolled: window.scrollY, hash: location.hash };
  }, target);
  assert.ok(seen.ok, `${what}: ${JSON.stringify(seen)}`);
}

for (const engine of engines) {
  async function open(t, path, viewport, panel) {
    const h = await harness(panel);
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const p = await browser.newPage({ viewport });
    await p.goto(h.url + path);
    p.writes = h.writes;
    return p;
  }

  for (const viewport of [{ width: 1456, height: 900 }, { width: 480, height: 480 }]) {
    const size = `${viewport.width}x${viewport.height}`;
    (engine.available ? test : test.skip)(`${engine.name}: a link followed on Configure itself lands below the header, once and again (${size})`, async (t) => {
      const p = await open(t, '/', viewport);
      await p.locator('#cfg-ha-oauth').waitFor();
      const link = p.getByRole('link', { name: 'sign-in row' });
      await link.click();
      await assertPressable(p, 'cfg-ha-oauth', 'first click');
      // The address already names the row now, so a second click changes no hash.
      await p.evaluate(() => window.scrollTo(0, 0));
      await link.click();
      await assertPressable(p, 'cfg-ha-oauth', 'second click');
    });
  }

  (engine.available ? test : test.skip)(`${engine.name}: a link on Configure reaches a row that Basic view or a filter hides`, async (t) => {
    const p = await open(t, '/', { width: 1456, height: 900 });
    await p.locator('#cfg-ha-oauth').waitFor();
    assert.equal(await p.locator('#cfg-g11_adv').count(), 0, 'Basic view hides the advanced setting');
    await p.getByRole('link', { name: 'advanced setting' }).click();
    await assertPressable(p, 'cfg-g11_adv', 'an advanced setting');
    // Typed while that jump is still settling, the filter must hold.
    await p.locator('#cfg-filter').fill('Setting 5.');
    await p.locator('#cfg-ha-oauth').waitFor({ state: 'detached', timeout: 5000 });
    assert.equal(await p.locator('#cfg-filter').inputValue(), 'Setting 5.');
    // The jump's own draw must bring the row back; a later redraw would hide that it did not.
    assert.equal(await p.evaluate(() => new Promise((resolve) => {
      addEventListener('hashchange', () => resolve(!!document.getElementById('cfg-ha-oauth')), { once: true });
      document.querySelector('#notice a').click();
    })), true, 'the filtered row is drawn at once');
    await assertPressable(p, 'cfg-ha-oauth', 'a filtered row');
  });

  (engine.available ? test : test.skip)(`${engine.name}: a link shows a setting that Basic view leaves out with its whole card, or that another setting makes moot`, async (t) => {
    const p = await open(t, '/', { width: 480, height: 480 });
    await p.locator('#cfg-ha-oauth').waitFor();
    for (const [name, id] of [['log shipping', 'cfg-log_ship_enabled'], ['minimum level', 'cfg-auto_brightness_minimum_percent']]) {
      assert.equal(await p.locator(`#${id}`).count(), 0, `${name} starts hidden`);
      await p.getByRole('link', { name }).click();
      await assertPressable(p, id, name);
    }
    assert.equal(await p.locator('#cfg-auto_brightness [role=switch]').getAttribute('aria-checked'), 'false');
    assert.deepEqual(p.writes, [], 'following a link saves nothing');
    // The view remembers a revealed card, so the owner needs a way to put it away again.
    await p.locator('[data-config-group="Logging"] .cfg-more').click();
    await p.locator('#cfg-log_ship_enabled').waitFor({ state: 'detached', timeout: 5000 });
  });

  (engine.available ? test : test.skip)(`${engine.name}: a link to a setting taller than the window shows its start`, async (t) => {
    const p = await open(t, '/', { width: 480, height: 480 });
    await p.locator('#cfg-ha-oauth').waitFor();
    await p.getByRole('link', { name: 'tall setting' }).click();
    await p.waitForTimeout(600);
    const seen = await p.evaluate(() => ({ ...document.getElementById('cfg-tall').getBoundingClientRect().toJSON(), header: document.querySelector('.topbar').getBoundingClientRect().bottom }));
    assert.ok(seen.height > 480 && seen.top >= seen.header && seen.top < 240, JSON.stringify(seen));
  });

  (engine.available ? test : test.skip)(`${engine.name}: the Auto-sleep card's link reaches the proximity card, once and again`, async (t) => {
    const p = await open(t, '/', { width: 480, height: 480 }, AUTO_SLEEP);
    const link = p.getByRole('link', { name: 'Set up proximity on panel' });
    for (const what of ['first click', 'second click']) {
      // At the foot of the window, so the card after it is out of sight, and pressed once it holds still: cards above
      // take their real height only as they near the window, and WebKit does not hold the page in place while they do.
      await link.evaluate(async (node) => {
        for (let still = 0, top; still < 10; still++) {
          node.scrollIntoView({ block: 'end' });
          await new Promise(requestAnimationFrame);
          const now = node.getBoundingClientRect().top;
          if (now !== top) { still = 0; top = now; }
        }
      });
      await link.click();
      await assertPressable(p, 'cfg-proximity-learning', what);
    }
  });

  (engine.available ? test : test.skip)(`${engine.name}: a link that clears the filter draws the whole Auto-sleep card again`, async (t) => {
    const p = await open(t, '/', { width: 1456, height: 900 }, AUTO_SLEEP);
    await p.locator('#cfg-presence_mode').waitFor();
    await p.locator('#cfg-filter').fill('Sleep on its own');
    await p.locator('#cfg-presence_mode').waitFor({ state: 'detached', timeout: 5000 });
    assert.equal(await p.evaluate(() => new Promise((resolve) => {
      addEventListener('hashchange', () => resolve(!!document.getElementById('cfg-presence_mode')), { once: true });
      document.querySelector('#notice a').click();
    })), true);
  });

  (engine.available ? test : test.skip)(`${engine.name}: a hash that names no setting leaves the page as drawn`, async (t) => {
    const p = await open(t, '/', { width: 1456, height: 900 });
    await p.locator('#cfg-ha-oauth').waitFor();
    await p.waitForTimeout(600); // the reads that follow the first draw
    await p.evaluate(() => { window.drawn = document.getElementById('cfg-ha-oauth'); location.hash = '#download'; });
    await p.waitForTimeout(200);
    assert.equal(await p.evaluate(() => window.drawn.isConnected), true);
  });

  (engine.available ? test : test.skip)(`${engine.name}: a link followed on Install itself lands below the header`, async (t) => {
    const p = await open(t, '/install', { width: 480, height: 480 });
    await p.getByRole('link', { name: 'Vendor packages' }).click();
    await p.waitForTimeout(1200); // the smooth scroll
    await assertPressable(p, 'cfg-tame', 'the vendor card');
  });

  for (const id of ['cfg-tame', 'cfg-display']) {
    (engine.available ? test : test.skip)(`${engine.name}: a fresh Install page opened at #${id} settles with its heading below the header`, async (t) => {
      const url = await installPageSlow(t);
      const browser = await engine.type.launch(engine.launch); t.after(() => browser.close());
      const p = await browser.newPage({ viewport: { width: 480, height: 480 } });
      await p.goto(`${url}#${id}`);
      await p.waitForFunction(() => document.querySelector('.cvsel option[value^="v"]'), null, { timeout: 15_000 });
      await p.waitForTimeout(2000);
      const seen = await p.evaluate((target) => {
        const heading = document.querySelector(`#${target} h2`).getBoundingClientRect();
        return { top: heading.top, bottom: heading.bottom, header: document.querySelector('.topbar').getBoundingClientRect().bottom };
      }, id);
      assert.ok(seen.top >= seen.header && seen.bottom <= 240, JSON.stringify(seen));
    });
  }

  (engine.available ? test : test.skip)(`${engine.name}: a setting opened on a slow panel stays in view when the late replies arrive`, async (t) => {
    const url = await slowPage(t, 'configure', /\/api\/v1\/(?!config(\/values|\/schema)?$)/);
    const browser = await engine.type.launch(engine.launch); t.after(() => browser.close());
    const p = await browser.newPage({ viewport: { width: 480, height: 480 } });
    await p.goto(`${url}#cfg-keep_awake`);
    await p.locator('#cfg-keep_awake').waitFor();
    await p.waitForTimeout(5000);
    await assertPressable(p, 'cfg-keep_awake', 'after the late replies');
  });

  (engine.available ? test : test.skip)(`${engine.name}: a user who scrolls away from the linked Install card is not pulled back`, async (t) => {
    const url = await installPageSlow(t);
    const browser = await engine.type.launch(engine.launch); t.after(() => browser.close());
    const p = await browser.newPage({ viewport: { width: 480, height: 480 } });
    await p.goto(`${url}#cfg-tame`);
    await p.waitForTimeout(500);
    await p.mouse.move(240, 300);
    await p.mouse.wheel(0, -20_000);
    await p.waitForFunction(() => document.querySelector('.cvsel option[value^="v"]'), null, { timeout: 15_000 });
    await p.waitForTimeout(2000);
    assert.ok(await p.evaluate(() => window.scrollY) < 200);
  });

  (engine.available ? test : test.skip)(`${engine.name}: a deep link at 480x480 lands on a setting far down the page`, async (t) => {
    const h = await harness();
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const p = await browser.newPage({ viewport: { width: 480, height: 480 } });
    await p.goto(`${h.url}/#cfg-${TARGET}`);
    await p.locator(`#cfg-${TARGET}`).waitFor();
    await p.waitForTimeout(2500); // past the 1400 ms exact-layout release
    const box = await p.evaluate((id) => {
      const r = document.getElementById(id).getBoundingClientRect();
      return { top: r.top, bottom: r.bottom, scrollY: window.scrollY, height: document.documentElement.scrollHeight };
    }, `cfg-${TARGET}`);
    assert.ok(box.scrollY > 2000, `the page must actually scroll: ${JSON.stringify(box)}`);
    assert.ok(box.top >= 0 && box.bottom <= 480, `setting must end in view: ${JSON.stringify(box)}`);
  });
}

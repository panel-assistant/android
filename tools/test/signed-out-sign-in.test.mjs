// A panel signed out of Home Assistant must offer sign-in where its owner looks: in the notice on Dashboard and
// Configure, and in the Configure row that notice links to. The pages and the setting schema are the ones the real server
// draws for a signed-out panel. Run PicklesPageFixtureTest first: it writes them (app/build/test-fixtures).
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { attachUiSocket, loopbackAnswer } from './fixtures/ui-socket.mjs';

const assets = new URL('../../app/src/main/assets/', import.meta.url);
const fixture = (name) => readFile(new URL(`../../app/build/test-fixtures/signed-out/${name}`, import.meta.url), 'utf8');
const HA_URL = 'http://ha.invalid:8123';
const types = { css: 'text/css', svg: 'image/svg+xml', js: 'application/javascript' };

/** The signed-out panel. [start] answers a sign-in start, or drops the connection instead; [schema] adjusts the schema the server wrote, which
 * waits for [schemaReady]. */
async function panel(t, { start, schemaReady, settings = {}, schema = (fields) => fields, radio = { present: false } } = {}) {
  const starts = []; const account = { phase: 'not_configured' };
  const config = { settings: { ha_url: HA_URL, ...settings }, ha_expose: {}, ha_auth: { configured: false } };
  const fields = schema(JSON.parse(await fixture('schema.json')));
  const server = createServer(async (request, response) => {
    const { pathname } = new URL(request.url, 'http://panel.test');
    const json = (body, status = 200) => { response.writeHead(status, { 'content-type': 'application/json' }); response.end(JSON.stringify(body)); };
    const page = async (name) => { response.setHeader('content-type', 'text/html'); response.end(await fixture(name)); };
    if (pathname === '/') return page('dashboard.html');
    if (pathname === '/configure') return page('configure.html');
    if (pathname === '/authorize') { response.setHeader('content-type', 'text/html'); return response.end('<h1>Home Assistant</h1>'); }
    if (pathname === '/api/v1/config/schema') { await schemaReady; return json(fields); }
    if (pathname === '/api/v1/config' || pathname === '/api/v1/config/values') return json(config);
    if (pathname === '/api/v1/radio') return json(radio);
    if (pathname === '/api/v1/ha/oauth/status') return json(account);
    if (pathname === '/api/v1/ha/oauth/start') {
      let body = ''; for await (const chunk of request) body += chunk;
      starts.push(Object.fromEntries(new URLSearchParams(body)));
      if (start?.lost) { doors.forEach((door) => door.destroy()); return response.destroy(); }
      return start ? json(start.body, start.status) : json({ ok: true, authorization_url: `${origin}/authorize` });
    }
    if (pathname.startsWith('/api/')) return json({ apps: [], items: [], present: false, hist: { cpu: [], ram: [], gpu: [] } });
    try {
      const name = pathname.replace(/^\/(assets\/)?/, '');
      const body = await readFile(new URL(name, assets));
      response.setHeader('content-type', types[name.split('.').pop()] || 'application/octet-stream');
      response.end(body);
    } catch { response.writeHead(404); response.end(); }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const origin = `http://127.0.0.1:${server.address().port}`;
  const doors = new Set(); server.on('upgrade', (_, socket) => doors.add(socket));
  await attachUiSocket(server, loopbackAnswer(server), { record: null });
  t.after(() => { server.closeAllConnections(); return new Promise((resolve) => server.close(resolve)); });
  return { origin, starts, account };
}

const row = (page) => page.locator('#cfg-ha-oauth');
const notice = (page) => page.locator('.notice', { hasText: 'Next: Home Assistant sign-in.' });

/** Whether [locator] can be pressed where it is: on screen, below the sticky header and under nothing. */
async function pressable(locator) {
  return locator.evaluate((button) => {
    const box = button.getBoundingClientRect(); const header = document.querySelector('.topbar').getBoundingClientRect();
    const hit = document.elementFromPoint(box.left + box.width / 2, box.top + box.height / 2);
    return { drawn: button.isConnected, clear: box.top >= header.bottom && box.bottom <= window.innerHeight, hit: button.contains(hit), top: box.top, header: header.bottom };
  });
}

async function assertPressable(locator, what) {
  await locator.page().waitForTimeout(400);
  // A redraw can replace the button between finding and measuring it, and the page looks again once its cards settle. Keep
  // this short: given longer, WebKit can put a card it had moved back by itself, and the row would only look kept.
  let seen = await pressable(locator);
  for (let tries = 0; !(seen.drawn && seen.clear && seen.hit) && tries < 5; tries++) {
    await locator.page().waitForTimeout(100);
    seen = await pressable(locator);
  }
  assert.ok(seen.clear && seen.hit, `${what}: ${JSON.stringify(seen)}`);
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] }, available: existsSync(process.env.CHROME || '/usr/bin/chromium') },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
// Short enough that the page can scroll the row to the very top, as a real panel's longer page can.
const viewports = [{ width: 1456, height: 600 }, { width: 480, height: 480 }];

for (const engine of engines) {
  const browserTest = engine.available ? test : test.skip;
  async function open(t, url, viewport = viewports[0]) {
    const browser = await engine.type.launch(engine.launch);
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport });
    page.setDefaultTimeout(5_000);
    await page.goto(url);
    return page;
  }

  for (const viewport of viewports) {
    browserTest(`${engine.name}: the notice's link from Configure lands on a Sign in button that can be pressed (${viewport.width}x${viewport.height})`, async (t) => {
      const { origin, starts } = await panel(t);
      const page = await open(t, `${origin}/configure`, viewport);
      await row(page).waitFor();
      assert.equal(await page.locator('#tier-basic').isChecked(), true, 'the default Basic view');
      const link = notice(page).getByRole('link', { name: 'connect this panel from a browser' });
      await link.click();
      const button = row(page).getByRole('button', { name: 'Sign in', exact: true });
      await assertPressable(button, 'first click');
      // The address already names the row now, so a second click changes no hash.
      await page.evaluate(() => window.scrollTo(0, 0));
      await link.click();
      await assertPressable(button, 'second click');
      const popup = page.waitForEvent('popup');
      await button.click();
      await (await popup).waitForURL(`${origin}/authorize`);
      assert.equal(starts.length, 1);
    });
  }

  browserTest(`${engine.name}: the notice's link from Dashboard reaches the row past a remembered filter`, async (t) => {
    const { origin } = await panel(t);
    const page = await open(t, `${origin}/configure`);
    await row(page).waitFor();
    await page.locator('#cfg-filter').fill('language');
    await row(page).waitFor({ state: 'detached' });
    await page.goto(origin);
    await notice(page).getByRole('link', { name: 'connect this panel from a browser' }).click();
    await assertPressable(row(page).getByRole('button', { name: 'Sign in', exact: true }), 'from Dashboard');
  });

  for (const path of ['/', '/configure']) {
    browserTest(`${engine.name}: the notice on ${path} signs in from where it is and goes away once signed in`, async (t) => {
      const { origin, starts, account } = await panel(t);
      const page = await open(t, origin + path);
      if (path === '/configure') await row(page).waitFor();
      const button = notice(page).getByRole('button', { name: 'Sign in to Home Assistant' });
      await assertPressable(button, 'the notice button');
      const popupReady = page.waitForEvent('popup');
      await button.click();
      const popup = await popupReady;
      await popup.waitForURL(`${origin}/authorize`);
      assert.equal(await popup.evaluate(() => window.opener), null);
      assert.deepEqual(starts.map((start) => [start.ha_url, start.return_surface]), [[HA_URL, 'configure']]);
      assert.equal(await notice(page).getByRole('link', { name: 'Open sign-in' }).getAttribute('href'), `${origin}/authorize`);
      account.phase = 'connected';
      await notice(page).waitFor({ state: 'detached', timeout: 10_000 });
    });
  }

  browserTest(`${engine.name}: the notice signs in at the saved address before Configure has loaded its settings`, async (t) => {
    let load; const schemaReady = new Promise((resolve) => { load = resolve; });
    const { origin, starts } = await panel(t, { schemaReady });
    t.after(() => load());
    const page = await open(t, `${origin}/configure`);
    const popupReady = page.waitForEvent('popup');
    await notice(page).getByRole('button', { name: 'Sign in to Home Assistant' }).click();
    await (await popupReady).waitForURL(`${origin}/authorize`);
    assert.equal(await row(page).count(), 0);
    assert.deepEqual(starts.map((start) => start.ha_url), [HA_URL]);
    load();
    await row(page).waitFor();
    assert.equal(await notice(page).getByRole('link', { name: 'Open sign-in' }).isVisible(), true);
  });

  browserTest(`${engine.name}: a refused start says where to sign in instead`, async (t) => {
    const { origin } = await panel(t, { start: { status: 403, body: { error: 'rest_api_off' } } });
    const page = await open(t, origin);
    await notice(page).getByRole('button', { name: 'Sign in to Home Assistant' }).click();
    await notice(page).getByText(/Sign in on the panel's own screen/).waitFor();
    assert.equal(await notice(page).getByRole('button', { name: 'Sign in to Home Assistant' }).isEnabled(), true);
  });

  for (const path of ['/', '/configure']) {
    browserTest(`${engine.name}: a start the panel never answers says so on ${path}`, async (t) => {
      const { origin } = await panel(t, { start: { lost: true } });
      const page = await open(t, origin + path);
      const place = path === '/' ? notice(page) : row(page);
      const button = place.getByRole('button', { name: path === '/' ? 'Sign in to Home Assistant' : 'Sign in', exact: true });
      await button.click();
      await place.getByText(/The panel did not answer, so sign-in has not started/).waitFor();
      assert.equal(await button.isEnabled(), true);
    });
  }

  browserTest(`${engine.name}: the row asks for an address only while none is set`, async (t) => {
    const set = await open(t, `${(await panel(t)).origin}/configure`);
    await row(set).getByText('Sign in', { exact: true }).first().waitFor();
    assert.equal(await row(set).getByText(/Enter the Home Assistant URL above/).isVisible(), false);
    const blank = await open(t, `${(await panel(t, { settings: { ha_url: '' } })).origin}/configure`);
    await row(blank).getByText(/Enter the Home Assistant URL above/).waitFor();
    assert.equal(await row(blank).getByRole('button', { name: 'Sign in', exact: true }).isEnabled(), false);
  });

  browserTest(`${engine.name}: every setting Dashboard links to is shown in Basic view, below the header`, async (t) => {
    const { origin } = await panel(t);
    const page = await open(t, origin, viewports[1]);
    const ids = await page.evaluate(() => [...new Set([...document.querySelectorAll('a.cfglink')].filter((link) => /\/configure$/.test(link.pathname)).map((link) => link.hash.slice(1)))]);
    assert.ok(ids.includes('cfg-auto_brightness_minimum_percent'), `a limit drawn only with auto brightness on is linked: ${ids}`);
    await page.goto(`${origin}/configure`);
    await row(page).waitFor();
    const wrong = [];
    for (const id of ids) {
      await page.evaluate((hash) => { location.hash = hash; }, id);
      await page.waitForTimeout(400);
      const seen = await page.evaluate((target) => {
        const node = document.getElementById(target); const header = document.querySelector('.topbar').getBoundingClientRect().bottom;
        return node ? { top: node.getBoundingClientRect().top, header, ok: node.getBoundingClientRect().top >= header && node.getBoundingClientRect().top < window.innerHeight } : { ok: false, missing: true };
      }, id);
      if (!seen.ok) wrong.push({ id, ...seen });
    }
    assert.deepEqual(wrong, []);
  });

  browserTest(`${engine.name}: a link to a row drawn under an advanced setting shows that row in Basic view`, async (t) => {
    const { origin } = await panel(t, {
      schema: (fields) => fields.map((field) => (field.key === 'zigbee_router' ? { ...field, available: true } : field)),
      radio: { present: true, router_enabled: false, state: 'off', attributes: {} },
    });
    const page = await open(t, `${origin}/configure`);
    await row(page).waitFor();
    assert.equal(await page.locator('#cfg-zigbee_join').count(), 0);
    await page.evaluate(() => { location.hash = '#cfg-zigbee_join'; });
    await assertPressable(page.locator('#cfg-zigbee_join button').first(), 'the join row');
  });
}

import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { drawn, tabTo } from './fixtures/keyboard.mjs';

const defaultAsset = fileURLToPath(new URL('../../app/src/main/assets/setup.js', import.meta.url));
const setupAsset = process.argv[2] ? resolve(process.argv[2]) : defaultAsset;
const chrome = process.env.CHROME || '/usr/bin/chromium';
const browserTest = existsSync(chrome) ? test : test.skip;

const STAGES = [
  'identity', 'renderer', 'ha_url', 'ha_credentials', 'home_dashboard', 'entity_filter', 'render_proof',
];

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  test(`Setup dashboard route corpus preserves advisory checks and submitted values in ${engine}`, async (t) => {
    const matrix = JSON.parse(await readFile(new URL('./fixtures/dashboard-path-parity.json', import.meta.url), 'utf8'));
    const rig = await openRig(t, {
      // The filter is answered so these dashboard saves post only the dashboard.
      initialJourney: journey('home_dashboard', { home_dashboard: { value: '/alpha' }, entity_filter: { relevant: true, answered: true, enabled: false, count: 321, level: 'green', confidence: 'estimated', tier: 'capable' } }),
      locale: 'en',
      dashboards: {
        queried: true,
        items: [
          { group: 'dashboard', path: '/alpha', title: 'Alpha' },
          { group: 'dashboard', path: '/lovelace', title: 'Overview' },
        ],
        default: { explicit: true, path: '/alpha' },
      },
    }, '/', browserType);
    const select = rig.page.locator('#wiz-home_dashboard');
    const input = rig.page.locator('#wiz-home_dashboard_custom');
    const primary = rig.page.locator('button.wiz-primary');
    const note = rig.page.locator('#wiz-home_dashboard_custom_note');
    const posts = () => rig.state.requests.filter((request) => request.method === 'POST');

    async function resetCustom(path) {
      await rig.page.goto(rig.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
      await select.locator('option[value="__custom__"]').waitFor({ state: 'attached' });
      await select.selectOption('__custom__');
      await input.fill(path);
    }

    for (const path of [...matrix.serverAccepts, ...matrix.clientAcceptsServerRejects]) {
      await resetCustom(path);
      assert.equal(await primary.isEnabled(), true, `${engine} accepts Custom ${JSON.stringify(path)}`);
      const before = posts().length;
      const answered = rig.page.waitForResponse((response) =>
        response.url().endsWith('/api/v1/setup/home-dashboard') && response.request().method() === 'POST');
      await primary.click();
      await answered;
      const sent = posts().slice(before);
      assert.deepEqual(sent.map((request) => request.path), ['/api/v1/config', '/api/v1/setup/home-dashboard'], path);
      assert.deepEqual([...new URLSearchParams(sent[0].body)], [['home_dashboard', path.trim()]], path);
      assert.equal(new URLSearchParams(sent[1].body).has('home_dashboard'), false, 'the setup answer never carries a picker sentinel');
    }

    for (const path of [...matrix.clientMustReject, ...matrix.meansAccountDefault]) {
      await resetCustom(path);
      assert.equal(await primary.isDisabled(), true, `${engine} refuses Custom ${JSON.stringify(path)}`);
      const before = posts().length;
      // Dispatching bypasses the disabled button so the submit handler's own refusal is exercised too.
      // Attach the rejection handler before the browser command can outlast this observation window.
      const noPost = assert.rejects(
        rig.page.waitForRequest((request) => request.method() === 'POST', { timeout: 150 }), /Timeout/);
      await Promise.all([primary.dispatchEvent('click'), noPost]);
      assert.equal(posts().length, before, `${engine} does not post ${JSON.stringify(path)}`);
    }

    for (const { path, unknownRoot } of matrix.rootNotes) {
      await resetCustom(path);
      assert.equal(await note.evaluate((element) => element.classList.contains('warn') || element.dataset.severity === 'warning'), !!unknownRoot, path);
      const explanation = await note.evaluate((el) => (el.querySelector('.notice-detail') || el).textContent);
      assert.equal(explanation, unknownRoot
        ? `${unknownRoot} is not in this panel’s list of Home Assistant dashboards, so the panel may open a different one. Choose one from the list, or create this one or grant access to it in Home Assistant.`
        : await primary.isDisabled() ? 'Enter a dashboard path, for example /dashboard-name/tab-name.'
          : 'A path on this Home Assistant, starting with a dashboard from the list.', path);
    }

    await resetCustom('/alpha/view');
    await select.selectOption('');
    assert.equal(await input.isVisible(), false);
    assert.equal(await primary.isEnabled(), true, 'follow-default stays distinct from an empty Custom path');
    const before = posts().length;
    const answered = rig.page.waitForResponse((response) =>
      response.url().endsWith('/api/v1/setup/home-dashboard') && response.request().method() === 'POST');
    await primary.click();
    await answered;
    const sent = posts().slice(before);
    assert.deepEqual(sent.map((request) => request.path), ['/api/v1/config', '/api/v1/setup/home-dashboard']);
    assert.deepEqual([...new URLSearchParams(sent[0].body)], [['home_dashboard', '']]);
  });
}

function journey(next, overrides = {}) {
  const statuses = overrides.statuses || {};
  return {
    complete: false,
    repair: false,
    next,
    panel: { id: 'sample_panel', name: 'Sample panel' },
    discovery: {},
    home_dashboard: { value: '' },
    entity_filter: {
      relevant: true, enabled: false, counting: false, count: 321,
      level: 'green', confidence: 'estimated', tier: 'capable',
    },
    steps: STAGES.map((stage) => ({
      stage,
      status: statuses[stage]?.status || (stage === next ? 'pending' : 'unknown'),
      detail: statuses[stage]?.detail || '',
    })),
    ...overrides,
    statuses: undefined,
  };
}

const WEBVIEW_STEPS = 'https://panel-assistant.io/go/update-webview';

// A panel can continue configuration while the engine warning stays visible.
function webViewJourney(webview = {}) {
  return journey('ha_url', {
    statuses: { renderer: { status: 'unknown', detail: 'webview_too_old' } },
    webview: { found: 107, needed: 110, model: 'Sonoff NSPanel Pro', play: false, steps: WEBVIEW_STEPS, ...webview },
  });
}

function json(body, status = 200) {
  return { status, headers: { 'content-type': 'application/json' }, body: JSON.stringify(body) };
}

function requestBody(request) {
  return new Promise((resolveBody, reject) => {
    let body = '';
    request.setEncoding('utf8');
    request.on('data', (chunk) => { body += chunk; });
    request.on('end', () => resolveBody(body));
    request.on('error', reject);
  });
}

function fixture(translations, locale, withHelper, withStyles) {
  const strings = withHelper ? translations : {};
  const languages = Object.fromEntries(Object.keys(strings).map(key => [key, locale]));
  return `<!doctype html><html lang="${locale}"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">${withStyles ? '<link rel="stylesheet" href="/info.css">' : ''}${i18nBridge({ locale, strings, languages })}</head><body>
    <div class="wiz" id="wiz"><ol class="wiz-dots" id="wiz-dots"></ol><div id="wiz-step" class="wiz-step"></div>
    <p class="wiz-escape"><a href="/configure">escape</a></p></div>
    <script src="/setup.js"></script>
  </body></html>`;
}

async function startHarness({
  initialJourney,
  translations = {},
  locale = 'zh-Hans',
  withHelper = true,
  withStyles = false,
  route,
  dashboards = { queried: true, items: [], default: { explicit: false, path: '' } },
  area = { queried: false, areas: [], device: { found: false }, admin: false, requested: '' },
  discovery = {},
}) {
  const source = await readFile(setupAsset, 'utf8');
  const styles = withStyles ? await readFile(new URL('../../app/src/main/assets/info.css', import.meta.url), 'utf8') : '';
  const state = { current: initialJourney, requests: [] };
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://panel.test');
    let body = '';
    // A page that closes part-way through sending has made no request, and nobody is left to answer.
    try { if (request.method === 'POST') body = await requestBody(request); } catch { return; }
    state.requests.push({ method: request.method, path: url.pathname, search: url.search, body });
    let result;
    if (url.pathname === '/') result = { body: fixture(translations, locale, withHelper, withStyles), headers: { 'content-type': 'text/html; charset=utf-8' } };
    else if (url.pathname === '/setup.js') result = { body: source, headers: { 'content-type': 'application/javascript; charset=utf-8' } };
    else if (url.pathname === '/info.css') result = { body: styles, headers: { 'content-type': 'text/css; charset=utf-8' } };
    else if (url.pathname === '/api/v1/setup') result = json(state.current);
    else if (url.pathname === '/api/v1/config/discovery') result = json(discovery);
    else if (url.pathname === '/api/v1/config/home-dashboards') result = json(dashboards);
    else if (url.pathname === '/api/v1/config/ha-area') result = json(area);
    else if (route) result = await route(url, request, state);
    if (!result) result = json({ ok: true });
    response.writeHead(result.status || 200, result.headers);
    response.end(result.body || '');
  });
  await new Promise((done) => server.listen(0, '127.0.0.1', done));
  return { server, state, url: `http://127.0.0.1:${server.address().port}` };
}

async function openRig(t, options, path = '/', browserType = chromium) {
  const harness = await startHarness(options);
  const browser = await browserType.launch(browserType === chromium ? { executablePath: chrome, headless: true } : { headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(3_000);
  t.after(async () => {
    await browser.close();
    await new Promise((done) => harness.server.close(done));
  });
  await page.goto(harness.url + path, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('#wiz-step .card').waitFor();
  return { ...harness, browser, page };
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup entity progress fits every locale at narrow and large text sizes in ${engine}`, async (t) => {
    for (const locale of ['en', 'cs', 'de', 'es', 'fr', 'it', 'nl', 'pl', 'pt-BR', 'uk', 'zh-Hans']) {
      const catalogue = JSON.parse(await readFile(new URL(`../../app/src/main/assets/i18n/${locale}.json`, import.meta.url), 'utf8'));
      const rig = await openRig(t, {
        initialJourney: journey('render_proof', {
          statuses: { render_proof: { status: 'in_flight' } },
          entity_filter: { relevant: true, enabled: true, learning: { scanned: 2147483647, expected_total: 2000000000 } },
        }),
        locale, withStyles: true,
        translations: Object.fromEntries(Object.entries(catalogue.strings).map(([key, record]) => [key, record.text])),
      }, '/', browserType);
      for (const width of [320, 480, 1280]) {
        await rig.page.setViewportSize({ width, height: 900 });
        for (const fontSize of [16, 32]) {
          await rig.page.evaluate((size) => { document.documentElement.style.fontSize = `${size}px`; }, fontSize);
          assert.equal(await rig.page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true, `${engine} ${locale} ${width}px ${fontSize}px`);
          const bounds = await rig.page.locator('.wiz-milestones progress').boundingBox();
          assert.ok(bounds && bounds.width > 0 && bounds.x >= 0 && bounds.x + bounds.width <= width, `${engine} ${locale} bar fits`);
          assert.ok((await rig.page.locator('.wiz-milestone').first().textContent()).includes(new Intl.NumberFormat(locale).format(2000000000)));
        }
      }
    }
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup entity reading reports an approximate total and clamps its bar in ${engine}`, async (t) => {
    const reading = (learning) => journey('render_proof', {
      statuses: { render_proof: { status: 'in_flight' } },
      entity_filter: { relevant: true, enabled: true, learning },
    });
    const rig = await openRig(t, {
      initialJourney: reading({ scanned: 1234, expected_total: 2000, applied: false }),
      withHelper: false, locale: 'en',
    }, '/', browserType);
    assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(),
      '● Reading your entities — 1,234 of about 2,000');
    const bar = rig.page.locator('.wiz-milestones progress');
    assert.equal(await bar.evaluate((el) => el.position), 1234 / 2000);
    assert.ok(await bar.getAttribute('aria-label'));

    await reloadJourney(rig, reading({ scanned: 2400, expected_total: 2000, applied: false }), '/?lang=en');
    assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(),
      '● Reading your entities — 2,400 of about 2,000');
    assert.equal(await bar.evaluate((el) => el.position), 0.99);

    // The completed count replaces the estimate, including when the catalogue retained older rows.
    await reloadJourney(rig, reading({ scanned: -1, catalog: 2400, expected_total: 2000, applied: false }), '/?lang=en');
    assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), '✓ Entities read (2,400)');
    assert.equal(await bar.count(), 0);

    // Old senders and malformed estimates keep the existing open count.
    for (const expected of [undefined, 0, -1, '2000']) {
      await reloadJourney(rig, reading({ scanned: 1234, expected_total: expected, applied: false }), '/?lang=en');
      assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), '● Reading your entities — 1,234 so far');
      assert.equal(await bar.count(), 0);
    }
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup explains the Home Assistant address for built-in and Companion renderers in ${engine}`, async (t) => {
    for (const renderer of ['builtin', 'companion']) {
      const rig = await openRig(t, {
        initialJourney: journey('ha_url', {
          statuses: renderer === 'companion' ? {
            home_dashboard: { status: 'skipped', detail: 'foreign_renderer' },
            entity_filter: { status: 'skipped', detail: 'foreign_renderer' },
          } : {},
        }),
        withHelper: false,
        locale: 'en',
      }, '/', browserType);
      assert.equal(await rig.page.locator('.card h2').textContent(), 'Where is Home Assistant?');
      assert.equal(await rig.page.locator('.card .wiz-lead').textContent(), 'Panel Assistant uses this address to connect to Home Assistant.');
      assert.equal(await rig.page.locator('#wiz-ha_url').count(), 1);
    }
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  // The panel opens its own Home Assistant login as soon as it has an address, and that login counts as a
  // pending sign-in. The status must say so instead of implying the user already started one.
  run(`Setup sign-in status says the panel is showing its login before a route is chosen in ${engine}`, async (t) => {
    const catalogue = JSON.parse(await readFile(new URL('../../app/src/main/assets/i18n/en.json', import.meta.url), 'utf8'));
    const expected = 'The panel is showing a Home Assistant login. Sign in there, or use this browser.';
    for (const withHelper of [true, false]) {
      const rig = await openRig(t, {
        initialJourney: journey('ha_credentials', { statuses: { ha_credentials: { status: 'in_flight' } } }),
        locale: 'en', withHelper,
        translations: Object.fromEntries(Object.entries(catalogue.strings).map(([key, record]) => [key, record.text])),
      }, '/', browserType);
      assert.equal(await rig.page.locator('#wiz-live').textContent(), expected, `${engine} helper=${withHelper}`);
      assert.equal(rig.state.requests.filter((r) => r.method === 'POST').length, 0, 'no route was chosen');
    }
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup explains where to sign in with a delivered certificate in ${engine}`, async (t) => {
    const initial = journey('ha_credentials');
    const rig = await openRig(t, { initialJourney: initial, withHelper: false, locale: 'en' }, '/', browserType);
    const recommendation = rig.page.getByText('recommended', { exact: true });
    const advice = rig.page.getByText('If this browser can’t verify Home Assistant’s certificate, sign in on the panel.');
    assert.equal(await recommendation.isVisible(), true);
    assert.equal(await advice.count(), 0);

    await reloadJourney(rig, { ...initial, ha_certificate_delivered: true }, '/');
    assert.equal(await recommendation.count(), 0);
    assert.equal(await advice.isVisible(), true);
    assert.equal(await rig.page.getByRole('button', { name: 'Sign in from this browser' }).isVisible(), true);
    assert.equal(rig.state.requests.filter((request) => request.method === 'POST').length, 0);
  });
}

async function reloadJourney(rig, nextJourney, path = '/?lang=zh-Hans') {
  rig.state.current = nextJourney;
  await rig.page.goto(rig.url + path, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await rig.page.locator('#wiz-step .card').waitFor();
}

async function eventually(read, accepted, timeoutMs = 3_000) {
  const deadline = performance.now() + timeoutMs;
  let value;
  do {
    value = await read();
    if (accepted(value)) return value;
    await new Promise((done) => setTimeout(done, 25));
  } while (performance.now() < deadline);
  return value;
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  test(`Setup keeps the saved effective Area and HA assignment distinct in ${engine}`, async (t) => {
    const area = {
      queried: true, admin: true, requested: 'Kitchen',
      device: { found: true, area_name: 'Office' },
      areas: [{ name: 'Office' }, { name: 'Kitchen' }],
    };
    const rig = await openRig(t, {
      initialJourney: journey('entity_filter'), locale: 'en', withHelper: false, withStyles: true, area,
      dashboards: { queried: true, items: [{ group: 'panel', path: '/home', title: 'home' }], default: { explicit: false, path: '' } },
    }, '/#dash', browserType);
    const selection = rig.page.locator('#hd-area select');
    const assertOverride = async (disabled) => {
      await selection.waitFor();
      assert.equal(await selection.inputValue(), 'Kitchen');
      assert.equal(await selection.isDisabled(), disabled);
      assert.match(await rig.page.locator('#hd-area').textContent(), /Local override only — Home Assistant has “Office”/);
      assert.doesNotMatch(await rig.page.locator('#hd-area').textContent(), /this panel will follow whatever is set/);
    };
    await assertOverride(false);
    for (const width of [320, 1280]) {
      await rig.page.setViewportSize({ width, height: 900 });
      // Wait for the resize to settle, then name whatever still reaches past the viewport, so a failure on
      // a runner whose fonts or timing differ says which element is too wide.
      const layout = await eventually(() => rig.page.evaluate(() => ({
        inner: innerWidth,
        scroll: document.documentElement.scrollWidth,
        wide: [...document.querySelectorAll('body *')]
          .filter((node) => node.getBoundingClientRect().right > innerWidth + 0.5)
          .map((node) => `${node.tagName.toLowerCase()}${node.id ? '#' + node.id : ''}${node.className && typeof node.className === 'string' ? '.' + node.className.trim().split(/\s+/).join('.') : ''} right=${Math.round(node.getBoundingClientRect().right)}`)
          .slice(0, 8),
      })), (value) => value.inner === width && value.scroll <= value.inner);
      assert.ok(layout.scroll <= layout.inner, `${engine} ${width}px: page is ${layout.scroll}px wide in a ${layout.inner}px viewport; too wide: ${layout.wide.join(', ') || 'none found'}`);
    }
    await selection.selectOption('Office');
    assert.equal(await rig.page.locator('#hd-area small').first().isVisible(), false);
    await rig.page.evaluate(() => { location.hash = 'optimize'; });
    await rig.page.locator('#ef-verdict').waitFor();
    await rig.page.evaluate(() => { location.hash = 'dash'; });
    await selection.waitFor();
    assert.equal(await selection.inputValue(), 'Office');
    assert.equal(await rig.page.locator('#hd-area small').first().isVisible(), false);
    area.admin = false;
    await rig.page.evaluate(() => { location.hash = 'optimize'; });
    await rig.page.locator('#ef-verdict').waitFor();
    await rig.page.evaluate(() => { location.hash = 'dash'; });
    await assertOverride(true);
    area.admin = true;
    await rig.page.reload();
    await assertOverride(false);
    await rig.page.evaluate(() => { location.hash = 'optimize'; });
    await rig.page.locator('#ef-verdict').waitFor();
    await rig.page.evaluate(() => { location.hash = 'dash'; });
    await assertOverride(false);
    // A saved local value need not still exist in HA's area catalogue.
    area.areas = [{ name: 'Office' }];
    await rig.page.reload();
    await assertOverride(false);
    // Permission changes must not hide the saved effective choice or enable registry edits.
    area.admin = false;
    await rig.page.reload();
    await assertOverride(true);
    await rig.page.locator('button.wiz-primary').click();
    await eventually(() => rig.state.requests.filter(r => r.method === 'POST').length, n => n > 0);
    assert.ok(rig.state.requests.filter(r => r.method === 'POST').every(r => !r.body.includes('ha_area')));
    assert.equal(area.device.area_name, 'Office');
  });

  test(`Setup adopts HA Area without a local override in ${engine}`, async (t) => {
    // The area endpoint returns requested after its existing runtime reconciliation.
    const area = {
      queried: true, admin: false, requested: 'Office',
      device: { found: true, area_name: 'Office' }, areas: [{ name: 'Office' }],
    };
    const rig = await openRig(t, {
      initialJourney: journey('entity_filter'), locale: 'en', withHelper: false, withStyles: true, area,
      dashboards: { queried: true, items: [{ group: 'panel', path: '/home', title: 'home' }], default: { explicit: false, path: '' } },
    }, '/#dash', browserType);
    const selection = rig.page.locator('#hd-area select');
    await selection.waitFor();
    assert.equal(await selection.inputValue(), 'Office');
    assert.equal(await selection.isDisabled(), true);
    assert.doesNotMatch(await rig.page.locator('#hd-area').textContent(), /Local override/);
    // Empty local choice also follows HA, and an administrator may edit it.
    area.requested = '';
    area.admin = true;
    await rig.page.reload();
    await selection.waitFor();
    assert.equal(await selection.inputValue(), 'Office');
    assert.equal(await selection.isDisabled(), false);
    assert.doesNotMatch(await rig.page.locator('#hd-area').textContent(), /Local override/);
  });
}

browserTest('Setup reading progress selects Romanian few and keeps the translated generic form', async (t) => {
  const reading = (scanned) => journey('render_proof', {
    statuses: { render_proof: { status: 'in_flight' } },
    entity_filter: { relevant: true, enabled: true, learning: { scanned, applied: false } },
  });
  const translations = {
    'setup.proof.milestone.reading.few': 'few read so far {count}',
    'setup.proof.milestone.reading.other': 'generic read so far {count}',
  };
  const rig = await openRig(t, { initialJourney: reading(3), translations, locale: 'ro' });
  assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), 'few read so far 3');
  await reloadJourney(rig, reading(22));
  assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), 'generic read so far 22');
});

browserTest('Setup localizes representative cards and stable state tokens with an English identity fallback', async (t) => {
  const translations = {
    'setup.identity.title': '命名此面板',
    'setup.identity.panel_id.label': '面板 ID',
    'setup.action.save_continue': '保存并继续',
    'setup.sign_in.title': '登录 Home Assistant',
    'setup.sign_in.state.in_progress': '登录正在进行中',
    'setup.filter.title': '加载仪表盘前还有一项',
    'setup.filter.red.head': '启用筛选',
    'setup.filter.confidence.measured': '实测',
    'setup.filter.tier.modest': '性能有限的面板',
    'setup.proof.title': '即将完成',
    'setup.proof.milestone.reading.one': '读取了 {count} 个实体',
    'setup.proof.milestone.reading.other': '读取了 {count} 个实体（复数）',
    'setup.done.title': '✓ 此面板已设置',
    'setup.done.status.attested': '仪表盘已由你确认。',
  };
  const rig = await openRig(t, { initialJourney: journey('identity'), translations });

  assert.equal(await rig.page.locator('.card h2').textContent(), '命名此面板');
  assert.equal(await rig.page.locator('label[for], .wiz-fld').first().locator('b').textContent(), '面板 ID');
  assert.equal(await rig.page.locator('button.wiz-primary').textContent(), '保存并继续');

  await reloadJourney(rig, journey('ha_credentials', {
    statuses: { ha_credentials: { status: 'in_flight' } },
  }));
  assert.equal(await rig.page.locator('.card h2').textContent(), '登录 Home Assistant');
  assert.equal(await rig.page.locator('#wiz-live').textContent(), '登录正在进行中');

  await reloadJourney(rig, journey('entity_filter', {
    entity_filter: {
      relevant: true, enabled: false, counting: false, count: 321,
      level: 'red', confidence: 'measured', tier: 'modest', tier_label: 'Chip tier <span>&"exact"',
    },
  }));
  assert.equal(await rig.page.locator('.card h2').textContent(), '加载仪表盘前还有一项');
  assert.equal(await rig.page.locator('#ef-head').textContent(), '启用筛选');
  assert.equal(await rig.page.locator('#ef-tag').textContent(), '实测');
  assert.equal(await rig.page.locator('#ef-panel').textContent(), 'Chip tier <span>&"exact"');
  assert.equal(await rig.page.locator('#ef-panel span').count(), 0);
  await rig.page.waitForFunction(() => document.querySelector('#ef-count')?.textContent === '321');
  assert.equal(await rig.page.locator('#ef-count').textContent(), '321');

  await reloadJourney(rig, journey('entity_filter', {
    entity_filter: {
      relevant: true, enabled: false, counting: false, count: 321,
      level: 'red', confidence: 'measured', tier: 'modest',
    },
  }));
  assert.equal(await rig.page.locator('#ef-panel').textContent(), '性能有限的面板');

  await reloadJourney(rig, journey('render_proof', {
    statuses: { render_proof: { status: 'in_flight' } },
    entity_filter: { relevant: true, enabled: true, learning: { scanned: 1, applied: false } },
  }));
  assert.equal(await rig.page.locator('.card h2').textContent(), '即将完成');
  // CLDR correctly classifies both 1 and 2 as `other` for zh-Hans.
  assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), '读取了 1 个实体（复数）');

  await reloadJourney(rig, journey('render_proof', {
    statuses: { render_proof: { status: 'in_flight' } },
    entity_filter: { relevant: true, enabled: true, learning: { scanned: 2, applied: false } },
  }));
  assert.equal(await rig.page.locator('.wiz-milestone').first().textContent(), '读取了 2 个实体（复数）');

  await reloadJourney(rig, journey('render_proof', {
    complete: true,
    statuses: {
      render_proof: { status: 'satisfied', detail: 'user_attested' },
    },
    entity_filter: { relevant: true, enabled: false },
  }));
  assert.equal(await rig.page.locator('.card h2').textContent(), '✓ 此面板已设置');
  assert.equal(await rig.page.locator('#wiz-live').textContent(), '仪表盘已由你确认。');

  const fallback = await openRig(t, { initialJourney: journey('identity'), withHelper: false, locale: 'en' });
  assert.equal(await fallback.page.locator('.card h2').textContent(), 'Name this panel');
  assert.equal(await fallback.page.locator('button.wiz-primary').textContent(), 'Save and continue');
});

browserTest('Setup renders translated markup as text and keeps address, dashboard, area and path evidence byte-exact', async (t) => {
  const triedUrl = 'http://<panel>&"raw":8123';
  const dashboardTitle = '厨房 <主屏>& "早晨"';
  const dashboardPath = '/wall-tablet/example?mode=a&b=2#lights';
  const areaName = '厨房 <东>&西';
  const injection = '<img src=x onerror="window.__injected=1">\u2028\u2029';
  const translations = {
    'setup.ha_url.title': injection,
    'setup.ha_url.handover.attempted': '尝试的地址：{url}',
    'setup.dashboard.title': '为此面板选择仪表盘',
    'setup.area.label': '选择 HA 区域',
    'setup.dashboard.group.ha': 'Home Assistant 仪表盘',
    'setup.dashboard.action.use': '使用此仪表盘',
  };
  const rig = await openRig(t, {
    initialJourney: journey('ha_url', { handover: { url: triedUrl, reason: 'timeout' } }),
    translations,
    dashboards: {
      queried: true,
      items: [{ group: 'panel', title: dashboardTitle, path: dashboardPath }],
      default: { explicit: true, path: dashboardPath },
    },
    area: {
      queried: true,
      areas: [{ name: areaName }],
      device: { found: false }, admin: true, requested: areaName,
    },
  }, '/?lang=zh-Hans');

  assert.equal(await rig.page.locator('.card h2').textContent(), injection);
  assert.equal(await rig.page.locator('#wiz-step img').count(), 0);
  assert.equal(await rig.page.evaluate(() => window.__injected), undefined);
  const failure = rig.page.locator('#wiz-step .notice');
  assert.equal(await failure.getAttribute('data-severity'), 'warning');
  assert.ok((await failure.locator('.notice-detail').textContent()).startsWith(`尝试的地址：${triedUrl} `), 'the address stays inert text');

  await reloadJourney(rig, journey('home_dashboard', {
    home_dashboard: { value: dashboardPath },
  }));
  await rig.page.locator('#wiz-home_dashboard').waitFor();
  assert.equal(await rig.page.locator('.card h2').textContent(), '为此面板选择仪表盘');
  assert.equal(await rig.page.locator('#wiz-home_dashboard option').filter({ hasText: dashboardTitle }).textContent(), dashboardTitle);
  assert.equal(await rig.page.locator('#wiz-home_dashboard').inputValue(), dashboardPath);
  assert.equal(await rig.page.locator('#wiz-ha_area option').filter({ hasText: areaName }).textContent(), areaName);
  assert.equal(await rig.page.locator('#wiz-ha_area').inputValue(), areaName);
  assert.equal(await rig.page.locator('#wiz-step img').count(), 0);
});

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`An account with no default dashboard starts on Home Assistant's Overview, by name, ready to save in ${engine}`, async (t) => {
    // What the panel reads from a fresh Home Assistant: get_panels titles are translation keys, and the
    // built-in Overview is the `home` panel. No user or system default_panel is set.
    const rig = await openRig(t, {
      initialJourney: journey('home_dashboard'),
      locale: 'en',
      dashboards: {
        queried: true,
        items: [
          { group: 'panel', path: '/home', title: 'home', icon: 'mdi:home' },
          { group: 'panel', path: '/light', title: 'light', icon: '' },
          { group: 'dashboard', path: '/map', title: 'Map', icon: 'mdi:map' },
        ],
        default: { explicit: false, path: '' },
      },
    }, '/', browserType);
    const select = rig.page.locator('#wiz-home_dashboard');
    await select.waitFor();
    assert.equal(await select.inputValue(), '/home');
    assert.equal(await select.locator('option:checked').textContent(), 'Overview');
    assert.equal(await select.locator('option[value="/light"]').textContent(), 'Lights');
    const optionTexts = await select.locator('option').allTextContents();
    assert.ok(!optionTexts.some((text) => text.startsWith('Auto')), `no option says Auto: ${optionTexts.join(' | ')}`);
    assert.equal(await rig.page.locator('#hd-host .wiz-consequence').count(), 0, 'no "pick a dashboard" nudge over a made choice');
    const button = rig.page.locator('button.wiz-primary');
    assert.equal(await button.isDisabled(), false);
    await button.click();
    await eventually(
      () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
      (count) => count >= 2,
    );
    const posts = rig.state.requests.filter((request) => request.method === 'POST');
    assert.equal(posts[0].path, '/api/v1/config');
    assert.equal(new URLSearchParams(posts[0].body).get('home_dashboard'), '/home');
  });

  run(`A panel already told to follow the account's default keeps that answer on a revisit, across a retried list, in ${engine}`, async (t) => {
    // The first list read fails, as it can right after sign-in; "Try again" repaints the step.
    let reads = 0;
    const rig = await openRig(t, {
      initialJourney: journey('home_dashboard', { home_dashboard: { value: '', answered: true } }),
      locale: 'en',
      dashboards: {
        toJSON: () => (reads++ === 0
          ? { queried: false, items: [], default: { explicit: false, path: '' } }
          : { queried: true, items: [{ group: 'panel', path: '/home', title: 'home', icon: 'mdi:home' }], default: { explicit: false, path: '' } }),
      },
    }, '/', browserType);
    const select = rig.page.locator('#wiz-home_dashboard');
    await select.waitFor();
    await rig.page.locator('#hd-host a', { hasText: 'Try again' }).click();
    await select.locator('option[value="/home"]').waitFor({ state: 'attached' });
    assert.equal(await select.inputValue(), '');
    assert.equal(await select.locator('option:checked').textContent(), 'Follow the account’s default');
    assert.equal(await rig.page.locator('button.wiz-primary').isDisabled(), false);
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Visiting the dashboard step twice in one page load keeps and saves a follow-default answer in ${engine}`, async (t) => {
    const rig = await openRig(t, {
      initialJourney: journey('entity_filter', {
        home_dashboard: { value: '', answered: true },
        statuses: { home_dashboard: { status: 'satisfied' } },
      }),
      locale: 'en',
      dashboards: {
        queried: true,
        items: [{ group: 'panel', path: '/home', title: 'home', icon: 'mdi:home' }],
        default: { explicit: false, path: '' },
      },
    }, '/#dash', browserType);
    const select = rig.page.locator('#wiz-home_dashboard');
    await select.locator('option[value="/home"]').waitFor({ state: 'attached' });
    assert.equal(await select.inputValue(), '');
    await rig.page.evaluate(() => { location.hash = '#optimize'; });
    await select.waitFor({ state: 'detached' });
    await rig.page.evaluate(() => { location.hash = '#dash'; });
    await select.locator('option[value="/home"]').waitFor({ state: 'attached' });
    assert.equal(await select.inputValue(), '');
    assert.equal(await select.locator('option:checked').textContent(), 'Follow the account’s default');
    await rig.page.locator('button.wiz-primary').click();
    await eventually(
      () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
      (count) => count >= 1,
    );
    const posted = rig.state.requests.find((request) => request.method === 'POST' && request.path === '/api/v1/config');
    assert.equal(new URLSearchParams(posted.body).get('home_dashboard'), '');
  });
}

browserTest('a new setup without a handover answers the filter on before releasing first render', async (t) => {
  const rig = await openRig(t, {
    initialJourney: journey('home_dashboard', {
      home_dashboard: { value: '/dashboard-wall' },
    }),
    locale: 'en',
    dashboards: { queried: true, items: [{ group: 'panel', title: 'Wall', path: '/dashboard-wall' }], default: { explicit: true, path: '/dashboard-wall' } },
  });
  await rig.page.locator('#wiz-home_dashboard').waitFor();
  await rig.page.locator('button.wiz-primary').click();
  await eventually(
    () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
    (count) => count >= 4,
  );
  const posts = rig.state.requests.filter((request) => request.method === 'POST');
  assert.deepEqual(posts.map((request) => request.path), [
    '/api/v1/config', '/api/v1/setup/home-dashboard',
    '/api/v1/config', '/api/v1/setup/entity-filter',
  ]);
  assert.equal(new URLSearchParams(posts[2].body).get('dashboard_entity_learning'), 'true');
  assert.equal(posts[2].body.includes('ha_token'), false);
});

browserTest('a repair after a completed setup leaves an unanswered filter to the user', async (t) => {
  const dashboards = { queried: true, items: [{ group: 'panel', title: 'Wall', path: '/dashboard-wall' }], default: { explicit: true, path: '/dashboard-wall' } };
  const rig = await openRig(t, {
    initialJourney: journey('home_dashboard', { repair: true, home_dashboard: { value: '/dashboard-wall' } }),
    locale: 'en',
    dashboards,
  });
  await rig.page.locator('#wiz-home_dashboard').waitFor();
  await rig.page.locator('button.wiz-primary').click();
  await eventually(
    () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
    (count) => count >= 2,
  );
  await new Promise((resolve) => setTimeout(resolve, 300));
  const posts = rig.state.requests.filter((request) => request.method === 'POST');
  assert.deepEqual(posts.map((request) => request.path), ['/api/v1/config', '/api/v1/setup/home-dashboard']);
  assert.equal(new URLSearchParams(posts[0].body).has('dashboard_entity_learning'), false);
  await reloadJourney(rig, journey('entity_filter', { repair: true }), '/');
  assert.equal(await rig.page.locator('button.wiz-primary').isVisible(), true);
  assert.equal(await rig.page.locator('#ef-decline').isVisible(), true);
  assert.equal(rig.state.requests.filter((request) => request.method === 'POST').length, 2, 'nothing chosen for the user');
});

browserTest('declining a previously enabled filter disables it before the answer', async (t) => {
  const rig = await openRig(t, {
    initialJourney: journey('entity_filter', {
      entity_filter: { relevant: true, enabled: true, counting: false, count: 321, level: 'green', confidence: 'measured', tier: 'capable' },
    }),
    locale: 'en',
  });
  await rig.page.locator('#ef-decline').click();
  await eventually(
    () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
    (count) => count >= 2,
  );
  const posts = rig.state.requests.filter((request) => request.method === 'POST');
  assert.deepEqual(posts.map((request) => request.path), ['/api/v1/config', '/api/v1/setup/entity-filter']);
  assert.equal(new URLSearchParams(posts[0].body).get('dashboard_entity_learning'), 'false');
});

browserTest('revisiting the dashboard step does not undo an answered filter choice', async (t) => {
  const rig = await openRig(t, {
    initialJourney: journey('home_dashboard', {
      home_dashboard: { value: '/dashboard-wall' },
      statuses: { entity_filter: { status: 'satisfied' } },
      entity_filter: { relevant: true, answered: true, enabled: false },
    }),
    locale: 'en',
    dashboards: { queried: true, items: [{ group: 'panel', title: 'Wall', path: '/dashboard-wall' }], default: { explicit: true, path: '/dashboard-wall' } },
  });
  await rig.page.locator('#wiz-home_dashboard').waitFor();
  await rig.page.locator('button.wiz-primary').click();
  await eventually(
    () => Promise.resolve(rig.state.requests.filter((request) => request.method === 'POST').length),
    (count) => count >= 2,
  );
  const posts = rig.state.requests.filter((request) => request.method === 'POST');
  assert.deepEqual(posts.map((request) => request.path), ['/api/v1/config', '/api/v1/setup/home-dashboard']);
});

browserTest('Setup keeps Czech and Brazilian Portuguese on its completion links', async (t) => {
  for (const locale of ['cs', 'pt-BR']) {
    const rig = await openRig(t, {
      locale,
      initialJourney: journey('render_proof', {
        complete: true,
        statuses: { render_proof: { status: 'satisfied', detail: 'builtin_frontend_connected' } },
        entity_filter: { relevant: true, enabled: true },
      }),
    }, `/?lang=${locale}`);
    const hrefs = await rig.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href')));
    assert.deepEqual(hrefs, [`configure?lang=${locale}`, `./?lang=${locale}`, `install?lang=${locale}`]);
  }
});

browserTest('Setup preserves the active locale on every JavaScript-authored cross-page link', async (t) => {
  const completeJourney = journey('render_proof', {
    complete: true,
    statuses: { render_proof: { status: 'satisfied', detail: 'builtin_frontend_connected' } },
    entity_filter: { relevant: true, enabled: true },
  });
  const rig = await openRig(t, {
    initialJourney: journey('render_proof', {
      statuses: { render_proof: { status: 'in_flight' } },
    }),
  }, '/?lang=zh-Hans');

  assert.equal(await rig.page.locator('#wiz-step a').getAttribute('href'), './?lang=zh-Hans');

  await reloadJourney(rig, journey('render_proof', {
    statuses: { render_proof: { status: 'blocked' } },
  }));
  assert.equal(await rig.page.locator('#wiz-step a').getAttribute('href'), './?lang=zh-Hans');

  await reloadJourney(rig, completeJourney);
  const hrefs = await rig.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href')));
  assert.deepEqual(hrefs, [
    'configure?lang=zh-Hans',
    './?lang=zh-Hans',
    'install?lang=zh-Hans',
  ]);

  const haLanguage = await openRig(t, {
    initialJourney: completeJourney,
    locale: 'de',
  }, '/?ha_lang=de-DE');
  assert.deepEqual(
    await haLanguage.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href'))),
    ['configure?lang=de', './?lang=de', 'install?lang=de'],
  );

  const explicitEnglish = await openRig(t, {
    initialJourney: completeJourney,
    // The request-localized catalogue is canonical: explicit `lang=en` wins over the HA fallback.
    locale: 'en',
  }, '/?lang=en&ha_lang=de');
  assert.deepEqual(
    await explicitEnglish.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href'))),
    ['configure?lang=en', './?lang=en', 'install?lang=en'],
  );

  const unsupportedOverride = await openRig(t, {
    initialJourney: completeJourney,
    locale: 'de',
  }, '/?lang=nl-NL&ha_lang=de');
  assert.deepEqual(
    await unsupportedOverride.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href'))),
    ['configure?lang=de', './?lang=de', 'install?lang=de'],
  );

  const pseudoLocale = await openRig(t, {
    initialJourney: completeJourney,
    locale: 'en-XA',
  }, '/?lang=en-XA');
  assert.deepEqual(
    await pseudoLocale.page.locator('#wiz-step a').evaluateAll((links) => links.map((link) => link.getAttribute('href'))),
    ['configure?lang=en-XA', './?lang=en-XA', 'install?lang=en-XA'],
  );
});

browserTest('Setup binds its effective locale and closed return surface to browser sign-in', async (t) => {
  async function submitted(path, locale) {
    const rig = await openRig(t, {
      initialJourney: journey('ha_credentials'),
      locale,
      route(url, request) {
        if (url.pathname === '/api/v1/ha/oauth/start' && request.method === 'POST') {
          return json({ authorization_url: 'about:blank' });
        }
      },
    }, path);
    await rig.page.getByRole('button', { name: 'Sign in from this browser' }).click();
    return eventually(
      () => Promise.resolve(rig.state.requests.find((entry) => entry.path === '/api/v1/ha/oauth/start')),
      Boolean,
    );
  }

  const chinese = new URLSearchParams((await submitted('/?lang=zh-CN', 'zh-Hans')).body);
  assert.equal(chinese.get('ui_locale'), 'zh-Hans');
  assert.equal(chinese.get('return_surface'), 'setup');
  assert.equal(chinese.get('preserve_explicit_english'), '0');

  const explicitEnglish = new URLSearchParams((await submitted('/?lang=en', 'en')).body);
  assert.equal(explicitEnglish.get('ui_locale'), 'en');
  assert.equal(explicitEnglish.get('return_surface'), 'setup');
  assert.equal(explicitEnglish.get('preserve_explicit_english'), '1');
});

browserTest('Setup distinguishes a saved apply-pending 202 from a refused save', async (t) => {
  const translations = {
    'setup.ha_url.title': 'HA 地址',
    'setup.sign_in.title': 'HA 登录',
  };
  const accepted = await openRig(t, {
    initialJourney: journey('ha_url'),
    translations,
    discovery: { ha_url: 'http://homeassistant.local:8123' },
    route(url, request, state) {
      if (url.pathname === '/api/v1/config' && request.method === 'POST') {
        state.current = journey('ha_credentials');
        return json({ ok: true, status: 'saved-apply-pending' }, 202);
      }
    },
  });
  await accepted.page.locator('#wiz-ha_url').fill('http://homeassistant.local:8123');
  await accepted.page.locator('button.wiz-primary').click();
  assert.equal(await eventually(
    () => accepted.page.locator('.card h2').textContent(),
    (value) => value === 'HA 登录',
  ), 'HA 登录');
  assert.equal(await accepted.page.locator('#wiz-err').count(), 1);
  assert.equal(await accepted.page.locator('#wiz-err').textContent(), '');

  const refused = await openRig(t, {
    initialJourney: journey('ha_url'),
    translations,
    discovery: { ha_url: 'http://homeassistant.local:8123' },
    route(url, request) {
      if (url.pathname === '/api/v1/config' && request.method === 'POST') {
        return json({ ok: false, error: 'rest_api_off', message: 'SERVER ENGLISH MUST NOT LEAK' }, 403);
      }
    },
  });
  await refused.page.locator('#wiz-ha_url').fill('http://homeassistant.local:8123');
  await refused.page.locator('button.wiz-primary').click();
  assert.equal(await eventually(
    () => refused.page.locator('#wiz-err').textContent(),
    (value) => value.length > 0,
  ), "Panel Assistant manages this panel, so this page can’t change its setup. Carry on from Panel Assistant in the Home Assistant sidebar, or on the panel’s own screen.");
  assert.doesNotMatch(await refused.page.locator('#wiz-step').textContent(), /SERVER ENGLISH MUST NOT LEAK/);
  assert.equal(await refused.page.locator('.card h2').textContent(), 'HA 地址');

});

browserTest('Setup names what a refused step or a failed first read means', async (t) => {
  const answers = [
    [json({ status: 'operation-busy', message: 'raw' }, 409), 'busy with another job'],
    [json({ status: 'configuration-stale', message: 'raw' }, 409), 'settings changed while'],
    [{ status: 400, headers: { 'content-type': 'text/plain' }, body: 'ha_url: bad address\n' }, 'Correct it and try again. Details: ha_url: bad address'],
    [{ status: 500, headers: { 'content-type': 'text/plain' }, body: 'configuration commit failed\n' }, 'could not finish this step'],
  ];
  const rig = await openRig(t, {
    initialJourney: journey('ha_url'),
    route(url, request) {
      if (url.pathname === '/api/v1/config' && request.method === 'POST') return answers[0][0];
    },
  });
  await rig.page.locator('#wiz-ha_url').fill('http://homeassistant.local:8123');
  while (answers.length) {
    await rig.page.locator('button.wiz-primary').click();
    await rig.page.locator('#wiz-err').getByText(answers[0][1]).waitFor();
    answers.shift();
  }

  for (const [body, text] of [[{ error: 'rest_api_off' }, 'Panel Assistant manages this panel'], [{ error: 'other' }, 'can’t load setup']]) {
    await rig.page.route('**/api/v1/setup', (route) => route.fulfill(json(body, 403)));
    await rig.page.reload({ waitUntil: 'domcontentloaded' });
    await rig.page.locator('#wiz-step').getByText(text).waitFor();
    await rig.page.unroute('**/api/v1/setup');
  }
});

browserTest('The finished Server step opens the saved Home Assistant address and saving a finished step returns to the journey', async (t) => {
  const saved = 'http://ha.example:8123';
  const rig = await openRig(t, {
    initialJourney: journey('home_dashboard', { statuses: { ha_url: { status: 'satisfied', detail: saved } } }),
    discovery: { ha_url: 'http://other.example:8123' },
    route(url, request) {
      if (url.pathname === '/api/v1/config' && request.method === 'POST') return json({ ok: true });
    },
  }, '/#server');
  assert.equal(await rig.page.locator('#wiz-ha_url').inputValue(), saved);
  assert.doesNotMatch(await rig.page.locator('#wiz-step').textContent(), /other\.example/);
  await rig.page.locator('button.wiz-primary').click();
  await rig.page.locator('#hd-host').waitFor();
  assert.equal(await rig.page.evaluate(() => location.hash), '');

  // The same for a revisit to the finished Name step, which would otherwise stay locked after its save.
  await rig.page.evaluate(() => { location.hash = 'name'; });
  await rig.page.locator('#wiz-panel_id').waitFor();
  await rig.page.locator('button.wiz-primary').click();
  await rig.page.locator('#hd-host').waitFor();
});

browserTest('Setup maps discovery codes to translated messages without translating the discovered value', async (t) => {
  const discoveredUrl = 'http://[fe80::1234]:8123/path?<>&';
  const translations = {
    'setup.ha_url.title': 'HA 地址',
    'setup.discovery.found': '网络中找到：{value}',
    'setup.discovery.unavailable.generic': '未收到任何发现响应。',
  };
  const rig = await openRig(t, {
    initialJourney: journey('ha_url', {
      discovery: {
        outcome: 'unavailable', reason: 'no_responses_at_all',
        explanation: 'SERVER ENGLISH MUST NOT LEAK',
      },
    }),
    translations,
    discovery: {},
  });
  assert.equal(await rig.page.locator('.card h2').textContent(), 'HA 地址');
  const note = rig.page.locator('#wiz-step .notice[data-severity="note"]');
  assert.equal(await note.locator('.notice-text').textContent(), '未收到任何发现响应。');
  assert.doesNotMatch(await rig.page.locator('#wiz-step').textContent(), /SERVER ENGLISH MUST NOT LEAK/);

  // The fixture's read-only discovery payload remains an opaque URL. A separate rig avoids conflating
  // that payload with the journey's finite discovery reason code.
  const found = await openRig(t, {
    initialJourney: journey('ha_url'), translations,
    discovery: { ha_url: discoveredUrl },
  });
  await found.page.getByText(`网络中找到：${discoveredUrl}`, { exact: true }).waitFor();
  assert.equal(await found.page.locator('#wiz-ha_url').inputValue(), discoveredUrl);
});

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup keeps an old engine advisory while configuration finishes in ${engine}`, async (t) => {
    const rig = await openRig(t, {
      initialJourney: webViewJourney(),
      translations: { 'setup.webview.title': '浏览器引擎需要更新' },
    }, '/', browserType);
    await rig.page.locator('#wiz-ha_url').waitFor();
    assert.match(await rig.page.locator('#wiz-step').textContent(), /浏览器引擎需要更新/);
    assert.match(await rig.page.locator('#wiz-step').textContent(), /Chromium 107/);
    const warning = rig.page.locator('#wiz-step .notice[data-severity="warning"]');
    const steps = warning.locator('a');
    assert.equal(await steps.count(), 1);
    assert.equal(await steps.getAttribute('href'), WEBVIEW_STEPS);
    assert.equal(await steps.getAttribute('target'), '_blank');
    assert.equal(await steps.textContent(), 'Update steps for Sonoff NSPanel Pro');
    assert.match(await warning.textContent(), /Keep this page open/);
    assert.doesNotMatch(await warning.textContent(), /Google Play/);
    // The warning names the component the guide, Home Assistant and the :8888 banner call WebView.
    assert.match(await warning.innerText(), /browser engine \(Android System WebView\) has Chromium 107/);
    rig.state.current = { ...webViewJourney(), complete: true, next: null };
    const heading = 'Configure the panel';
    assert.equal(await eventually(() => rig.page.locator('.card h2').textContent(), (text) => text === heading, 8_000), heading);
    const text = await rig.page.locator('#wiz-step').textContent();
    assert.match(text, /浏览器引擎需要更新/);
    assert.doesNotMatch(text, /Home Assistant is rendering|Dashboard confirmed by you/);
    assert.equal(await rig.page.locator('a[href="/configure"]').count() > 0, true);
    assert.equal(await warning.locator(`a[href="${WEBVIEW_STEPS}"]`).count(), 1);
    // The finished screen has no Home Assistant address left to carry on to.
    assert.doesNotMatch(await warning.textContent(), /Keep this page open/);
  });

  run(`Setup's engine warning shows the Play hint only for a Play-managed engine and no link without steps in ${engine}`, async (t) => {
    const play = await openRig(t, { initialJourney: webViewJourney({ play: true, model: '' }) }, '/', browserType);
    await play.page.locator('#wiz-ha_url').waitFor();
    const playWarning = play.page.locator('#wiz-step .notice[data-severity="warning"]');
    assert.match(await playWarning.textContent(), /through Google Play: on the panel, open the Play Store/);
    assert.equal(await playWarning.locator('a').textContent(), 'WebView update steps');

    const bare = await openRig(t, { initialJourney: webViewJourney({ steps: '' }) }, '/', browserType);
    await bare.page.locator('#wiz-ha_url').waitFor();
    const bareWarning = bare.page.locator('#wiz-step .notice[data-severity="warning"]');
    assert.match(await bareWarning.textContent(), /Chromium 107/);
    assert.equal(await bareWarning.locator('a').count(), 0);
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  run(`Setup walks five steps and never asks about a broker in ${engine}`, async (t) => {
    const rig = await openRig(t, {
      initialJourney: journey('identity'),
      withHelper: false,
      locale: 'en',
    }, '/', browserType);
    assert.deepEqual(await rig.page.locator('#wiz-dots li').allTextContents(),
      ['Name', 'Server', 'Sign-in', 'Dashboard', 'Optimise']);
    assert.doesNotMatch(await rig.page.locator('#wiz-step').textContent(), /MQTT|broker/i);
  });

}


for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  const run = existsSync(browserType === chromium ? chrome : browserType.executablePath()) ? test : test.skip;
  const completed = () => journey('render_proof', {
    complete: true,
    home_dashboard: { value: '/home', answered: true },
    entity_filter: { relevant: true, answered: true, enabled: false, count: 321, level: 'green', confidence: 'estimated', tier: 'capable' },
    statuses: { home_dashboard: { status: 'satisfied' }, render_proof: { status: 'satisfied' } },
  });
  const revisit = {
    locale: 'en',
    dashboards: { queried: true, items: [
      { group: 'panel', path: '/home', title: 'home' },
      { group: 'dashboard', path: '/wall', title: 'Wall' },
    ], default: { explicit: false, path: '' } },
    area: { queried: true, areas: [{ name: 'Kitchen' }, { name: 'Office' }], device: { found: true, area_name: 'Kitchen' }, admin: true },
  };
  for (const edit of ['dashboard', 'area', 'offline', 'incomplete']) {
    run(`A dashboard revisit continues after a ${edit} save in ${engine}`, async (t) => {
      const current = completed();
      if (edit === 'incomplete') { current.complete = false; current.next = 'entity_filter'; }
      const rig = await openRig(t, { ...revisit, initialJourney: current }, '/#dash', browserType);
      let failedReads = 0;
      if (edit === 'offline') await rig.page.route('**/api/v1/setup', (route) => {
        failedReads += 1;
        return route.abort('failed');
      });
      await rig.page.locator('#wiz-home_dashboard option[value="/wall"]').waitFor({ state: 'attached' });
      await rig.page.locator('#wiz-ha_area').waitFor();
      if (edit === 'dashboard') await rig.page.locator('#wiz-home_dashboard').selectOption('/wall');
      else if (edit === 'area') await rig.page.locator('#wiz-ha_area').selectOption('Office');
      await rig.page.locator('button.wiz-primary').click();
      if (edit === 'incomplete') await rig.page.locator('#ef-decline').waitFor();
      else await rig.page.getByRole('link', { name: 'Configure the panel', exact: true }).waitFor();
      if (edit === 'offline') assert.ok(await eventually(() => Promise.resolve(failedReads), (count) => count > 0) > 0);
      assert.doesNotMatch(await rig.page.locator('#wiz-step').textContent(), /Saving/);
      assert.equal(await rig.page.locator('#wiz-home_dashboard').count(), 0);
      assert.equal(await rig.page.evaluate(() => location.hash), '');
      const posts = rig.state.requests.filter((r) => r.method === 'POST');
      assert.deepEqual(posts.map((r) => r.path), ['/api/v1/config', '/api/v1/setup/home-dashboard']);
      const fields = new URLSearchParams(posts[0].body);
      assert.equal(fields.get('home_dashboard'), edit === 'dashboard' ? '/wall' : '/home');
      assert.equal(fields.get('ha_area'), edit === 'area' ? 'Office' : null);
      assert.equal(rig.state.current.next, edit === 'incomplete' ? 'entity_filter' : 'render_proof');
    });
  }

  run(`A dashboard revisit preserves edits through refresh, retry and refusal in ${engine}`, async (t) => {
    let releaseSettings;
    const settingsHeld = new Promise((done) => { releaseSettings = done; });
    let releaseAnswer;
    const answerHeld = new Promise((done) => { releaseAnswer = done; });
    let answers = 0;
    let settings = 0;
    const rig = await openRig(t, {
      ...revisit, initialJourney: completed(),
      async route(url, request) {
        if (request.method !== 'POST') return;
        if (url.pathname === '/api/v1/config') {
          settings += 1;
          if (settings === 1) { await settingsHeld; return json({ ok: false, error: 'Settings refused' }, 409); }
          return json({ ok: true });
        }
        if (url.pathname === '/api/v1/setup/home-dashboard') {
          answers += 1;
          if (answers === 1) return json({ ok: false, error: 'Choose again' }, 409);
          await answerHeld;
          return json({ ok: true });
        }
      },
    }, '/#dash', browserType);
    await rig.page.locator('#wiz-home_dashboard option[value="/wall"]').waitFor({ state: 'attached' });
    await rig.page.locator('#wiz-home_dashboard').selectOption('/wall');
    await rig.page.locator('#wiz-ha_area').selectOption('Office');
    async function sameJourneyRefresh() {
      const before = rig.state.requests.filter((r) => r.path === '/api/v1/setup').length;
      await rig.page.evaluate(() => {
        const channel = new BroadcastChannel('ha-paneld-ha-oauth');
        channel.postMessage({}); channel.close();
      });
      assert.ok(await eventually(() => Promise.resolve(rig.state.requests.filter((r) => r.path === '/api/v1/setup').length), (count) => count > before) > before);
      assert.equal(await rig.page.locator('#wiz-home_dashboard').inputValue(), '/wall');
      assert.equal(await rig.page.locator('#wiz-ha_area').inputValue(), 'Office');
    }
    await sameJourneyRefresh();
    // A real fetch failure exercises setup's delayed retry through the production transport.
    let attempts = 0;
    await rig.page.route('**/api/v1/config', async (route) => {
      attempts += 1;
      if (attempts === 1) await route.abort('failed');
      else await route.continue();
    });
    const save = rig.page.locator('button.wiz-primary');
    await save.click();
    assert.equal(await save.isDisabled(), true);
    await sameJourneyRefresh();
    assert.equal(await save.isDisabled(), true);
    assert.equal(await eventually(() => Promise.resolve(attempts), (count) => count === 2), 2);
    assert.equal(await save.isDisabled(), true);
    releaseSettings();
    await rig.page.getByText('The panel did not accept this step. Reload this page and try again. Details: Settings refused', { exact: true }).waitFor();
    assert.equal(await rig.page.evaluate(() => location.hash), '#dash');
    assert.equal(await save.isDisabled(), false);
    assert.equal(answers, 0, 'a refused setting must not record an answer');
    assert.equal(await rig.page.locator('#wiz-home_dashboard').inputValue(), '/wall');
    assert.equal(await rig.page.locator('#wiz-ha_area').inputValue(), 'Office');
    await save.click();
    await rig.page.getByText('The panel did not accept this step. Reload this page and try again. Details: Choose again', { exact: true }).waitFor();
    assert.equal(await rig.page.evaluate(() => location.hash), '#dash');
    assert.equal(await save.isDisabled(), false);
    assert.equal(await rig.page.locator('#wiz-home_dashboard').inputValue(), '/wall');
    assert.equal(await rig.page.locator('#wiz-ha_area').inputValue(), 'Office');
    await save.click();
    assert.equal(await eventually(() => Promise.resolve(answers), (count) => count === 2), 2);
    await sameJourneyRefresh();
    assert.equal(await save.isDisabled(), true);
    releaseAnswer();
    await rig.page.getByRole('link', { name: 'Configure the panel', exact: true }).waitFor();
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  test(`The finished wizard says when voice is on and where to turn it off in ${engine}`, async (t) => {
    for (const voice_on of [true, false]) {
      const rig = await openRig(t, {
        initialJourney: journey(null, { complete: true, statuses: { render_proof: { status: 'satisfied' } }, voice_on }),
      }, '/', browserType);
      await rig.page.getByRole('link', { name: 'Configure the panel', exact: true }).waitFor();
      assert.equal(await rig.page.getByText('open Configure → Voice and switch off Voice assistant').count(), voice_on ? 1 : 0);
    }
  });
  test(`Retired entity setup bookmark stays on the completed journey in ${engine}`, async (t) => {
    const rig = await openRig(t, {
      initialJourney: journey(null, {
        complete: true,
        statuses: {
          entity_filter: { status: 'skipped', detail: 'server_managed' },
          render_proof: { status: 'satisfied' },
        },
        entity_filter: { relevant: false, enabled: false },
      }),
    }, '/#optimize', browserType);
    assert.match(await rig.page.locator('#wiz-step').innerText(), /Home Assistant is rendering/);
    assert.equal(await rig.page.getByText('Turn on filtering and load the dashboard').count(), 0);
    assert.equal(rig.state.requests.filter(({method}) => method === 'POST').length, 0);
  });
}

for (const [engine, browserType] of [['Chromium', chromium], ['WebKit', webkit]]) {
  test(`Ordinary foreign-renderer dashboard and filter bookmarks retain their revisit routes in ${engine}`, async (t) => {
    const rig = await openRig(t, {
      initialJourney: journey(null, {
        complete: true,
        statuses: {
          home_dashboard: { status: 'skipped', detail: 'foreign_renderer' },
          entity_filter: { status: 'skipped', detail: 'foreign_renderer' },
          render_proof: { status: 'satisfied' },
        },
        entity_filter: { relevant: false, enabled: false },
      }),
    }, '/#dash', browserType);
    assert.match(await rig.page.locator('#wiz-step').innerText(), /revisiting an earlier step/);
    assert.equal(await rig.page.locator('#hd-host').count(), 1);
    await rig.page.evaluate(() => { location.hash = 'optimize'; });
    await rig.page.locator('#ef-verdict').waitFor();
    assert.match(await rig.page.locator('#wiz-step').innerText(), /revisiting an earlier step/);
    assert.equal(rig.state.requests.filter(({ method }) => method === 'POST').length, 0);
  });
}

for (const [engine, browserType] of [['chromium', chromium], ['webkit', webkit]]) {
  test(`${engine}: a keyboard user on a finished step's link keeps their place while Setup is polled`, async (t) => {
    const counting = (count) => journey('entity_filter', { entity_filter: { relevant: true, enabled: false, counting: true, count, level: 'green', confidence: 'estimated', tier: 'capable' } });
    const rig = await openRig(t, { initialJourney: counting(1), locale: 'en' }, '/', browserType);
    const link = rig.page.locator('#wiz-dots a').nth(1);
    await tabTo(rig.page, link);
    const polls = () => rig.state.requests.filter((request) => request.path === '/api/v1/setup').length;
    const before = polls();
    rig.state.current = counting(2);
    while (polls() < before + 2) await rig.page.waitForTimeout(100);
    await drawn(rig.page);
    await rig.page.keyboard.press('Enter');
    await rig.page.waitForFunction(() => location.hash === '#server');
  });
  test(`${engine}: a keyboard user can press a refused setup step again at once, and choosing Custom leaves them on the menu`, async (t) => {
    let saves = 0;
    const rig = await openRig(t, {
      initialJourney: journey('home_dashboard'), locale: 'en',
      dashboards: { queried: true, items: [{ group: 'dashboard', path: '/wall', title: 'Wall' }], default: { explicit: true, path: '/wall' } },
      route(url, request) {
        if (request.method !== 'POST' || url.pathname !== '/api/v1/config') return undefined;
        saves += 1;
        return json({ ok: false, error: 'Settings refused' }, 409);
      },
    }, '/', browserType);
    const select = rig.page.locator('#wiz-home_dashboard'), save = rig.page.locator('button.wiz-primary');
    await select.locator('option[value="/wall"]').waitFor({ state: 'attached' });
    await tabTo(rig.page, save);
    for (let press = 1; press <= 2; press++) {
      await rig.page.keyboard.press('Enter');
      assert.equal(await eventually(() => Promise.resolve(saves), (count) => count === press), press, `Enter number ${press} saved`);
      await rig.page.getByText(/Settings refused/).waitFor();
      await rig.page.waitForFunction(() => document.activeElement.matches('button.wiz-primary:enabled'));
      await drawn(rig.page);
    }
    await tabTo(rig.page, select);
    await select.selectOption('__custom__');
    const custom = rig.page.locator('#wiz-home_dashboard_custom');
    await custom.waitFor();
    await drawn(rig.page);
    await rig.page.keyboard.press(engine === 'webkit' ? 'Alt+Tab' : 'Tab');
    await rig.page.keyboard.type('/wall/hall');
    assert.equal(await custom.inputValue(), '/wall/hall', 'the path is the next stop after the menu, not a jump out of it');
  });
}

browserTest('The name step shows no made-up entity IDs and says which name Home Assistant builds them from', async (t) => {
  const rig = await openRig(t, { initialJourney: journey('identity'), withHelper: false, locale: 'en' });
  await rig.page.locator('#wiz-panel_id').fill('study');
  assert.doesNotMatch(await rig.page.locator('.card').innerText(), /\b(?:sensor|light|button)\.\w+/);
  const name = rig.page.locator('.wiz-fld', { has: rig.page.locator('#wiz-friendly_name') });
  assert.match(await name.locator('small').textContent(), /entity IDs/);
});

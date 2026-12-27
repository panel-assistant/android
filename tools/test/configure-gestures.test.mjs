// The Configure Gestures card: one Configure row per gesture this panel does differently from All panels,
// with the shared pill, the All panels value and Reset in the row's status line; a "Set for this panel"
// row that adds one at the All panels value; and the gestures that follow All panels behind the card's
// cfg-more button. A catalogue that cannot be read still leaves every override editable.
import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, json, startHarness as startHarnessWith } from './fixtures/browser-harness.mjs';
import { tabTo } from './fixtures/keyboard.mjs';

const HELP_POPOVER = '<div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>';

function fixture(view) {
  const stored = `<script>try{localStorage.setItem('ha-paneld.configure.view.v1',${JSON.stringify(JSON.stringify(view))})}catch(e){}</script>`;
  return () => `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><link rel="stylesheet" href="/info.css">${i18nBridge({ locale: 'en', strings: {} })}</head><body>
    <button id="tab-basic"></button><button id="tab-adv"></button>
    <p id="cfg-msg"></p><p id="cfg-status"></p><div id="cfg-groups"></div>
    <div id="proximity-learning-mount"></div><div id="savebar" hidden><button id="savebtn" onclick="cfgSave()"></button></div>${HELP_POPOVER}
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${stored}<script src="/configure-state.js"></script><script src="/configure-view.js"></script><script src="/configure-help.js"></script><script src="/configure-controls.js"></script><script src="/configure-brightness.js"></script><script src="/configure-auto-sleep.js"></script><script src="/gesture-animation.js"></script><script src="/configure-cards.js"></script><script src="/configure-render.js"></script><script src="/configure.js"></script><script src="/proximity-learning.js"></script>
  </body></html>`;
}

const TRIGGERS = ['edge_top', 'edge_left', 'edge_right', 'two_left', 'two_right', 'two_up', 'two_down', 'two_double_tap',
  'hold_top_left', 'hold_top_right', 'hold_bottom_left', 'hold_bottom_right', 'wave'];
const DEFAULTS = Object.fromEntries(TRIGGERS.map((t) => [t, t === 'edge_top' ? 'reload' : 'none']));
const CATALOGUE = {
  triggers: TRIGGERS,
  defaults: DEFAULTS,
  fleet: { ...DEFAULTS, two_left: 'next_view', two_down: 'script:script.bedtime' },
  proximity: false,
  targets: {
    queried: true,
    dashboards: [{ target: 'lovelace', name: 'Home' }],
    cameras: [{ target: 'camera.front', name: 'Front door' }],
    scripts: [
      { target: 'script.goodnight', name: 'Goodnight' },
      { target: 'script.bedtime', name: 'Bedtime: dim every light and lock the doors' },
    ],
    automations: [{ target: 'automation.morning', name: 'Morning routine' }],
  },
};
const SCHEMA = [
  { key: 'gesture_overrides', label: 'Gestures on this panel', summary: 'Gestures that do something different on this panel.',
    help: "A gesture set here does this panel's own action. Every other gesture does what All panels says in Panel Assistant.",
    group: 'Gestures', type: 'STRING', picker: 'gesture_overrides', tier: 'BASIC', available: true },
];

async function body(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

async function open(t, { launcher = chromium, overrides, catalogue = CATALOGUE, view = { advanced: false }, width = 1280 }) {
  const posts = [];
  const harness = await startHarnessWith(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(SCHEMA);
    if (path === '/api/v1/config') {
      if (request.method === 'POST') {
        const text = await body(request);
        posts.push(text.trim().startsWith('{') ? JSON.parse(text) : Object.fromEntries(new URLSearchParams(text)));
        return json({});
      }
      return json({ settings: { gesture_overrides: JSON.stringify(overrides) }, ha_expose: {}, ha_auth: {},
        gesture_actions: ['back', 'next_view', 'previous_view', 'reload', 'dashboard:', 'wake', 'lock', 'assist',
          'script:', 'automation:', 'area:lights_on', 'event'] });
    }
    if (path === '/api/v1/config/gestures') {
      const now = typeof catalogue === 'function' ? await catalogue() : catalogue;
      return now ? json(now) : json({ error: 'unavailable' }, 503);
    }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/health') return { body: 'ok cfg=test' };
  }, fixture(view));
  const browser = await launcher.launch({ executablePath: launcher === chromium ? chrome : undefined, headless: true });
  const page = await browser.newPage({ viewport: { width, height: 900 } });
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  return { page, posts };
}

const card = (page) => page.locator('[data-config-group="Gestures"]');
// Set for this panel: choosing a gesture shows how it is done and an Add button; only Add writes.
async function addGesture(page, trigger) {
  await card(page).locator('#cfg-gesture_overrides-choose').selectOption(trigger);
  await card(page).locator('#cfg-gesture_overrides-add').click();
}
const lastWritten = (posts) => JSON.parse(posts.at(-1).gesture_overrides);

browserTest('an override is its own Configure row with the This panel pill, the All panels value and Reset', async (t) => {
  const { page, posts } = await open(t, { overrides: { two_down: 'script:script.goodnight' } });
  const row = card(page).locator('#cfg-gesture_overrides-two_down');
  await assert.doesNotReject(row.locator('.gesture-status', { hasText: 'All panels:' }).waitFor());

  // One row per override, built as the Configure row model: label, description, one native menu.
  assert.equal(await card(page).locator('.frow').count(), 2, 'one override row and the Set for this panel row');
  assert.equal(await row.locator('.flabel > span').first().textContent(), 'Two fingers, swipe down');
  assert.equal(await row.locator('small.fsum').textContent(), 'Anywhere on the dashboard.');
  assert.equal(await row.locator('.fctl > select').count(), 1);
  assert.equal(await row.locator('.fctl > select').inputValue(), 'script:script.goodnight');
  assert.equal(await row.locator('.fctl select optgroup[label="Scripts"] option:checked').textContent(), 'Run Goodnight');
  assert.equal(await row.locator('.gesture-status .pill').textContent(), 'This panel');
  assert.equal(await row.locator('.gesture-status').textContent(),
    'This panelAll panels: Run Bedtime: dim every light and lock the doors. Reset');

  // The menu is grouped in the All panels card's order, after Off (left to the dashboard) and Nothing
  // (caught and ignored).
  assert.deepEqual(await row.locator('select optgroup').evaluateAll((groups) => groups.map((g) => g.label)),
    ['Navigation', 'Dashboards', 'Screen', 'Panel', 'Assist', 'Scripts', 'Automations', "This panel's area", 'Home Assistant']);
  assert.deepEqual(await row.locator('select > option').allTextContents(), ['Off', 'Nothing']);

  // Changing the menu writes the whole map; a long target name is shown in full under the label.
  await row.locator('select').selectOption('script:script.bedtime');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_down .gesture-full-name').waitFor());
  assert.deepEqual(lastWritten(posts), { two_down: 'script:script.bedtime' });
  assert.equal(await card(page).locator('#cfg-gesture_overrides-two_down .gesture-full-name').textContent(),
    'Run Bedtime: dim every light and lock the doors');

  // Reset removes the key and the row.
  await card(page).locator('#cfg-gesture_overrides-two_down-reset').click();
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_down').waitFor({ state: 'detached' }));
  assert.deepEqual(lastWritten(posts), {});
});

browserTest('Set for this panel starts from what All panels says now, not when the page opened', async (t) => {
  let fleet = { ...CATALOGUE.fleet };
  const { page, posts } = await open(t, { overrides: {}, catalogue: () => ({ ...CATALOGUE, fleet }) });
  const set = card(page).locator('#cfg-gesture_overrides');
  await assert.doesNotReject(card(page).locator('.cfg-more').waitFor());
  fleet = { ...fleet, two_left: 'previous_view' };
  await addGesture(page, 'two_left');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_left').waitFor());
  assert.deepEqual(lastWritten(posts), { two_left: 'previous_view' });
});

browserTest('Set for this panel never starts from a stale All panels action when the re-read fails', async (t) => {
  let now = CATALOGUE;
  const { page, posts } = await open(t, { overrides: {}, catalogue: () => now });
  const set = card(page).locator('#cfg-gesture_overrides');
  await assert.doesNotReject(card(page).locator('.cfg-more').waitFor());
  now = null;
  await addGesture(page, 'two_left');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_left').waitFor());
  assert.deepEqual(lastWritten(posts), { two_left: 'reload' });
  await assert.doesNotReject(card(page).locator('.gesture-unavailable').waitFor());
});

browserTest('Set for this panel adds an override at the All panels value, or Reload where that is Nothing', async (t) => {
  const { page, posts } = await open(t, { overrides: {} });
  const set = card(page).locator('#cfg-gesture_overrides');
  await assert.doesNotReject(card(page).locator('.cfg-more').waitFor());
  assert.equal(await set.locator('.flabel > span').first().textContent(), 'Set for this panel');
  const offered = await set.locator('select option').allTextContents();
  assert.equal(offered[0], 'Choose…');
  assert.equal(offered.includes('Wave while dark'), false, 'no wave without a proximity sensor');
  assert.equal(offered.length, 13);

  await addGesture(page, 'two_left');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_left').waitFor());
  assert.deepEqual(lastWritten(posts), { two_left: 'next_view' });
  assert.equal(await card(page).locator('#cfg-gesture_overrides-two_left select').inputValue(), 'next_view');

  await addGesture(page, 'hold_top_right');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-hold_top_right').waitFor());
  assert.deepEqual(lastWritten(posts), { two_left: 'next_view', hold_top_right: 'reload' });
  assert.equal(await card(page).locator('#cfg-gesture_overrides select option[value="two_left"]').count(), 0);
});

browserTest('choosing a gesture shows how it is done and an Add button, and only Add writes', async (t) => {
  const { page, posts } = await open(t, { overrides: {} });
  await assert.doesNotReject(card(page).locator('.cfg-more').waitFor());
  assert.equal(await card(page).locator('.gesture-preview').count(), 0);
  await card(page).locator('#cfg-gesture_overrides-choose').focus();
  await card(page).locator('#cfg-gesture_overrides-choose').selectOption('two_up');
  const preview = card(page).locator('#cfg-gesture_overrides-preview');
  await assert.doesNotReject(preview.waitFor());
  assert.equal(await preview.locator('svg.gx').getAttribute('aria-label'), 'Two fingers, swipe up');
  assert.equal(await preview.locator('svg.gx .gx-m-two_up').count(), 2, 'two fingers move');
  assert.equal(await preview.locator('p').textContent(), 'Anywhere on the dashboard.');
  assert.equal(await card(page).locator('#cfg-gesture_overrides-choose').inputValue(), 'two_up');
  assert.equal(await page.evaluate(() => document.activeElement && document.activeElement.id), 'cfg-gesture_overrides-choose');
  assert.equal(posts.length, 0, 'choosing writes nothing');

  // Another choice replaces the preview; Choose… takes it away.
  await card(page).locator('#cfg-gesture_overrides-choose').selectOption('hold_top_left');
  await assert.doesNotReject(preview.locator('svg.gx .gx-press').waitFor());
  await card(page).locator('#cfg-gesture_overrides-choose').selectOption('');
  await assert.doesNotReject(preview.waitFor({ state: 'detached' }));
  assert.equal(posts.length, 0);

  await addGesture(page, 'two_up');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_up').waitFor());
  assert.deepEqual(lastWritten(posts), { two_up: 'reload' });
  assert.equal(await card(page).locator('.gesture-preview').count(), 0);
  assert.equal(await card(page).locator('#cfg-gesture_overrides-choose').inputValue(), '');
});

browserTest('Off leaves a gesture to the dashboard and Nothing catches it; a wave offers no Nothing', async (t) => {
  const { page, posts } = await open(t, { overrides: { two_down: 'ignore', wave: 'wake' },
    catalogue: { ...CATALOGUE, proximity: true } });
  const row = card(page).locator('#cfg-gesture_overrides-two_down');
  await assert.doesNotReject(row.locator('.gesture-status', { hasText: 'All panels:' }).waitFor());
  assert.equal(await row.locator('select option:checked').textContent(), 'Nothing');
  assert.equal(await row.locator('select option[value="ignore"]').count(), 1, 'Nothing is a known action, not an unlisted target');
  assert.equal(await row.locator('.flabel small.fsum').last().textContent(), 'Caught and ignored: the dashboard does not see it.');
  assert.deepEqual(await card(page).locator('#cfg-gesture_overrides-wave select > option').allTextContents(), ['Off']);

  const save = savedOverride(page);
  await row.locator('select').selectOption('none');
  await save;
  assert.deepEqual(lastWritten(posts), { two_down: 'none', wave: 'wake' });
  assert.equal(await card(page).locator('#cfg-gesture_overrides-two_down select').inputValue(), 'none');
});

browserTest('the i button on a gesture row shows how the gesture is done', async (t) => {
  const { page } = await open(t, { overrides: { edge_left: 'back' } });
  const row = card(page).locator('#cfg-gesture_overrides-edge_left');
  await assert.doesNotReject(row.locator('.gesture-status').waitFor());
  await row.locator('.info-btn').click();
  const help = page.locator('#cfg-help-body');
  await assert.doesNotReject(help.locator('svg.gx .gx-band').waitFor());
  assert.equal(await help.locator('svg.gx').getAttribute('aria-label'), 'Left edge, swipe in');
  assert.equal(await help.locator('svg.gx .gx-m-edge_left').count(), 1);
  // The card's own help (Set for this panel) has no drawing.
  await page.locator('#cfg-help-close').click();
  await card(page).locator('#cfg-gesture_overrides .info-btn').first().click();
  await assert.doesNotReject(page.locator('#cfg-help-title', { hasText: 'Set for this panel' }).waitFor());
  assert.equal(await help.locator('svg').count(), 0);
});

browserTest('the cfg-more button lists the gestures that follow All panels and do something', async (t) => {
  const { page } = await open(t, { overrides: { two_down: 'reload' } });
  const more = card(page).locator('#cfg-gesture_overrides-more');
  await assert.doesNotReject(more.waitFor());
  // edge_top (Reload) and two_left (Next view) follow All panels; two_down is overridden; the rest do nothing.
  assert.equal(await more.textContent(), 'Show the 2 gestures that follow All panels');
  assert.equal(await more.getAttribute('aria-expanded'), 'false');
  assert.equal(await card(page).locator('.gesture-followed').count(), 0);
  await more.click();
  const list = card(page).locator('#cfg-gesture_overrides-followed');
  await assert.doesNotReject(list.waitFor());
  assert.deepEqual(await list.locator('li').evaluateAll((items) => items.map((li) => [...li.children].map((s) => s.textContent))),
    [['Top edge, pull down', 'Reload the page'], ['Two fingers, swipe left', 'Next view']]);
  assert.equal(await card(page).locator('#cfg-gesture_overrides-more').getAttribute('aria-expanded'), 'true');
  assert.equal(await card(page).locator('#cfg-gesture_overrides-more').textContent(), 'Hide the gestures that follow All panels');
  assert.equal(await page.evaluate(() => document.activeElement && document.activeElement.id), 'cfg-gesture_overrides-more');
});

browserTest('a catalogue that cannot be read still renders the overrides with the fixed actions', async (t) => {
  const { page, posts } = await open(t, { overrides: { two_down: 'script:script.goodnight', edge_left: 'back' }, catalogue: null });
  const row = card(page).locator('#cfg-gesture_overrides-two_down');
  await assert.doesNotReject(card(page).locator('.gesture-unavailable').waitFor());
  assert.equal(await row.locator('select').inputValue(), 'script:script.goodnight');
  assert.equal(await row.locator('select option:checked').textContent(), 'script:script.goodnight');
  // Only the fixed actions are offered; the bound script stays under Scripts by its raw id alone.
  assert.deepEqual(await row.locator('select optgroup[label="Scripts"] option').allTextContents(), ['script:script.goodnight']);
  assert.equal(await row.locator('select optgroup[label="Dashboards"]').count(), 0);
  assert.equal(await row.locator('.gesture-status').textContent(), 'This panelReset');
  assert.equal(await card(page).locator('#cfg-gesture_overrides-edge_left select option:checked').textContent(), 'Back');
  assert.equal(await card(page).locator('.cfg-more').count(), 0);
  await addGesture(page, 'two_up');
  await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_up').waitFor());
  assert.deepEqual(lastWritten(posts), { edge_left: 'back', two_up: 'reload', two_down: 'script:script.goodnight' });
});

browserTest('a target Home Assistant no longer lists stays selected under its own id', async (t) => {
  const { page } = await open(t, { overrides: { two_up: 'camera:camera.gone' } });
  const row = card(page).locator('#cfg-gesture_overrides-two_up');
  await assert.doesNotReject(row.locator('.gesture-status', { hasText: 'All panels:' }).waitFor());
  assert.equal(await row.locator('select optgroup[label="Cameras"] option:checked').textContent(), "camera.gone · not in Home Assistant's list");
});

for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`the Gestures card fits a phone in ${engine}, and Descriptions off keeps the status line`, async (t) => {
    const { page } = await open(t, { launcher, width: 360, view: { advanced: false, descriptions: false },
      overrides: { two_down: 'script:script.bedtime', hold_top_left: 'assist' } });
    await assert.doesNotReject(card(page).locator('#cfg-gesture_overrides-two_down .gesture-status', { hasText: 'All panels:' }).waitFor());
    await card(page).locator('#cfg-gesture_overrides-more').click();
    await assert.doesNotReject(card(page).locator('.gesture-followed').waitFor());
    assert.equal(await card(page).locator('small.fsum').first().isVisible(), false, 'Descriptions off hides the descriptions');
    assert.equal(await card(page).locator('#cfg-gesture_overrides-two_down .gesture-status').isVisible(), true);
    const overflow = await card(page).evaluate((node) => {
      const box = node.getBoundingClientRect();
      return [node.scrollWidth - node.clientWidth, document.documentElement.scrollWidth - document.documentElement.clientWidth,
        ...[...node.querySelectorAll('select,button,.pill')].map((child) => Math.max(0, child.getBoundingClientRect().right - box.right))];
    });
    assert.ok(overflow.every((excess) => excess <= 1), `overflow ${overflow}`);
  });
}

async function savedOverride(page) {
  return page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config'
    && response.request().method() === 'POST');
}

for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`Only performed gestures can be chosen or copied from All panels in ${engine}`, async (t) => {
    const { page, posts } = await open(t, { launcher, overrides: { two_up: 'play_pause' },
      catalogue: { ...CATALOGUE, fleet: { ...DEFAULTS, two_left: 'camera:camera.front' } } });
    await card(page).locator('.cfg-more').waitFor();
    const menu = card(page).locator('#cfg-gesture_overrides-two_up select');
    assert.equal(await menu.inputValue(), 'play_pause');
    assert.equal(await menu.locator('option:checked').isDisabled(), true);
    assert.deepEqual(await menu.locator('option:enabled').evaluateAll((items) => items.map(o => o.value)),
      ['none', 'ignore', 'back', 'next_view', 'previous_view', 'reload', 'dashboard:lovelace', 'wake', 'lock', 'assist',
        'script:script.goodnight', 'script:script.bedtime', 'automation:automation.morning', 'area:lights_on', 'event']);
    assert.deepEqual(posts, []);
    const save = savedOverride(page);
    await addGesture(page, 'two_left');
    await save;
    assert.deepEqual(lastWritten(posts), { two_up: 'play_pause', two_left: 'reload' });
  });

  for (const fails of [false, true]) {
    browserTest(`Fleet changes before a ${fails ? '503' : '200'} in ${engine}`, async (t) => {
      let loaded = CATALOGUE;
      let unavailable = false;
      const { page, posts } = await open(t, { launcher, overrides: {}, catalogue: () => unavailable ? null : loaded });
      await card(page).locator('.cfg-more').waitFor();
      loaded = { ...CATALOGUE, fleet: { ...CATALOGUE.fleet, two_down: 'script:script.goodnight' } };
      unavailable = fails;
      const refresh = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config/gestures');
      const save = savedOverride(page);
      await addGesture(page, 'two_down');
      assert.equal((await refresh).status(), fails ? 503 : 200);
      await save;
      assert.deepEqual(lastWritten(posts), { two_down: fails ? 'reload' : 'script:script.goodnight' });
      if (fails) await card(page).locator('.gesture-unavailable').waitFor();
    });
  }

  browserTest(`Earlier failed refresh cannot save an old fleet action while a newer selection reads in ${engine}`, async (t) => {
    const updated = { ...CATALOGUE, fleet: { ...CATALOGUE.fleet, two_down: 'script:script.goodnight' } };
    let reads = 0;
    let armed = false;
    const firstArrived = Promise.withResolvers();
    const secondArrived = Promise.withResolvers();
    const firstResponse = Promise.withResolvers();
    const secondResponse = Promise.withResolvers();
    const { page, posts } = await open(t, { launcher, overrides: {}, catalogue: () => {
      if (!armed) return CATALOGUE;
      switch (++reads) {
        case 1: firstArrived.resolve(); return firstResponse.promise;
        case 2: secondArrived.resolve(); return secondResponse.promise;
        default: return updated;
      }
    }});
    try {
      const more = card(page).locator('.cfg-more');
      const choose = card(page).locator('#cfg-gesture_overrides-choose');
      await more.waitFor();
      armed = true;
      await addGesture(page, 'two_down');
      await firstArrived.promise;
      assert.equal(await choose.isDisabled(), true);
      await more.click();
      await card(page).locator('.gesture-followed').waitFor();
      await addGesture(page, 'two_up');
      await secondArrived.promise;
      const failed = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config/gestures');
      const save = savedOverride(page).catch(() => null);
      firstResponse.resolve(null);
      assert.equal((await failed).status(), 503);
      await save;
      assert.ok(posts.every((post) => JSON.parse(post.gesture_overrides).two_down !== 'script:script.bedtime'),
        `A 503 saved the cached Bedtime script before the newer read completed: ${JSON.stringify(posts)}`);
    } finally {
      firstResponse.resolve(null);
      secondResponse.resolve(updated);
    }
  });
}
for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`An older successful catalogue response preserves a newer explicit action in ${engine}`, async (t) => {
    let armed = false;
    let requests = 0;
    const firstArrived = Promise.withResolvers();
    const firstResponse = Promise.withResolvers();
    const updated = { ...CATALOGUE, fleet: { ...CATALOGUE.fleet, two_down: 'script:script.goodnight' } };
    const { page, posts } = await open(t, { launcher, overrides: {}, catalogue: () => {
      if (!armed) return CATALOGUE;
      if (++requests !== 1) return updated;
      firstArrived.resolve();
      return firstResponse.promise;
    }});
    const more = card(page).locator('.cfg-more');
    const choose = card(page).locator('#cfg-gesture_overrides-choose');
    try {
      await more.waitFor();
      armed = true;
      await addGesture(page, 'two_down');
      await firstArrived.promise;
      await more.click();
      await card(page).locator('.gesture-followed').waitFor();
      const add = savedOverride(page);
      await addGesture(page, 'two_down');
      await add;
      assert.deepEqual(lastWritten(posts), { two_down: 'script:script.goodnight' });
      const edit = savedOverride(page);
      await card(page).locator('#cfg-gesture_overrides-two_down select').selectOption('event');
      await edit;
      assert.deepEqual(lastWritten(posts), { two_down: 'event' });
      const staleRead = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config/gestures');
      const unexpectedSave = savedOverride(page).catch(() => null);
      firstResponse.resolve(CATALOGUE);
      assert.equal((await staleRead).status(), 200);
      await unexpectedSave;
      assert.deepEqual(posts.map((post) => JSON.parse(post.gesture_overrides)), [
        { two_down: 'script:script.goodnight' }, { two_down: 'event' },
      ]);
    } finally {
      firstResponse.resolve(CATALOGUE);
    }
  });
}

for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`An older successful catalogue response cannot undo a Reset in ${engine}`, async (t) => {
    let armed = false;
    let requests = 0;
    const firstArrived = Promise.withResolvers();
    const firstResponse = Promise.withResolvers();
    const updated = { ...CATALOGUE, fleet: { ...CATALOGUE.fleet, two_down: 'script:script.goodnight' } };
    const { page, posts } = await open(t, { launcher, overrides: {}, catalogue: () => {
      if (!armed) return CATALOGUE;
      if (++requests !== 1) return updated;
      firstArrived.resolve();
      return firstResponse.promise;
    }});
    const more = card(page).locator('.cfg-more');
    const choose = card(page).locator('#cfg-gesture_overrides-choose');
    try {
      await more.waitFor();
      armed = true;
      await addGesture(page, 'two_down');
      await firstArrived.promise;
      await more.click();
      await card(page).locator('.gesture-followed').waitFor();
      const add = savedOverride(page);
      await addGesture(page, 'two_down');
      await add;
      assert.deepEqual(lastWritten(posts), { two_down: 'script:script.goodnight' });
      const reset = savedOverride(page);
      await card(page).locator('#cfg-gesture_overrides-two_down-reset').click();
      await reset;
      assert.deepEqual(lastWritten(posts), {});
      const staleRead = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config/gestures');
      const unexpectedSave = savedOverride(page).catch(() => null);
      firstResponse.resolve(CATALOGUE);
      assert.equal((await staleRead).status(), 200);
      await unexpectedSave;
      assert.deepEqual(posts.map((post) => JSON.parse(post.gesture_overrides)), [
        { two_down: 'script:script.goodnight' }, {},
      ]);
    } finally {
      firstResponse.resolve(CATALOGUE);
    }
  });
}
for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`The latest pending Add owns the trigger in ${engine}`, async (t) => {
    let armed = false;
    let requests = 0;
    const firstArrived = Promise.withResolvers();
    const firstResponse = Promise.withResolvers();
    const secondArrived = Promise.withResolvers();
    const secondResponse = Promise.withResolvers();
    const updated = { ...CATALOGUE, fleet: { ...CATALOGUE.fleet, two_down: 'script:script.goodnight' } };
    const { page, posts } = await open(t, { launcher, overrides: {}, catalogue: () => {
      if (!armed) return CATALOGUE;
      if (++requests === 1) {
        firstArrived.resolve();
        return firstResponse.promise;
      }
      secondArrived.resolve();
      return secondResponse.promise;
    }});
    const more = card(page).locator('.cfg-more');
    const choose = card(page).locator('#cfg-gesture_overrides-choose');
    const gestureResponse = () => page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config/gestures');
    try {
      await more.waitFor();
      armed = true;
      await addGesture(page, 'two_down');
      await firstArrived.promise;
      await more.click();
      await card(page).locator('.gesture-followed').waitFor();
      await addGesture(page, 'two_down');
      await secondArrived.promise;

      const olderRead = gestureResponse();
      const earlySave = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/v1/config'
        && response.request().method() === 'POST', { timeout: 500 }).catch(() => null);
      firstResponse.resolve(CATALOGUE);
      assert.equal((await olderRead).status(), 200);
      await earlySave;

      const newerRead = gestureResponse();
      const newerSave = savedOverride(page).catch(() => null);
      secondResponse.resolve(updated);
      assert.equal((await newerRead).status(), 200);
      await newerSave;
      assert.deepEqual(posts.map((post) => JSON.parse(post.gesture_overrides)), [{ two_down: 'script:script.goodnight' }]);
    } finally {
      firstResponse.resolve(CATALOGUE);
      secondResponse.resolve(updated);
    }
  });
}

for (const [engine, launcher] of [['chromium', chromium], ['webkit', webkit]]) {
  browserTest(`${engine}: a keyboard user keeps their place after Show, Add and Reset`, async (t) => {
    const { page, posts } = await open(t, { launcher, overrides: { two_down: 'script:script.goodnight' } });
    const inCard = () => page.waitForFunction(() => document.activeElement.closest('[data-config-group="Gestures"]'));
    const more = page.locator('#cfg-gesture_overrides-more');
    await tabTo(page, more);
    await page.keyboard.press('Enter');
    await page.locator('#cfg-gesture_overrides-more[aria-expanded="true"]').waitFor();
    await page.keyboard.press('Enter');
    await page.locator('#cfg-gesture_overrides-more[aria-expanded="false"]').waitFor();

    await tabTo(page, page.locator('#cfg-gesture_overrides-two_down').getByRole('button', { name: /Reset/ }));
    await page.keyboard.press('Enter');
    await page.locator('#cfg-gesture_overrides-two_down').waitFor({ state: 'detached' });
    await inCard();

    await page.locator('#cfg-gesture_overrides-choose').selectOption('two_left');
    await tabTo(page, page.locator('#cfg-gesture_overrides-add'));
    await page.keyboard.press('Enter');
    await page.locator('#cfg-gesture_overrides-two_left').waitFor();
    await inCard();
    assert.deepEqual(lastWritten(posts), { two_left: 'next_view' });
  });
}

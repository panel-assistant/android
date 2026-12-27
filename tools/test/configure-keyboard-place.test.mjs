// A keyboard user keeps their place on the real Configure page while its cards redraw, in both engines. Each
// control is reached with Tab and pressed with Enter, and pressed again without moving: the second press reaches
// the panel only when the redraw the first one caused has left the person on the same control.
import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { browserTest, chrome, json } from './fixtures/browser-harness.mjs';
import { autoSleepHistory, fixture, startHarness } from './fixtures/configure-page.mjs';
import { requestBody } from './fixtures/dashboard-screenshot.mjs';
import { drawn, tabTo } from './fixtures/keyboard.mjs';

const field = (key, label, group, extra = {}) => ({ key, label, group, type: 'BOOL', tier: 'BASIC', available: true, ...extra });
const SCHEMA = [
  field('dashboard_fullscreen', 'Fullscreen', 'Dashboard'),
  field('ha_url', 'Home Assistant address', 'Dashboard', { type: 'STRING' }),
  field('ha_token', 'Access token', 'Dashboard', { type: 'PASSWORD', secret: true }),
  field('auto_brightness', 'Adaptive brightness', 'Display'),
  field('dashboard_zoom', 'Zoom', 'Dashboard', { type: 'INT', min: 50, max: 200, tier: 'ADVANCED' }),
  field('auto_sleep', 'Auto-sleep', 'Behaviour'),
  field('room_lights_presence', 'Room lights count as presence', 'Behaviour'),
  field('zigbee_router', 'Zigbee router', 'System'),
  field('voice_enabled', 'Voice assistant', 'Voice'),
  field('voice_wake_words', 'Wake words', 'Voice', { type: 'STRING', picker: 'voice_wake_words' }),
  field('dashboard_auto_reload', 'Reload by itself', 'Built-in renderer'),
];
const api = (path) => `/api/v1/${path}`;
const place = (entity_id, name) => ({ entity_id, name, area_name: 'Office' });

for (const [engine, launcher, options] of [['chromium', chromium, { executablePath: chrome }], ['webkit', webkit, {}]]) {
  /** The page, and every POST the panel received. [answer] replies to a POST; without a reply the panel accepts it. */
  async function open(t, { answer = () => undefined, get = () => undefined, advanced = true } = {}) {
    const posts = [];
    const panel = { settings: {
      dashboard_fullscreen: 'false', ha_url: 'http://ha.invalid:8123', ha_token: '', auto_brightness: 'true', dashboard_zoom: '100', auto_sleep: 'true',
      room_lights_presence: 'true', zigbee_router: 'true', voice_enabled: 'true', voice_wake_words: '["okay_nabu"]', dashboard_auto_reload: 'true', dashboard_package: 'builtin',
    } };
    const reads = {
      'config/schema': () => SCHEMA,
      config: () => ({ settings: panel.settings, ha_expose: {}, ha_auth: { configured: true, oauth: false } }),
      apps: () => ({ apps: [] }),
      proximity: () => ({ present: false }),
      radio: () => ({ present: true, router_enabled: true, state: 'ready', attributes: { joined: false } }),
      'auto-brightness': () => ({ available: true, preferenceActive: true, localSourcePresent: true, sourceAvailable: true, latestLux: 40, sourceRevision: 1 }),
      'auto-brightness/history': () => ({ points: [], sourceRevision: 1, latestEpochMinute: 1 }),
      'auto-sleep': () => ({ enabled: true, available: true, phase: 'live', reason: 'clear', area_name: 'Office', source_count: 1 }),
      'auto-sleep/prerequisite': () => ({ eligible: true, phase: 'assigned', area_name: 'Office' }),
      'auto-sleep/history': () => autoSleepHistory({ label: 'Hall motion' }),
      'auto-sleep/presence-sources': () => ({ chosen: [], candidates: [] }),
      'auto-sleep/light-sources': () => ({ phase: 'counting', mode: 'area', area_name: 'Office', chosen: [], missing: [], candidates: [], candidates_available: true, stream_live: true,
        lights: [{ ...place('light.a', 'Ceiling'), included: true, state: 'on' }, { ...place('light.b', 'Lamp'), included: false, state: 'off' }] }),
      'voice/wake-words': () => ({ wake_words: [{ id: 'okay_nabu', wake_word: 'Okay Nabu', imported: false }],
        downloads: [{ id: 'computer', wake_word: 'Computer', author: 'Someone', license: 'MIT', license_url: 'http://licence.invalid/', installed: false }] }),
    };
    const harness = await startHarness(async (path, request) => {
      const name = path.replace('/api/v1/', '');
      if (request.method === 'POST') {
        const body = await requestBody(request);
        const reply = answer(name, body);
        posts.push({ name, body });
        return reply ?? json({ ok: true, status: 'saved' });
      }
      const body = get(name) ?? reads[name]?.();
      return body && json(body);
    }, () => (advanced ? fixture() : fixture().replace('"advanced":true', '"advanced":false')));
    const browser = await launcher.launch(options);
    const page = await browser.newPage({ viewport: { width: 1100, height: 1400 } });
    page.setDefaultTimeout(5_000);
    page.on('dialog', (dialog) => dialog.accept());
    t.after(async () => { await browser.close(); harness.server.closeAllConnections(); await new Promise((resolve) => harness.server.close(resolve)); });
    await page.goto(harness.url);
    const sent = (name) => posts.filter((post) => post.name === name).map((post) => post.body);
    /** Presses Enter where the keyboard is and waits until [name] has been posted [count] times and the keyboard has a control again. */
    async function enter(name, count) {
      await page.keyboard.press('Enter');
      const until = Date.now() + 5_000;
      while (sent(name).length < count && Date.now() < until) await page.waitForTimeout(20);
      assert.equal(sent(name).length, count, `Enter number ${count} reached ${name}; focus was on ${await page.evaluate(() => document.activeElement.outerHTML.slice(0, 160))}`);
      // The keyboard is on a control that can be pressed again: a busy one has come back.
      await page.waitForFunction(() => { const at = document.activeElement; return at !== document.body && !at.disabled && at.getAttribute('aria-disabled') !== 'true'; });
      await drawn(page);
    }
    /** Turns Fullscreen on or off somewhere else, and waits until this page has redrawn with it. */
    async function elsewhere(value) {
      panel.settings.dashboard_fullscreen = value;
      await page.locator(`#cfg-dashboard_fullscreen [role=switch][aria-checked=${value}]`).waitFor();
      await drawn(page);
    }
    return { page, sent, enter, elsewhere };
  }

  const refused = (path) => ({ answer: (name) => (name === path ? json({ error: 'busy', message: 'Try again.' }, 409) : undefined) });
  const button = (name) => (page) => page.getByRole('button', { name, exact: true });
  for (const [what, control, path, setup] of [
    ['Resume full auto', button('Resume full auto'), 'auto-brightness/resume'],
    ['Reset learned history', button('Reset learned history'), 'auto-brightness/reset'],
    ['a counted light', button('Count Lamp'), 'auto-sleep/light-sources/include'],
    ['an activity source', (page) => page.locator('.auto-sleep-lane.source'), 'auto-sleep/source'],
    ['Request join, after a refusal', button('Request join'), 'radio/join', refused('radio/join')],
    ['Connect to Home Assistant, after a refusal', (page) => page.locator('#cfg-ha-oauth button').first(), 'ha/oauth/start', refused('ha/oauth/start')],
    ['Download a wake word', button('Download'), 'voice/wake-words', refused('voice/wake-words')],
  ]) {
    browserTest(`${engine}: ${what} is pressed twice from the keyboard without looking for it again`, async (t) => {
      const { page, enter } = await open(t, setup);
      const target = control(page);
      await target.waitFor();
      await page.waitForLoadState('networkidle');
      await tabTo(page, target, 200);
      await enter(path, 1);
      await enter(path, 2);
    });
  }

  browserTest(`${engine}: removing chosen sensors and lights one after another stays in their list`, async (t) => {
    for (const [list, options, heading] of [
      ['auto-sleep/presence-sources', {}, '#auto-sleep-chosen'],
      ['auto-sleep/light-sources', { phase: 'counting', mode: 'chosen', candidates_available: true, stream_live: true, lights: [], missing: [] }, '#auto-sleep-lights'],
    ]) {
      const all = [place('x.a', 'First'), place('x.b', 'Second'), place('x.c', 'Third')];
      let chosen = all;
      const { page, sent, enter } = await open(t, {
        get: (name) => (name === list ? { ...options, chosen, candidates: all } : undefined),
        answer: (name, body) => { if (name === `${list}/choose`) chosen = all.filter((row) => JSON.parse(body).entity_ids.includes(row.entity_id)); },
      });
      const first = page.locator(heading).getByRole('button', { name: 'Remove First' });
      await first.waitFor();
      await page.waitForLoadState('networkidle');
      await tabTo(page, first, 200);
      await enter(`${list}/choose`, 1);
      await enter(`${list}/choose`, 2);
      assert.deepEqual(sent(`${list}/choose`).map((body) => JSON.parse(body).entity_ids), [['x.b', 'x.c'], ['x.c']], list);
    }
  });

  browserTest(`${engine}: Import asks for the files and then imports them from the same button`, async (t) => {
    const { page, enter } = await open(t);
    const row = page.locator('.voice-wake-word-import');
    await row.waitFor();
    await page.waitForLoadState('networkidle');
    await tabTo(page, row.getByRole('button', { name: 'Import', exact: true }), 200);
    await page.keyboard.press('Enter');
    await row.getByText('Choose the .json manifest and the .tflite model first.').waitFor();
    await row.locator('input[type=file]').setInputFiles([
      { name: 'hey.tflite', mimeType: 'application/octet-stream', buffer: Buffer.from([1]) },
      { name: 'hey.json', mimeType: 'application/json', buffer: Buffer.from('{}') },
    ]);
    await enter('voice/wake-words', 1);
  });

  browserTest(`${engine}: a setting changed elsewhere leaves the keyboard on Clear renderer storage and on a row's link`, async (t) => {
    const { page, elsewhere, enter } = await open(t);
    const clear = page.getByRole('button', { name: 'Clear renderer storage' });
    await clear.waitFor();
    await page.waitForLoadState('networkidle');
    await tabTo(page, clear, 200);
    await enter('dashboard/clear-storage', 1);
    await elsewhere('true');
    await enter('dashboard/clear-storage', 2);
    const guide = page.locator('a.voice-wake-word-guide');
    await tabTo(page, guide, 200);
    await elsewhere('false');
    const opened = page.context().waitForEvent('page');
    await page.keyboard.press('Enter');
    await opened;
  });

  browserTest(`${engine}: Show advanced settings opens and closes with two presses, through a change made elsewhere`, async (t) => {
    const { page, elsewhere } = await open(t, { advanced: false });
    const more = page.locator('.cfg-more');
    await more.waitFor();
    await page.waitForLoadState('networkidle');
    await tabTo(page, more, 200);
    await page.keyboard.press('Enter');
    await page.locator('#cfg-dashboard_zoom').waitFor();
    await elsewhere('true');
    await page.keyboard.press('Enter');
    await page.locator('#cfg-dashboard_zoom').waitFor({ state: 'detached' });
  });

  browserTest(`${engine}: proximity setup is started and cancelled, then started again, and its defaults restored twice`, async (t) => {
    let status = { present: true, phase: 'ready', signalMode: 'binary', profileDefaultAvailable: true, available: true };
    const { page, sent, enter } = await open(t, {
      get: (name) => (name === 'proximity' ? status : undefined),
      answer: (name, body) => {
        if (name !== 'proximity/calibration') return undefined;
        const action = new URLSearchParams(body).get('action');
        if (action === 'start') status = { ...status, phase: 'calibrating', stage: 'intro', sessionActive: true, sessionId: 'one' };
        if (action === 'cancel') status = { ...status, phase: 'ready', stage: 'cancelled', sessionActive: false, sessionId: null };
        return json(status);
      },
    });
    const start = page.getByRole('button', { name: 'Set up proximity on panel' });
    await page.getByText('Proximity is ready', { exact: true }).waitFor();
    await page.waitForLoadState('networkidle');
    await tabTo(page, start, 200);
    await enter('proximity/calibration', 1);
    await enter('proximity/calibration', 2);
    // Cancel has gone, so the keyboard is beside it: Start is one step back.
    await page.keyboard.press(engine === 'webkit' ? 'Alt+Shift+Tab' : 'Shift+Tab');
    await enter('proximity/calibration', 3);
    await enter('proximity/calibration', 4);
    await enter('proximity/calibration', 5);
    await enter('proximity/calibration', 6);
    assert.deepEqual(sent('proximity/calibration').map((body) => new URLSearchParams(body).get('action')),
      ['start', 'cancel', 'start', 'cancel', 'reset', 'reset']);
  });
}

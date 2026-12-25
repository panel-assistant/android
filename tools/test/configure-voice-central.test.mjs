// The Voice card in both engines, with and without Panel Assistant's central voice settings: the Basic view
// offers the switch, the wake words (read only and linked to All panels while Panel Assistant sets them) and the
// tuning wizard; the advanced view adds the pipeline each word starts and the stop word (read only), the level
// meter, wake test and last command, and, only without central settings, the panel's own download and import rows.
import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, deferred, json, startHarness as startHarnessWith } from './fixtures/browser-harness.mjs';

const HELP_POPOVER = '<div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>';
const SCRIPTS = ['configure-state.js', 'configure-view.js', 'configure-help.js', 'configure-controls.js', 'configure-brightness.js', 'configure-auto-sleep.js', 'configure-cards.js', 'configure-render.js', 'configure-voice-tuning.js', 'configure.js'];

function fixture({ advanced, embedded }) {
  const view = `<script>try{localStorage.setItem('ha-paneld.configure.view.v1','{"advanced":${advanced}}')}catch(e){}</script>`;
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body${embedded ? ' data-embedded' : ''}>
    <button id="tab-basic"></button><button id="tab-adv"></button>
    <p id="cfg-msg"></p><p id="cfg-status"></p><div id="cfg-groups" class="cards"></div>${HELP_POPOVER}
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${view}${SCRIPTS.map((s) => `<script src="/${s === 'configure-voice-tuning.js' ? 'assets/' : ''}${s}"></script>`).join('')}
  </body></html>`;
}

// The tuning script is served from the harness's /assets/ path.
// The Voice settings in the registry's order and tiers.
const SCHEMA = [
  { key: 'voice_enabled', label: 'Voice assistant', group: 'Voice', type: 'BOOL', tier: 'BASIC', available: true },
  { key: 'voice_wake_words', label: 'Wake words', group: 'Voice', type: 'STRING', tier: 'BASIC', picker: 'voice_wake_words', available: true },
  { key: 'voice_pipelines', label: 'Wake word pipelines', group: 'Voice', type: 'STRING', tier: 'ADVANCED', picker: 'voice_pipelines', available: true },
  { key: 'voice_audio_source', label: 'Audio source', group: 'Voice', type: 'ENUM', tier: 'ADVANCED', options: ['voice_recognition', 'mic'], available: true },
  { key: 'voice_capture_rate', label: 'Capture rate', group: 'Voice', type: 'ENUM', tier: 'ADVANCED', options: ['auto', '16000'], available: true },
  { key: 'voice_capture_channels', label: 'Capture channels', group: 'Voice', type: 'ENUM', tier: 'ADVANCED', options: ['auto', '1', '2'], available: true },
  { key: 'voice_capture_downmix', label: 'Channel mix', group: 'Voice', type: 'ENUM', tier: 'ADVANCED', options: ['auto', 'average'], available: true },
  { key: 'voice_sensitivity', label: 'Wake sensitivity', group: 'Voice', type: 'ENUM', tier: 'ADVANCED', options: ['low', 'normal', 'high'], available: true },
  { key: 'voice_require_speech', label: 'Require speech to wake', group: 'Voice', type: 'STRING', tier: 'ADVANCED', picker: 'voice_require_speech', available: true },
  { key: 'voice_mic_gain_db', label: 'Microphone gain (dB)', group: 'Voice', type: 'INT', tier: 'ADVANCED', min: -24, max: 24, available: true },
  { key: 'voice_stop_word', label: 'Stop word', group: 'Voice', type: 'BOOL', tier: 'ADVANCED', available: true },
];

// Panel Assistant's sidebar frame sandbox (frontend/src/sidebar-panel.mjs FRAME_SANDBOX): no top navigation.
const FRAME_SANDBOX = 'allow-scripts allow-forms allow-downloads allow-modals allow-popups allow-popups-to-escape-sandbox';

const CENTRAL = { wake_words: ['okay_nabu', 'hey_jarvis', 'hey_pantry'], pipelines: { hey_jarvis: 'p-local' }, stop_word: true, missing: ['hey_pantry'] };

// [central] is the record itself, or a function giving the one Panel Assistant holds at the time of the request;
// [hold], when given, is awaited after a wake-word read has taken its snapshot and before it answers.
function routes(central, hold) {
  return async (path) => {
    if (path === '/api/v1/config/schema') return json(SCHEMA);
    if (path === '/api/v1/config') {
      return json({ settings: { voice_enabled: 'true', voice_wake_words: '["alexa"]', voice_pipelines: '{}', voice_stop_word: 'false', voice_sensitivity: 'normal', voice_require_speech: '[]', voice_mic_gain_db: '0', voice_audio_source: 'voice_recognition', voice_capture_rate: 'auto', voice_capture_channels: 'auto', voice_capture_downmix: 'auto' }, ha_expose: {}, ha_auth: {} });
    }
    if (path === '/api/v1/voice/wake-words') {
      const snapshot = typeof central === 'function' ? central() : central;
      if (hold) await hold();
      return json({
        wake_words: [
          { id: 'okay_nabu', wake_word: 'Okay Nabu', imported: false },
          { id: 'hey_jarvis', wake_word: 'Hey Jarvis', imported: false, speech_check: true },
          { id: 'alexa', wake_word: 'Alexa', imported: false },
        ],
        downloads: [{ id: 'nocturna', wake_word: 'Nocturna', author: 'MorningstarOwl', license: 'Apache-2.0', license_url: 'https://example.test/LICENSE', source: 'x', bytes: 1, installed: false }],
        central: snapshot,
      });
    }
    if (path === '/api/v1/voice/pipelines') return json({ pipelines: [{ id: 'p-local', name: 'Local voice' }] });
    if (path === '/api/v1/voice/diagnostics') return json({ session: null, level: null, wake_test: { state: 'idle' }, last_command: null, route: null });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/health') return { body: 'ok cfg=test' };
  };
}

for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  async function open(t, { central, advanced = false, embedded = false }) {
    const harness = await startHarnessWith(routes(central), () => fixture({ advanced, embedded }));
    const browser = await launcher.launch({ executablePath: engine === 'Chromium' ? chrome : undefined, headless: true });
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    const page = await browser.newPage({ viewport: { width: 1280, height: 1600 } });
    page.setDefaultTimeout(2_000);
    await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
    await page.locator('#voice-tuning-start').waitFor();
    return page;
  }
  const card = (page) => page.locator('[data-config-group="Voice"]');

  browserTest(`${engine}: Basic shows Panel Assistant's wake words read only, the switch and the tuning, nothing else`, async (t) => {
    const page = await open(t, { central: CENTRAL });
    const words = card(page).locator('.voice-central-wake-words');
    await words.waitFor();
    assert.equal(await words.locator('.flabel > span').first().textContent(), 'Wake words');
    assert.equal(await words.locator('.voice-central-names').textContent(), 'Okay Nabu, Hey Jarvis, and Hey Pantry. ');
    assert.equal(await words.locator('small').textContent(), 'Okay Nabu, Hey Jarvis, and Hey Pantry. Chosen for every panel. Change in All panels');
    // On the panel's own page there is no Panel Assistant to open.
    assert.equal(await words.locator('a').count(), 0);
    assert.equal(await words.locator('input, select').count(), 0);
    assert.equal(await card(page).locator('.voice-wake-word-row, .voice-wake-word-import, .voice-wake-word-download').count(), 0);
    assert.equal(await card(page).locator('.voice-central-pipeline, .voice-central-stop-word, #voice-diagnostics').count(), 0);
    assert.equal(await card(page).locator('.voice-tuning-row .flabel > span').textContent(), 'Microphone');
    assert.equal(await card(page).locator('.voice-tuning-row .fctl button').textContent(), 'Tune the microphone');
    // The seven microphone settings wait behind the reveal; the pipelines and the stop word are not settings here.
    assert.equal(await card(page).locator('.cfg-more, [data-advanced-reveal]').first().textContent(), 'Show 7 advanced settings');
    // Each row keeps its label and its control on one line, inside the card.
    for (const row of ['.voice-tuning-row']) {
      const [label, control] = await Promise.all([card(page).locator(`${row} .flabel > span`).boundingBox(), card(page).locator(`${row} .fctl`).boundingBox()]);
      assert.ok(control.y < label.y + label.height, `${row}: the control sits on the label's line`);
    }
    assert.equal(await card(page).evaluate((node) => node.scrollWidth <= node.clientWidth + 1), true);

    // The reveal shows this card's advanced parts as the Advanced view does.
    await card(page).locator('.cfg-more').click();
    await card(page).locator('.voice-central-stop-word').waitFor();
    assert.equal(await card(page).locator('.voice-central-pipeline').count(), 3);
    assert.equal(await card(page).locator('#voice-diagnostics').count(), 1);
    assert.equal(await card(page).locator('.voice-wake-word-import, .voice-wake-word-download').count(), 0);
  });

  browserTest(`${engine}: the advanced view adds the pipeline each word starts, the stop word and the diagnostics`, async (t) => {
    const page = await open(t, { central: CENTRAL, advanced: true });
    await card(page).locator('.voice-central-pipeline').nth(2).waitFor();
    const map = await card(page).locator('.voice-central-pipeline, .voice-central-stop-word').evaluateAll((rows) =>
      rows.map((row) => [row.querySelector('.flabel').textContent, row.querySelector('.fctl').textContent]));
    await page.locator('.voice-central-pipeline', { hasText: 'Local voice' }).waitFor();
    assert.deepEqual(await card(page).locator('.voice-central-pipeline, .voice-central-stop-word').evaluateAll((rows) =>
      rows.map((row) => [row.querySelector('.flabel').textContent, row.querySelector('.fctl').textContent])), [
      ['Okay Nabu', 'Preferred pipeline'], ['Hey Jarvis', 'Local voice'], ['Hey Pantry', 'Preferred pipeline'], ['Stop word', 'On'],
    ], JSON.stringify(map));
    for (const row of await card(page).locator('.voice-central-pipeline, .voice-central-stop-word').all()) {
      const [label, control] = await Promise.all([row.locator('.flabel > span').boundingBox(), row.locator('.fctl').boundingBox()]);
      assert.ok(control.y < label.y + label.height, 'the value sits on the label\'s line');
    }
    assert.equal(await card(page).locator('#voice-diagnostics #voice-level-toggle').count(), 1);
    assert.equal(await card(page).locator('#voice-diagnostics #voice-last-heard').count(), 1);
    // Panel Assistant installs the words; the panel's own import and download are not offered, nor its own settings.
    assert.equal(await card(page).locator('.voice-wake-word-import, .voice-wake-word-download, .voice-pipelines-picker').count(), 0);
    assert.equal(await card(page).locator('[data-key="voice_stop_word"], #cfg-voice_stop_word').count(), 0);
    // The panel's own choice still applies to the central words, so its row stays.
    assert.deepEqual(await card(page).locator('#cfg-voice_require_speech .voice-wake-word-row').allTextContents(), ['Hey Jarvis']);
    for (const label of ['Require speech to wake', 'Wake sensitivity', 'Microphone gain (dB)', 'Audio source', 'Capture rate', 'Capture channels', 'Channel mix']) {
      assert.equal((await card(page).locator('.frow .flabel > span:first-child').allTextContents()).filter((text) => text.trim().startsWith(label)).length, 1, label);
    }
    assert.equal(await card(page).evaluate((node) => node.scrollWidth <= node.clientWidth + 1), true);
  });

  // The page mounted as Panel Assistant's sidebar mounts it: a frame with the sidebar's own sandbox, whose parent
  // answers only its own frame. [opens] is what the parent's ready word says it opens on request.
  async function openInSidebar(t, opens, central = CENTRAL, hold = undefined, radioHeld = undefined) {
    const parentPage = `<!doctype html><html><body><iframe id="frame" sandbox="${FRAME_SANDBOX}" style="width:1280px;height:1500px" src="/"></iframe>
      <script>
        const frame = document.getElementById('frame');
        window.__moved = [];
        window.addEventListener('location-changed', () => window.__moved.push(location.pathname));
        frame.addEventListener('load', () => frame.contentWindow.postMessage({ type: 'panel-assistant-moves', opens: ${JSON.stringify(opens)} }, '*'));
        window.addEventListener('message', (event) => {
          if (event.source !== frame.contentWindow || event.data?.type !== 'panel-assistant-open-all' || event.data.tab !== 'settings') return;
          history.pushState(null, '', '/panel-assistant/all/settings');
          window.dispatchEvent(new CustomEvent('location-changed', { detail: { replace: false } }));
        });
      </script></body></html>`;
    // The sandboxed page's origin is opaque, so its API reads are cross-origin; Panel Assistant's embed view admits them.
    const withCors = (result) => result && { ...result, headers: { ...result.headers, 'access-control-allow-origin': '*' } };
    const answers = routes(central, hold);
    const base = async (path, request) => {
      if (path === '/api/v1/radio' && radioHeld) { await radioHeld; return json({ present: true, status: 'joined' }); }
      return answers(path, request);
    };
    const harness = await startHarnessWith(async (path, request) => (path === '/sidebar'
      ? { headers: { 'content-type': 'text/html' }, body: parentPage } : withCors(await base(path, request))), () => fixture({ advanced: false, embedded: true }));
    const browser = await launcher.launch({ executablePath: engine === 'Chromium' ? chrome : undefined, headless: true });
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    const page = await browser.newPage({ viewport: { width: 1280, height: 1600 } });
    page.setDefaultTimeout(3_000);
    await page.goto(`${harness.url}/sidebar`, { waitUntil: 'load', timeout: 5_000 });
    const link = page.frameLocator('#frame').locator('[data-config-group="Voice"] .voice-central-wake-words a');
    await link.waitFor();
    return { page, link };
  }

  browserTest(`${engine}: in Panel Assistant's sidebar frame the wake words link asks the sidebar to open All panels Settings`, async (t) => {
    const { page, link } = await openInSidebar(t, ['panel-assistant-open-all']);
    assert.equal(await link.textContent(), 'Change in All panels');
    assert.equal(await link.getAttribute('href'), '/panel-assistant/all/settings');
    await link.click();
    await page.waitForFunction(() => window.__moved.length > 0);
    assert.deepEqual(await page.evaluate(() => window.__moved), ['/panel-assistant/all/settings']);
    assert.equal(new URL(page.url()).pathname, '/panel-assistant/all/settings');
    assert.equal(page.context().pages().length, 1);
  });

  browserTest(`${engine}: a sidebar that opens no All panels tab on request gets the link's own new tab`, async (t) => {
    const { page, link } = await openInSidebar(t, []);
    const popup = page.context().waitForEvent('page');
    await link.click();
    assert.equal(new URL((await popup).url()).pathname, '/panel-assistant/all/settings');
    assert.deepEqual(await page.evaluate(() => window.__moved), []);
    assert.equal(new URL(page.url()).pathname, '/sidebar');
  });

  browserTest(`${engine}: a press on the link still opens it when a late reply redraws the page meanwhile`, async (t) => {
    const radio = deferred();
    t.after(radio.resolve);
    const { page, link } = await openInSidebar(t, [], CENTRAL, undefined, radio.promise);
    const frame = page.frames()[1];
    const popup = page.context().waitForEvent('page', { timeout: 3_000 });
    popup.catch(() => {});
    await link.evaluate((node) => { window.__pressed = node; });
    await link.hover();
    await page.mouse.down();
    radio.resolve();
    // The page has read the reply that redraws every card.
    await frame.waitForFunction(() => window.ConfigurePage.radio?.present);
    await page.mouse.up();
    assert.equal(new URL((await popup).url()).pathname, '/panel-assistant/all/settings');
    // The redraw waited for the release, and is not lost.
    await frame.waitForFunction(() => !window.__pressed.isConnected);
  });

  browserTest(`${engine}: an open page shows Panel Assistant's latest wake words when Advanced is revealed`, async (t) => {
    let held = CENTRAL;
    const { page } = await openInSidebar(t, [], () => held);
    const frame = page.frameLocator('#frame');
    const names = frame.locator('[data-config-group="Voice"] .voice-central-names');
    assert.equal(await names.textContent(), 'Okay Nabu, Hey Jarvis, and Hey Pantry. ');

    held = { wake_words: ['alexa'], pipelines: {}, stop_word: false, missing: [] };
    await page.frames()[1].evaluate(() => window.cfgTab(true));
    await frame.locator('[data-config-group="Voice"] .voice-central-names', { hasText: 'Alexa. ' }).waitFor();
    assert.deepEqual(await frame.locator('[data-config-group="Voice"] .voice-central-pipeline, [data-config-group="Voice"] .voice-central-stop-word').evaluateAll((rows) =>
      rows.map((row) => [row.querySelector('.flabel').textContent.trim(), row.querySelector('.fctl').textContent.trim()])),
    [['Alexa', 'Preferred pipeline'], ['Stop word', 'Off']]);

    // Panel Assistant stops setting the words: the next draw gives the panel's own picker back.
    held = null;
    await page.frames()[1].evaluate(() => window.cfgTab(false));
    await frame.locator('[data-config-group="Voice"] .voice-wake-word-row').first().waitFor();
    assert.equal(await frame.locator('[data-config-group="Voice"] .voice-central-wake-words').count(), 0);
  });

  browserTest(`${engine}: a draw during an older wake-word read is followed by a read of the newer state`, async (t) => {
    let held = CENTRAL, reads = 0, gate = null, snapshotTaken = null;
    const hold = async () => {
      reads++;
      if (!gate) return;
      const release = gate;
      gate = null;
      snapshotTaken.resolve();
      await release.promise;
    };
    const { page } = await openInSidebar(t, [], () => held, hold);
    const frame = page.frameLocator('#frame');
    const inner = page.frames()[1];
    // Advanced, warm: the central pipeline rows are drawn from a settled read.
    await inner.evaluate(() => window.cfgTab(true));
    await frame.locator('[data-config-group="Voice"] .voice-central-stop-word').waitFor();
    await page.waitForTimeout(300);

    // Basic draws and reads; that read takes the old record and waits.
    const oldRead = deferred();
    gate = oldRead;
    snapshotTaken = deferred();
    await inner.evaluate(() => window.cfgTab(false));
    await snapshotTaken.promise;
    // Panel Assistant changes the record, then Advanced is revealed while the old read is still out.
    held = { wake_words: ['alexa'], pipelines: {}, stop_word: false, missing: [] };
    await inner.evaluate(() => window.cfgTab(true));
    const before = reads;
    oldRead.resolve();

    await frame.locator('[data-config-group="Voice"] .voice-central-names', { hasText: 'Alexa. ' }).waitFor();
    assert.ok(reads > before, 'a read follows the one the draw overlapped');
    assert.deepEqual(await frame.locator('[data-config-group="Voice"] .voice-central-pipeline').evaluateAll((rows) =>
      rows.map((row) => row.querySelector('.flabel').textContent.trim())), ['Alexa']);
  });

  browserTest(`${engine}: without central settings Basic keeps the picker and the advanced view adds the import and diagnostics`, async (t) => {
    const basic = await open(t, { central: null });
    await card(basic).locator('.voice-wake-word-row').nth(2).waitFor();
    assert.equal(await card(basic).locator('.voice-central-wake-words').count(), 0);
    assert.equal(await card(basic).locator('.voice-wake-word-import, .voice-wake-word-download, #voice-diagnostics').count(), 0);
    assert.equal(await card(basic).locator('.voice-tuning-row').count(), 1);

    const advanced = await open(t, { central: null, advanced: true });
    await card(advanced).locator('.voice-wake-word-import').waitFor();
    assert.equal(await card(advanced).locator('.voice-wake-word-download').count(), 1);
    assert.equal(await card(advanced).locator('#voice-diagnostics #voice-level-toggle').count(), 1);
    assert.equal(await card(advanced).locator('.voice-pipelines-picker').count(), 1);
    assert.equal(await card(advanced).locator('.voice-central-pipeline, .voice-central-stop-word').count(), 0);
  });
}

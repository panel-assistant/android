// A proximity setup the panel ended itself (no reading in 30 s, the setup screen closed, the sensor dropped
// out) must say why on the Configure card in the owner's language, not only "Setup cancelled". A Cancel the
// owner pressed has no reason and keeps its own line. The replies are the panel's own, captured from ProximityProfileCarryTest.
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
const scripts = ['configure-state', 'configure-view', 'configure-help', 'configure-controls', 'configure-brightness', 'configure-auto-sleep', 'configure-cards', 'configure-render', 'configure', 'proximity-learning'];

function page() {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
    <span id="hardened-approval-description"></span><span id="hardened-approval-conditional-description"></span>
    <button id="tab-basic"></button><button id="tab-adv"></button>
    <div id="cfg-status" class="muted"></div><div id="cfg-groups" class="cards"></div>
    <div id="proximity-learning-mount"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${scripts.map((name) => `<script src="/${name}.js"></script>`).join('')}
  </body></html>`;
}

async function harness(proximity) {
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(body); };
    if (path === '/' || path === '/configure') return send(page(), 'text/html');
    if (scripts.some((name) => path === `/${name}.js`)) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(JSON.stringify([{ key: 'a', label: 'A', group: 'Behaviour', type: 'BOOL', tier: 'BASIC', available: true }]));
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(JSON.stringify({ settings: {}, ha_expose: {}, ha_auth: { configured: false } }));
    if (path === '/api/v1/apps') return send(JSON.stringify({ apps: [] }));
    if (path === '/api/v1/config/home-dashboards') return send(JSON.stringify({ queried: true, items: [], default: { explicit: false, path: '' } }));
    if (path === '/api/v1/proximity') return send(JSON.stringify(proximity));
    if (path === '/api/v1/radio') return send(JSON.stringify({ present: false }));
    if (path === '/api/v1/config/discovery') return send('{}');
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, url: `http://127.0.0.1:${server.address().port}` };
}

const catalogue = JSON.parse(await readFile(join(root, 'i18n', 'en.json'), 'utf8'));
const cancelledText = catalogue.strings['configure.proximity.setup.stage.cancelled'].text;
const noReadingText = catalogue.strings['configure.proximity.setup.stage.no_reading'].text;
const failedText = catalogue.strings['configure.proximity.setup.stage.failed'].text;

// The panel's replies once each session ended, as ProximityProfileCarryTest's three sessions produce them.
const NO_READING_REPLY = {"wavePattern":null,"cueRemainingMs":0,"session":{"kind":"calibration","active":false,"message":"The proximity sensor sent no reading in 30 seconds. Check that nothing covers it, such as tape, film or a case over the edge of the screen, then start setup again. If it still shows no reading, restart the panel. Your previous calibration is unchanged."},"canTest":false,"learning":"source_unavailable","source":"standard","mode":"ranged","canTeach":true,"presenceMode":"manual","acceptedGestures":0,"presenceReady":false,"ready":false,"signalMode":"ranged","calibrationDriftUnsafe":false,"canCalibrate":true,"near":null,"sessionActive":false,"presenceSupported":true,"polarity":"near_is_lower","requiredGestures":3,"phase":"source_unavailable","cueDurationMs":0,"endCode":"no_reading","endReason":"The proximity sensor sent no reading in 30 seconds. Check that nothing covers it, such as tape, film or a case over the edge of the screen, then start setup again. If it still shows no reading, restart the panel. Your previous calibration is unchanged.","level":null,"calibrationReadFailed":false,"remainingSeconds":270,"health":"source_unavailable","canSave":false,"raw":null,"waveSupported":false,"sessionId":"aa39c137-8830-44c8-b138-1de17d29e498","profileDefaultAvailable":true,"message":"The proximity sensor sent no reading in 30 seconds. Check that nothing covers it, such as tape, film or a case over the edge of the screen, then start setup again. If it still shows no reading, restart the panel. Your previous calibration is unchanged.","rangedEligible":true,"calibrationSource":"profile","waveStatus":"not_distinguishable","cue":"prepare","touchLearning":{"ready":false,"seenTouches":0,"unseenTouches":0},"stage":"cancelled","age_s":null,"wakeReady":false,"present":true,"presenceStatus":"validated"};
const PRESSED_REPLY = {"wavePattern":null,"cueRemainingMs":0,"session":{"kind":"calibration","active":false,"message":"Setup cancelled. Your previous calibration is unchanged."},"canTest":false,"learning":"source_unavailable","source":"standard","mode":"ranged","canTeach":true,"presenceMode":"manual","acceptedGestures":0,"presenceReady":false,"ready":false,"signalMode":"ranged","calibrationDriftUnsafe":false,"canCalibrate":true,"near":null,"sessionActive":false,"presenceSupported":true,"polarity":"near_is_lower","requiredGestures":3,"phase":"source_unavailable","cueDurationMs":0,"endCode":"","endReason":"","level":null,"calibrationReadFailed":false,"remainingSeconds":300,"health":"source_unavailable","canSave":false,"raw":null,"waveSupported":false,"sessionId":"d081c07f-eab0-4689-af53-a49100ad170c","profileDefaultAvailable":true,"message":"Setup cancelled. Your previous calibration is unchanged.","rangedEligible":true,"calibrationSource":"profile","waveStatus":"not_distinguishable","cue":"prepare","touchLearning":{"ready":false,"seenTouches":0,"unseenTouches":0},"stage":"cancelled","age_s":null,"wakeReady":false,"present":true,"presenceStatus":"validated"};
const LOST_REPLY = {"wavePattern":null,"cueRemainingMs":0,"session":{"kind":"calibration","active":false,"message":"The proximity sensor sent a reading the panel could not use, so setup stopped. Your previous settings are unchanged. Start setup again; if it stops again, restart the panel."},"canTest":false,"learning":"source_unavailable","source":"standard","mode":"ranged","canTeach":true,"presenceMode":"manual","acceptedGestures":0,"presenceReady":false,"ready":false,"signalMode":"ranged","calibrationDriftUnsafe":false,"canCalibrate":true,"near":null,"sessionActive":false,"presenceSupported":true,"polarity":"near_is_lower","requiredGestures":3,"phase":"source_unavailable","cueDurationMs":0,"endCode":"failed","endReason":"The proximity sensor sent a reading the panel could not use, so setup stopped. Your previous settings are unchanged. Start setup again; if it stops again, restart the panel.","level":null,"calibrationReadFailed":false,"remainingSeconds":300,"health":"source_unavailable","canSave":false,"raw":null,"waveSupported":false,"sessionId":"2741836c-d7a9-4c95-b406-e0f218230761","profileDefaultAvailable":true,"message":"The proximity sensor sent a reading the panel could not use, so setup stopped. Your previous settings are unchanged. Start setup again; if it stops again, restart the panel.","rangedEligible":true,"calibrationSource":"profile","waveStatus":"not_distinguishable","cue":"prepare","touchLearning":{"ready":false,"seenTouches":0,"unseenTouches":0},"stage":"failed","age_s":null,"wakeReady":false,"present":true,"presenceStatus":"validated"};

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
const cases = [
  { name: 'the 30 s no-reading stop', reply: NO_READING_REPLY, text: noReadingText },
  { name: 'a sensor that dropped out', reply: LOST_REPLY, text: failedText },
  { name: 'a Cancel the owner pressed', reply: PRESSED_REPLY, text: cancelledText },
  { name: 'a failure from a panel without the field', reply: { ...LOST_REPLY, endCode: undefined }, text: failedText },
];

for (const engine of engines) for (const c of cases) {
  (engine.available ? test : test.skip)(`${engine.name}: ${c.name} says why in the owner's language`, async (t) => {
    const h = await harness(c.reply);
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const p = await browser.newPage({ viewport: { width: 390, height: 844 } });
    const errors = [];
    p.on('pageerror', (e) => errors.push(e.message));
    // Text written into a line of the card after it became a live region, which is what a screen reader speaks.
    await p.addInitScript(() => {
      const live = new Set(); window.spoken = [];
      new MutationObserver((records) => records.forEach(({ type, target }) => {
        if (type === 'attributes') live.add(target);
        else if (live.has(target)) window.spoken.push(target.textContent);
      })).observe(document, { subtree: true, childList: true, attributes: true, attributeFilter: ['role'] });
    });
    await p.goto(`${h.url}/configure`);
    const evidence = p.locator('#cfg-proximity-learning .prox-learning-evidence');
    await assert.doesNotReject(p.waitForFunction(() => document.querySelector('#cfg-proximity-learning .prox-learning-evidence')?.textContent, null, { timeout: 5000 }));
    assert.equal(await evidence.textContent(), c.text);
    assert.equal(await evidence.getAttribute('role'), 'status', 'later changes are announced');
    assert.deepEqual(await p.evaluate(() => window.spoken), [], 'opening the page announces nothing');
    assert.equal(await evidence.getAttribute('lang'), null);
    assert.equal(await p.locator('#cfg-proximity-learning button').first().isDisabled(), false, 'setup can be started again');
    // The long reason wraps inside the card at phone width: nothing clipped, no sideways scroll.
    const fit = await p.evaluate(() => {
      const card = document.getElementById('cfg-proximity-learning'), line = card.querySelector('.prox-learning-evidence');
      const c = card.getBoundingClientRect(), l = line.getBoundingClientRect();
      return { inside: l.left >= c.left - 0.5 && l.right <= c.right + 0.5 && l.bottom <= c.bottom + 0.5,
        unclipped: line.scrollWidth <= line.clientWidth && line.scrollHeight <= line.clientHeight + 1,
        page: document.documentElement.scrollWidth <= window.innerWidth };
    });
    assert.deepEqual(fit, { inside: true, unclipped: true, page: true });
    assert.deepEqual(errors, []);
  });
}

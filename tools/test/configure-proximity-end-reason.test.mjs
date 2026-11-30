// A proximity setup the panel ended itself (no reading in 30 s, the setup screen closed, the sensor dropped
// out) must say why on the Configure card, not only "Setup cancelled". A Cancel the owner pressed has no
// reason and keeps the translated line. The field shape is the panel's `/api/v1/proximity` reply, pinned on
// the Kotlin side by ProximityCalibrationRuntimeTest.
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
const NO_READING = 'The proximity sensor sent no reading in 30 seconds. Check that nothing covers it, such as tape, film or a case over the edge of the screen, then start setup again. If it still shows no reading, restart the panel. Your previous calibration is unchanged.';
const LOST = 'Sensor timing was invalid. Your previous calibration is unchanged.';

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
const failedText = catalogue.strings['configure.proximity.setup.stage.failed'].text;

// What the panel replies once a session has ended: idle, phase back to calibration_required.
function ended(stage, endReason) {
  return { present: true, phase: 'calibration_required', learning: 'calibration_required', stage, sessionId: 'a', sessionActive: false,
    session: { active: false, kind: 'calibration', message: endReason || 'Setup cancelled. Your previous calibration is unchanged.' },
    message: endReason || 'Setup cancelled. Your previous calibration is unchanged.', endReason, health: 'healthy', canCalibrate: true };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
const cases = [
  { name: 'the 30 s no-reading stop', reply: ended('cancelled', NO_READING), text: NO_READING, lang: 'en' },
  { name: 'a sensor that dropped out', reply: ended('failed', LOST), text: LOST, lang: 'en' },
  { name: 'a Cancel the owner pressed', reply: ended('cancelled', ''), text: cancelledText, lang: null },
  { name: 'a failure from a panel without the field', reply: { ...ended('failed', ''), endReason: undefined }, text: failedText, lang: null },
];

for (const engine of engines) for (const c of cases) {
  (engine.available ? test : test.skip)(`${engine.name}: ${c.name} shows ${c.lang ? 'the panel\'s reason' : 'the translated line'}`, async (t) => {
    const h = await harness(c.reply);
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const p = await browser.newPage({ viewport: { width: 390, height: 844 } });
    const errors = [];
    p.on('pageerror', (e) => errors.push(e.message));
    await p.goto(`${h.url}/configure`);
    const evidence = p.locator('#cfg-proximity-learning .prox-learning-evidence');
    await assert.doesNotReject(p.waitForFunction(() => document.querySelector('#cfg-proximity-learning .prox-learning-evidence')?.textContent, null, { timeout: 5000 }));
    assert.equal(await evidence.textContent(), c.text);
    assert.equal(await evidence.getAttribute('lang'), c.lang);
    assert.equal(await p.locator('#cfg-proximity-learning button').first().isDisabled(), false, 'setup can be started again');
    assert.deepEqual(errors, []);
  });
}

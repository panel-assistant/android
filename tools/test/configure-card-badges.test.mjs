// Configure cards carry no maturity badge; render through production scripts, CSS and localized catalogues.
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

function page(projection) {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge(projection)}</head><body><div class="wrap">
    <span id="hardened-approval-description"></span><span id="hardened-approval-conditional-description"></span>
    <div id="cfg-tools" class="cfg-tools" data-app-version="9.9.9-rc1"><input id="cfg-filter" class="cfg-filter" type="search"><div class="seg" role="radiogroup"><label><input type="radio" name="cfg-tier" id="tier-basic" value="basic" checked>Basic</label><label><input type="radio" name="cfg-tier" id="tier-adv" value="advanced">Advanced</label></div><label class="cfg-desc-switch"><input type="checkbox" id="cfg-desc" checked><span class="toggle"></span>Descriptions</label><span id="cfg-count" class="muted cfg-count"></span></div>
    <div id="cfg-status" class="muted"></div>
    <div id="cfg-groups" class="cards" data-card-size-page="configure" data-card-size-epoch="1" data-card-size-restore="1"></div>
    <div id="proximity-learning-mount"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <div id="cfg-help" class="cfg-help" popover="manual" role="dialog"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" class="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more">More on the website</a></div></div>
    </div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    <script src="/card-size-memory.js"></script><script src="/configure-state.js"></script><script src="/configure-view.js"></script><script src="/configure-help.js"></script><script src="/configure-controls.js"></script><script src="/configure-brightness.js"></script><script src="/configure-auto-sleep.js"></script><script src="/configure-cards.js"></script><script src="/configure-render.js"></script><script src="/configure.js"></script>
  </body></html>`;
}

const SCHEMA = [
  { key: 'display_test', label: 'Display setting', group: 'Display', tier: 'BASIC', type: 'BOOL', available: true, summary: 'Display setting.', help: 'Display help.' },
  { key: 'voice_enabled', label: 'Voice assistant', group: 'Voice', tier: 'BASIC', type: 'BOOL', available: true, summary: 'Voice setting.', help: 'Voice help.' },
];

async function harness(locale) {
  const projection = JSON.parse(await readFile(join(root, "i18n", `${locale}.json`), "utf8"));
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(body); };
    if (path === '/') return send(page(projection), 'text/html');
    if (['/i18n.js', '/configure-state.js', '/configure-view.js', '/configure-help.js', '/configure-controls.js', '/configure-brightness.js', '/configure-auto-sleep.js', '/configure-cards.js', '/configure-render.js', '/configure.js', '/card-size-memory.js'].includes(path)) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(JSON.stringify(SCHEMA));
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(JSON.stringify({ settings: Object.fromEntries(SCHEMA.map((f) => [f.key, 'false'])), ha_expose: {}, ha_auth: { configured: false } }));
    if (path === '/api/v1/apps') return send(JSON.stringify({ apps: [] }));
    if (['/api/v1/radio', '/api/v1/proximity'].includes(path)) return send(JSON.stringify({ present: false }));
    if (path === '/api/v1/config/discovery' || path === '/api/v1/config/home-dashboards') return send('{}');
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, projection, url: `http://127.0.0.1:${server.address().port}` };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
const LOCALES = ['en', 'de', 'es', 'fr', 'it', 'nl', 'pl', 'uk', 'cs', 'pt-BR', 'zh-Hans'];
for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;
  engineTest(`${engine.name} 390px: no Configure card carries a maturity badge`, async (t) => {
    const browser = await engine.type.launch(engine.launch);
    t.after(() => browser.close());
    for (const locale of LOCALES) {
      const h = await harness(locale);
      const p = await browser.newPage({ viewport: { width: 390, height: 844 } });
      try {
        await p.goto(h.url);
        await p.locator('#cfg-voice_enabled').waitFor();
        assert.equal(await p.locator('[data-config-group="Display"] h2').count(), 1, `${locale}: Display card rendered`);
        assert.equal(await p.locator('[data-config-group="Voice"] h2').count(), 1, `${locale}: Voice card rendered`);
        assert.equal(await p.locator('[data-config-group] h2 .pill').count(), 0, `${locale}: no card heading has a badge`);
      } finally {
        await p.close();
        await new Promise((resolve) => h.server.close(resolve));
      }
    }
  });
}

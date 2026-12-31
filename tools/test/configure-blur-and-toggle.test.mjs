import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const scripts = ['configure-state','configure-view','configure-help','configure-controls','configure-brightness',
  'configure-auto-sleep','configure-cards','configure-render','configure-voice-tuning','configure'];
const markup = `<!doctype html><html lang="en"><head><meta charset="utf-8">
  <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body data-ui-socket="ui">
  <button id="tab-basic"></button><button id="tab-adv"></button><input id="cfg-filter">
  <div id="cfg-status"></div><div id="cfg-groups" class="cards"></div><div id="cfg-msg" role="status"></div>
  <script>window.CardColumnAlignment={attach:()=>()=>{}};
    localStorage.setItem('ha-paneld.configure.view.v1','{"advanced":true}')</script>
  ${scripts.map(s => `<script src="/${s}.js"></script>`).join('')}</body></html>`;

async function until(check) {
  for (let i = 0; i < 200 && !check(); ++i) await new Promise(resolve => setTimeout(resolve, 20));
  assert.ok(check(), String(check));
}

const field = (key, label, group, extra = {}) => ({key, label, group, type:'BOOL', tier:'BASIC', available:true, ...extra});

async function mount(browser, settings, edge) {
  const page = await browser.newPage();
  page.setDefaultTimeout(5000);
  await page.clock.install();
  await page.route('http://panel.test/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/') return route.fulfill({contentType:'text/html', body:markup});
    if (/^\/(?:configure[-\w]*\.js|info\.css)$/.test(path))
      return route.fulfill({path:new URL('../../app/src/main/assets' + path, import.meta.url).pathname});
    return route.fulfill({json:{}});
  });
  await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
    const m = JSON.parse(raw);
    const send = data => socket.send(JSON.stringify(data));
    const done = (result = {}, outcome = 'applied', extra = {}) => send({command_id:m.command_id, outcome, result, ...extra});
    const state = {settings, ha_auth:{configured:false}, ha_expose:{}, apply_pending:{}, apply_stalled:[], renderer_pending:[]};
    if (m.op === 'config.schema') return done(edge.schema || schema);
    if (m.op === 'config') return done(state);
    if (m.op === 'apps') return done({apps:[]});
    if (m.op === 'config.home_dashboards') return done({items:[], queried:true, default:{explicit:false, path:''}});
    if (m.op === 'subscribe') {
      done({subscription:m.command_id});
      const push = value => send({subscription:m.command_id, observations:[{state:'known', value}]});
      if (edge.subscribe?.(m.args.family, push, m.command_id, state)) return;
      if (m.args.family === 'config') return push(state);
      if (m.args.family === 'microphone') return push({presence:'proven', check:'not_run', muted:false});
      return push({present:false});
    }
    if (edge.request(m, done)) return;
    done();
  }));
  await page.goto('http://panel.test/');
  return page;
}

const schema = [
  field('panel_id','Panel ID','Identity',{type:'STRING', maxLength:63}),
  field('dashboard_fullscreen','Fullscreen','Dashboard'),
];
const languageSchema = [
  field('ui_language','Interface language','System',{type:'ENUM', options:['auto','de'], optionLabels:['Automatic','Deutsch']}),
  ...['one','two','three'].map(key => field(key, key, 'Dashboard')),
];

for (const engine of [chromium, webkit]) test(engine.name() + ' Clicking another setting to finish a text edit saves both', async t => {
  const browser = await engine.launch(engine === chromium ? {executablePath:process.env.CHROME || '/usr/bin/chromium', args:['--no-sandbox']} : {});
  t.after(() => browser.close());
  async function edit(waitForFirst) {
    const settings = {panel_id:'test_panel', dashboard_fullscreen:false, dashboard_package:'builtin'};
    let saving = false, accepted = 0;
    const attempted = [], refused = [];
    const page = await mount(browser, settings, {
      request(m, done) {
        if (m.op !== 'settings') return false;
        attempted.push(m.settings);
        // Model the one mutation ticket in DirectConfigPost, including its operation-busy reply.
        if (saving) {
          refused.push(m.settings);
          done({ok:false, status:'operation-busy', applied:[], pending:[], rejected:[],
            message:'Another panel operation is in progress. Wait for it to finish, then save again.'},
            'refused', {status:409, code:'not_commandable'});
        } else {
          saving = true;
          setTimeout(() => {
            Object.assign(settings, m.settings);
            saving = false;
            ++accepted;
            done({ok:true, status:'saved', applied:Object.keys(m.settings), pending:[], rejected:[]});
          }, 550);
        }
        return true;
      },
    });
    const input = page.locator('#cfg-panel_id input');
    const toggle = page.locator('#cfg-dashboard_fullscreen [role=switch]');
    await input.fill('test_panel_new');
    assert.equal(attempted.length, 0);
    if (waitForFirst) {
      await input.press('Tab');
      await until(() => accepted === 1);
    }
    await toggle.click();
    await until(() => attempted.length >= 2 && !saving);
    assert.deepEqual(attempted.slice(0,2).map(m => Object.keys(m)), [['panel_id'],['dashboard_fullscreen']]);
    if (refused.length) {
      const row = page.locator('#cfg-dashboard_fullscreen .cfg-row-message');
      await row.waitFor();
      assert.match(await row.textContent(), /Not saved/);
      assert.equal(await toggle.getAttribute('aria-checked'), 'false', 'busy response restored the switch');
    }
    await page.reload();
    await input.waitFor();
    const saved = [await input.inputValue(), await toggle.getAttribute('aria-checked')];
    await page.close();
    return {saved, refused};
  }
  const control = await edit(true);
  assert.deepEqual(control.saved, ['test_panel_new','true']);
  const quick = await edit(false);
  assert.deepEqual(quick.saved, control.saved, 'after reload, refused ' + JSON.stringify(quick.refused));
});

for (const engine of [chromium, webkit]) test(engine.name() + ' A new language waits for every change made since', async t => {
  const browser = await engine.launch(engine === chromium ? {executablePath:process.env.CHROME || '/usr/bin/chromium', args:['--no-sandbox']} : {});
  t.after(() => browser.close());
  const settings = {ui_language:'auto', one:false, two:false, three:false, dashboard_package:'builtin'};
  const waiting = [];
  const page = await mount(browser, settings, {schema:languageSchema, request(m, done) {
    if (m.op !== 'settings') return false;
    waiting.push(() => {
      Object.assign(settings, m.settings);
      done({ok:true, status:'saved', applied:Object.keys(m.settings), pending:[], rejected:[]});
    });
    return true;
  }});
  const answerNext = async () => { await until(() => waiting.length === 1); waiting.shift()(); };
  const flip = key => page.locator(`#cfg-${key} [role=switch]`).click();
  await page.locator('#cfg-ui_language select').selectOption('de');
  await flip('one');
  await page.evaluate(() => { window.beforeReload = true; });
  await answerNext();
  await until(() => waiting.length === 1);
  await flip('two');
  await flip('three');
  for (let i = 0; i < 3; ++i) await answerNext();
  await page.waitForFunction(() => !window.beforeReload && document.getElementById('cfg-three'));
  assert.deepEqual(settings, {ui_language:'de', one:'true', two:'true', three:'true', dashboard_package:'builtin'});
});

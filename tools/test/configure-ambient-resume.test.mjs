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
    if (m.op === 'config.schema') return done(schema);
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

async function hide(page, hidden) {
  await page.evaluate(hidden => {
    Object.defineProperty(document, 'hidden', {configurable:true, value:hidden});
    document.dispatchEvent(new Event('visibilitychange'));
  }, hidden);
}

const schema = [
  field('auto_brightness','Auto brightness','Display'),
  field('auto_brightness_ha_entity','Ambient source','Display',{type:'STRING', picker:'ha_illuminance', tier:'ADVANCED'}),
];

for (const engine of [chromium, webkit]) test(engine.name() + ' Auto brightness recovers after a lost initial reading', async t => {
  const browser = await engine.launch(engine === chromium ? {executablePath:process.env.CHROME || '/usr/bin/chromium', args:['--no-sandbox']} : {});
  t.after(() => browser.close());
  async function enable(failFirst) {
    const settings = {auto_brightness:'false', auto_brightness_ha_entity:'', dashboard_package:'builtin'};
    let reads = 0, subscriptions = 0;
    const writes = [];
    const page = await mount(browser, settings, {
      subscribe(family) { if (family === 'config') ++subscriptions; },
      request(m, done) {
        if (m.op === 'auto_brightness') {
          ++reads;
          if (failFirst && reads === 1) done({}, 'failed', {code:'failed'});
          else done({available:true, localSourcePresent:true, sourceAvailable:true, latestLux:42});
        } else if (m.op === 'auto_brightness.history') done({points:[]});
        else if (m.op === 'settings') {
          writes.push(m.settings);
          done({ok:true, status:'saved', applied:Object.keys(m.settings), pending:[], rejected:[]});
        } else return false;
        return true;
      },
    });
    const toggle = page.locator('#cfg-auto_brightness [role=switch]');
    const placeholder = failFirst ? 'Select a Home Assistant illuminance sensor' : 'Panel ambient light sensor';
    await page.locator('#cfg-auto_brightness_ha_entity input[placeholder="' + placeholder + '"]').waitFor();
    assert.equal(await toggle.getAttribute('aria-disabled'), String(failFirst));
    const before = subscriptions;
    await hide(page, true);
    await hide(page, false);
    await until(() => subscriptions > before);
    await page.clock.fastForward(310000);
    const disabled = await toggle.getAttribute('aria-disabled');
    await toggle.press('Enter');
    if (await toggle.getAttribute('aria-checked') === 'true') await until(() => writes.length > 0);
    await page.close();
    return {reads, writes, disabled};
  }
  const healthy = await enable(false);
  assert.equal(String(healthy.writes[0].auto_brightness), 'true');
  const resumed = await enable(true);
  assert.deepEqual([resumed.disabled,resumed.writes], ['false',healthy.writes], 'after recovery and five minutes, status reads = ' + resumed.reads);
});

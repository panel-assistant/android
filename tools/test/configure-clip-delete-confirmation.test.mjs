// Delete all asks about the clips Home Assistant holds at that moment, not the number read when the page was drawn.
import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const scripts = ['configure-state','configure-view','configure-help','configure-controls','configure-brightness',
  'configure-auto-sleep','configure-cards','configure-render','configure-voice-tuning','configure'];
const markup = `<!doctype html><html lang="en"><head><meta charset="utf-8">
  <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body data-embedded data-ui-relay>
  <button id="tab-basic"></button><button id="tab-adv"></button><input id="cfg-filter">
  <div id="cfg-status"></div><div id="cfg-groups" class="cards"></div><div id="cfg-msg" role="status"></div>
  <script>window.CardColumnAlignment={attach:()=>()=>{}};
    localStorage.setItem('ha-paneld.configure.view.v1','{"advanced":false}')</script>
  ${scripts.map(s => `<script src="/${s}.js"></script>`).join('')}</body></html>`;

async function until(check) {
  for (let i = 0; i < 200 && !check(); ++i) await new Promise(resolve => setTimeout(resolve, 20));
  assert.ok(check(), String(check));
}

const field = (key, label, group, extra = {}) => ({key, label, group, type:'BOOL', tier:'BASIC', available:true, ...extra});

async function mount(browser, settings, edge) {
  const page = await browser.newPage();
  page.setDefaultTimeout(5000);
  await page.route('http://panel.test/**', route => {
    const path = new URL(route.request().url()).pathname;
    if (path === '/sidebar') return route.fulfill({contentType:'text/html', body:`<!doctype html>
      <script>addEventListener('message', async event => {
        if (event.data.type !== 'panel-assistant-ui') return;
        for (const frame of await relay(event.data.frame)) {
          event.source.postMessage({type:event.data.type, frame}, location.origin);
        }
      })</script><iframe src="/" width="1050" height="680"></iframe>`});
    if (path === '/') return route.fulfill({contentType:'text/html', body:markup});
    if (/^\/(?:configure[-\w]*\.js|info\.css)$/.test(path))
      return route.fulfill({path:new URL('../../app/src/main/assets' + path, import.meta.url).pathname});
    return route.fulfill({json:{}});
  });
  await page.exposeFunction('relay', async m => {
    const replies = [];
    const send = data => { replies.push(data); return replies; };
    const done = (result = {}, outcome = 'applied', extra = {}) => send({command_id:m.command_id, outcome, result, ...extra});
    const state = {settings, ha_auth:{configured:false}, ha_expose:{}, apply_pending:{}, apply_stalled:[], renderer_pending:[]};
    if (m.op === 'config.schema') return done(schema);
    if (m.op === 'config') return done(state);
    if (m.op === 'apps') return done({apps:[]});
    if (m.op === 'config.home_dashboards') return done({items:[], queried:true, default:{explicit:false, path:''}});
    if (m.op === 'subscribe') {
      done({subscription:m.command_id});
      const push = value => send({subscription:m.command_id, observations:[{state:'known', value}]});

      if (m.args.family === 'config') return push(state);
      if (m.args.family === 'microphone') return push({presence:'proven', check:'not_run', muted:false, wake_clips:{available:true, until:0, collecting:false, queued:0, max:25, paused:null, last_handover:null}});
      return push({present:false});
    }
    if (!edge.request(m, done)) done();
    await edge.held?.(m);
    return replies;
  });
  await page.goto('http://panel.test/sidebar');
  return page;
}

const schema = [
  field('voice_enabled','Voice assistant','Voice'),
  field('voice_wake_clips_until','Keep wake clips','Voice',{type:'LONG',tier:'ADVANCED',picker:'voice_wake_clips'}),
];
const clip = n => ({
  clip:String(n).padStart(32,'0'), recorded_at:new Date(Date.UTC(2026,11,2,10,n)).toISOString(),
  wake_word:'alpha', phrase:'Alpha', score:0.97, cutoff:0.9, command_followed:false,
});

for (const engine of [chromium, webkit]) test(engine.name() + ' Delete all names the number of recordings it covers', async t => {
  const browser = await engine.launch(engine === chromium ? {executablePath:process.env.CHROME || '/usr/bin/chromium', args:['--no-sandbox']} : {});
  t.after(() => browser.close());
  async function confirm(newArrival, failedRead = false) {
    const clips = [1,2,3,4,5].map(clip);
    let request, count, question, unreadable = false;
    const page = await mount(browser, {voice_enabled:'true', voice_wake_clips_until:'0', dashboard_package:'builtin'}, {
      request(m, done) {
        if (m.op === 'voice.wake_clips.list') {
          if (unreadable) return done({}, 'failed');
          done({count:clips.length, bytes:clips.length*96044, clips:clips.slice().reverse().slice(0,m.args.limit)});
        } else if (m.op === 'voice.wake_clips.delete') {
          // Inspect scope at receipt. No clip is ever actually removed.
          request = m.args;
          count = clips.length;
          done({deleted:0});
        } else return false;
        return true;
      },
    });
    const panel = page.frameLocator('iframe');
    await panel.locator('[data-config-group="Voice"] .cfg-more').click();
    await panel.getByText('5 in Home Assistant').waitFor();
    assert.equal(await panel.getByRole('button', {name:'Play', exact:true}).count(), 5);
    if (newArrival) clips.push(clip(6));
    unreadable = failedRead;
    page.on('dialog', async dialog => {
      question = dialog.message();
      await dialog.accept();
    });
    await panel.getByRole('button', {name:'Delete all', exact:true}).click();
    if (failedRead) {
      await panel.getByText('The wake clips could not be read from Home Assistant.').waitFor();
      await page.close();
      return {question, request};
    }
    await until(() => request);
    assert.deepEqual(request, {all:true});
    await page.close();
    return {question, count};
  }
  for (const newArrival of [false,true]) {
    const {question,count} = await confirm(newArrival);
    assert.equal(question, 'Delete all ' + count + ' wake clips of this panel from Home Assistant?',
      'unrestricted all:true received with ' + count + ' clips');
  }
  assert.deepEqual(await confirm(false, true), {question:undefined, request:undefined},
    'a list that cannot be read is neither asked about nor deleted');
});

for (const engine of [chromium, webkit]) test(engine.name() + ' Delete all never asks with a list whose reading began before it was pressed', async t => {
  const browser = await engine.launch(engine === chromium ? {executablePath:process.env.CHROME || '/usr/bin/chromium', args:['--no-sandbox']} : {});
  t.after(() => browser.close());
  const clips = [1,2,3,4,5,6].map(clip), questions = [];
  let request, hold = false, release;
  const page = await mount(browser, {voice_enabled:'true', voice_wake_clips_until:'0', dashboard_package:'builtin'}, {
    request(m, done) {
      if (m.op === 'voice.wake_clips.list') done({count:clips.length, bytes:0, clips:clips.slice().reverse().slice(0,m.args.limit)});
      else if (m.op === 'voice.wake_clips.delete') { request = {...m.args, count:clips.length}; done({deleted:0}); }
      else return false;
      return true;
    },
    // The answer already holds the clips there were when it was asked for.
    held: m => m.op === 'voice.wake_clips.list' && hold ? new Promise(resolve => { release = resolve; }) : null,
  });
  page.on('dialog', dialog => { questions.push(dialog.message()); return dialog.accept(); });
  const panel = page.frameLocator('iframe');
  const deleteAll = panel.getByRole('button', {name:'Delete all', exact:true});
  await panel.locator('[data-config-group="Voice"] .cfg-more').click();
  await panel.getByText('6 in Home Assistant').waitFor();
  hold = true;
  await panel.getByRole('button', {name:'Show 1 older clips', exact:true}).click();
  await until(() => release);
  clips.push(clip(7));
  await deleteAll.evaluate(button => button.click());
  hold = false;
  release();
  await panel.locator('[data-clip="' + clip(1).clip + '"]').waitFor();
  await deleteAll.click();
  await until(() => request);
  assert.deepEqual(questions, ['Delete all 7 wake clips of this panel from Home Assistant?']);
  assert.deepEqual(request, {all:true, count:7});
});

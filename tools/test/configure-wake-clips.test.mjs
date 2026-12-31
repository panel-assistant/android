// Keep wake clips on the panel's own Configure page: a menu of end times, the status lines at the top of the
// Voice card while clips are kept (and why saving is paused), the queue on this panel and no clip list. Opened from
// another device, where the panel refuses a change to an owner-only setting, that row and REST API are read-only.
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { chrome, json, startHarness as startHarnessWith } from './fixtures/browser-harness.mjs';
import { tabTo } from './fixtures/keyboard.mjs';

// In the sidebar the clip ops go to Panel Assistant, which answers them itself; the stub records them.
const RELAY_STUB = (stored) => `<script>window.wakeClipOps=[];window.played=[];(function(){var real=window.PaneldTransport.request;
  var RealAudio=window.Audio;window.Audio=function(src){window.played.push(src);return new RealAudio(src);};
  var clips=[];for(var n=0;n<${stored};n++)clips.push({clip:("0000000000000000000000000000000"+n.toString(16)).slice(-32),recorded_at:new Date(Date.UTC(2026,11,3,14,n)).toISOString(),wake_word:"okay_nabu",phrase:"Okay Nabu",score:0.97,cutoff:0.9,command_followed:n%2===0});
  window.addClip=function(){var n=clips.length;clips.push({clip:("0000000000000000000000000000000"+n.toString(16)).slice(-32),recorded_at:new Date(Date.UTC(2026,11,3,14,n)).toISOString(),wake_word:"okay_nabu",phrase:"Okay Nabu",score:0.97,cutoff:0.9,command_followed:true});};
  window.PaneldTransport.request=function(op,args){
    if(op.indexOf("voice.wake_clips.")!==0)return real.apply(this,arguments);
    window.wakeClipOps.push([op,JSON.stringify(args||{})]);
    var r={};
    if(op==="voice.wake_clips.list")r={count:clips.length,bytes:clips.length*96044,clips:clips.slice().reverse().slice(0,(args&&args.limit)||50)};
    if(op==="voice.wake_clips.get")r={clip:args.clip,url:"/api/panel_assistant/wake_clips/e/"+args.clip+"?authSig=x"};
    if(op==="voice.wake_clips.delete")r={deleted:1};
    if(op==="voice.wake_clips.download")r={url:"#download"};
    return Promise.resolve({outcome:"applied",result:r});
  };})();</script>`;

function fixture(embedded = false, clipCount = 7, strings = {}, advanced = true, extra = '') {
  const stored = `<script>try{localStorage.setItem('ha-paneld.configure.view.v1',${JSON.stringify(JSON.stringify({ advanced }))})}catch(e){}</script>`;
  return () => `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge({ locale: 'en', strings })}</head><body>
    ${embedded ? '<script>document.body.setAttribute("data-embedded","")</script>' + RELAY_STUB(clipCount) : ''}${extra && `<script>${extra}</script>`}
    <button id="tab-basic"></button><button id="tab-adv"></button>
    <p id="cfg-msg"></p><p id="cfg-status"></p><div id="cfg-groups"></div>
    <div id="proximity-learning-mount"></div><div id="savebar" hidden><button id="savebtn"></button></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${stored}<script src="/configure-state.js"></script><script src="/configure-view.js"></script><script src="/configure-help.js"></script><script src="/configure-controls.js"></script><script src="/configure-brightness.js"></script><script src="/configure-auto-sleep.js"></script><script src="/configure-cards.js"></script><script src="/configure-render.js"></script><script src="/configure.js"></script><script src="/proximity-learning.js"></script>
  </body></html>`;
}

const SCHEMA = [
  { key: 'voice_enabled', type: 'BOOL', group: 'Voice', tier: 'BASIC', available: true, label: 'Voice assistant', summary: 'Listen.' },
  { key: 'voice_wake_clips_until', type: 'LONG', group: 'Voice', tier: 'ADVANCED', available: true, picker: 'voice_wake_clips',
    label: 'Keep wake clips', summary: 'Saves the 3 seconds before each wake in Home Assistant, to hear what set it off.' },
];

async function body(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

const ELSEWHERE = "Change this on the panel itself, or on this panel's Configure page in Panel Assistant.";

// [locked] is the schema's answer for a viewer the panel refuses; [refuse] is the panel refusing a save anyway.
async function open(t, { until, clips, embedded = false, stored = 7, launcher = chromium, locked = false, refuse = false, strings = {}, advanced = true, extra = '' }) {
  const posts = [];
  const relayed = [];
  const harness = await startHarnessWith(async (path, request) => {
    if (path === '/api/v1/config/schema') {
      return json(SCHEMA.map((f) => ({ ...f, lockedForViewer: locked })).concat({ key: 'rest_api', type: 'BOOL', group: 'System', tier: 'ADVANCED',
        available: true, label: 'REST API', summary: "The panel's HTTP API for your own scripts.", lockedForViewer: locked }));
    }
    if (path === '/api/v1/config') {
      if (request.method === 'POST') {
        const text = await body(request);
        posts.push(text.trim().startsWith('{') ? JSON.parse(text) : Object.fromEntries(new URLSearchParams(text)));
        return refuse ? json({ ok: false, error: 'owner-only-setting', rejected: Object.keys(posts.at(-1)) }, 403) : json({});
      }
      return json({ settings: { voice_enabled: 'true', voice_wake_clips_until: String(until), rest_api: 'true' }, ha_expose: {}, ha_auth: {} });
    }
    if (path === '/api/v1/voice/microphone' && clips?.down) return json({ error: 'gone' }, 500);
    if (path === '/api/v1/voice/microphone') return json({ presence: 'proven', check: 'not_run', detail: null, muted: false, wake_clips: clips });
    if (path.startsWith('/api/v1/voice/wake_clips')) { relayed.push(path); return json({ error: 'unknown' }, 404); }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
    if (path === '/health') return { body: 'ok cfg=test' };
  }, fixture(embedded, stored, strings, advanced, extra));
  const browser = await launcher.launch(launcher === chromium ? { executablePath: chrome, headless: true } : { headless: true });
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 } });
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator(advanced ? '#cfg-voice_wake_clips_until' : '#cfg-voice_enabled').waitFor();
  return { page, posts, relayed };
}

const voice = (page) => page.locator('[data-config-group="Voice"]');
const options = (page) => page.locator('#cfg-voice_wake_clips_until select option').allTextContents();

const engines = [
  { name: 'chromium', type: chromium, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, available: existsSync(webkit.executablePath()) },
];

for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;
  engineTest(`${engine.name}: while off the menu offers the three windows and the card says nothing`, async (t) => {
    const { page, posts } = await open(t, { launcher: engine.type, until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    assert.deepEqual(await options(page), ['Off', 'For 1 hour', 'For 1 day', 'For 7 days']);
    assert.equal(await voice(page).getByText(/the sound of each wake word/).count(), 0);
    const before = Date.now();
    await page.locator('#cfg-voice_wake_clips_until select').selectOption('1d');
    await page.waitForFunction(() => true);
    const until = await (async () => {
      for (let i = 0; i < 30 && !posts.length; i++) await page.waitForTimeout(100);
      return Number(posts.at(-1)?.voice_wake_clips_until);
    })();
    assert.ok(until >= before + 86_400_000 && until <= Date.now() + 86_400_000, `one day from now, got ${until}`);
  });

  engineTest(`${engine.name}: a clip Home Assistant collects while the page is open joins the empty list`, async (t) => {
    const until = Date.now() + 3_600_000;
    const clips = { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null };
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 0, until, clips });
    await voice(page).getByText('No clips yet.', { exact: false }).waitFor();
    await page.evaluate(() => {
      const real = window.PaneldTransport.request;
      const clip = { clip: 'a'.repeat(32), recorded_at: new Date().toISOString(), wake_word: 'okay_nabu', phrase: 'Okay Nabu', score: 0.97, cutoff: 0.9, command_followed: true };
      window.PaneldTransport.request = function (op) {
        return op === 'voice.wake_clips.list' ? Promise.resolve({ outcome: 'applied', result: { count: 1, bytes: 96044, clips: [clip] } }) : real.apply(this, arguments);
      };
    });
    clips.last_handover = Date.now();
    await voice(page).getByRole('button', { name: 'Play', exact: true }).waitFor({ timeout: 6_000 });
  });

  engineTest(`${engine.name}: a second clip collected while the list is still being read joins it too`, async (t) => {
    const until = Date.now() + 3_600_000;
    const clips = { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null };
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 0, until, clips });
    await voice(page).getByText('No clips yet.', { exact: false }).waitFor();
    await page.evaluate(() => {
      const real = window.PaneldTransport.request;
      const clip = (id) => ({ clip: id.repeat(32), recorded_at: new Date().toISOString(), wake_word: 'okay_nabu', phrase: 'Okay Nabu', score: 0.97, cutoff: 0.9, command_followed: true });
      window.clipReads = 0;
      window.PaneldTransport.request = function (op) {
        if (op !== 'voice.wake_clips.list') return real.apply(this, arguments);
        window.clipReads += 1;
        const held = window.clipReads === 1 ? [clip('a')] : [clip('b'), clip('a')];
        const answer = { outcome: 'applied', result: { count: held.length, bytes: 96044 * held.length, clips: held } };
        return window.clipReads === 1 ? new Promise((done) => { window.releaseFirstRead = () => done(answer); }) : Promise.resolve(answer);
      };
    });
    clips.last_handover = Date.now();
    await page.waitForFunction(() => window.clipReads === 1, null, { timeout: 6_000 });
    const seen = page.waitForResponse(async (response) => (await response.text().catch(() => '')).includes(String(clips.last_handover)), { timeout: 6_000 });
    clips.last_handover += 1_000;
    await seen;
    await page.waitForTimeout(100);
    await page.evaluate(() => window.releaseFirstRead());
    await assert.doesNotReject(voice(page).getByRole('button', { name: 'Play', exact: true }).nth(1).waitFor({ timeout: 2_000 }));
    assert.equal(await page.evaluate(() => window.clipReads), 2, 'one more read is enough');
  });

  // The first read of the list is held until the test lets it go, and answers with what there was when it was asked.
  const HELD_READ = `(function(){var real=window.PaneldTransport.request;window.clipReads=0;window.PaneldTransport.request=function(op){
    var answer=real.apply(this,arguments);if(op!=="voice.wake_clips.list")return answer;window.clipReads+=1;
    return window.clipReads===window.holdRead?new Promise(function(done){window.releaseRead=function(){done(answer);};}):answer;};})();`;

  engineTest(`${engine.name}: a clip collected before the panel first says so still joins the list`, async (t) => {
    const until = Date.now() + 3_600_000;
    const clips = { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: Date.now() };
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 0, until, clips, extra: `window.holdRead=1;${HELD_READ}` });
    await page.waitForFunction(() => window.clipReads === 1 && window.releaseRead);
    await voice(page).getByText('Until ', { exact: false }).first().waitFor();
    await page.waitForResponse((response) => response.url().includes('/voice/microphone'), { timeout: 6_000 });
    await page.evaluate(() => { window.addClip(); window.releaseRead(); });
    await voice(page).getByRole('button', { name: 'Play', exact: true }).waitFor();
    assert.equal(await page.evaluate(() => window.clipReads), 2, 'one more read is enough');
  });

  engineTest(`${engine.name}: a list that could not be read as the connection dropped is read again once it is back`, async (t) => {
    const until = Date.now() + 3_600_000;
    const clips = { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null };
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 1, until, clips, extra: `(function(){var real=window.PaneldTransport.request;window.PaneldTransport.request=function(op){
      return window.gone&&op==="voice.wake_clips.list"?Promise.reject(new Error("closed")):real.apply(this,arguments);};})();` });
    const play = voice(page).getByRole('button', { name: 'Play', exact: true });
    await play.waitFor();
    await page.evaluate(() => { window.gone = true; window.addClip(); });
    clips.last_handover = Date.now();
    await voice(page).getByText('The wake clips could not be read', { exact: false }).waitFor({ timeout: 6_000 });
    clips.down = true;
    await page.waitForResponse((response) => response.url().includes('/voice/microphone') && response.status() === 500, { timeout: 10_000 });
    await page.evaluate(() => { window.gone = false; });
    clips.down = false;
    await play.nth(1).waitFor({ timeout: 20_000 });
  });

  engineTest(`${engine.name}: Show older clips chosen while the list is being read again is not lost`, async (t) => {
    const until = Date.now() + 3_600_000;
    const clips = { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null };
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 7, until, clips, extra: `window.holdRead=2;${HELD_READ}` });
    const older = voice(page).getByRole('button', { name: 'Show 2 older clips' });
    await older.waitFor();
    await page.evaluate(() => window.addClip());
    clips.last_handover = Date.now();
    await page.waitForFunction(() => window.clipReads === 2, null, { timeout: 6_000 });
    await older.click();
    await page.evaluate(() => window.releaseRead());
    await voice(page).getByRole('button', { name: 'Play', exact: true }).nth(6).waitFor();
  });

  engineTest(`${engine.name}: while on the card says until when, why saving is paused, and leaves the clips to Panel Assistant`, async (t) => {
    const until = Date.now() + 3_600_000;
    const { page, posts, relayed } = await open(t, { launcher: engine.type, until, clips: { available: true, until, collecting: false, queued: 25, max: 25, paused: 'queue_full', last_handover: null } });
    assert.deepEqual(await options(page), ['On', 'Stop now', 'For 1 hour from now', 'For 1 day from now', 'For 7 days from now']);
    await voice(page).getByText(/the sound of each wake word that starts a conversation is saved/).waitFor();
    await voice(page).getByText('25 clips are waiting on this panel, the most it holds, so saving is paused until Home Assistant collects them.').waitFor();
    await page.locator('#cfg-voice_wake_clips_until').getByText(/^On until /).waitFor();
    await voice(page).getByText(/25 waiting on this panel\. Play, download or delete clips on this panel's Configure page in Panel Assistant\./).waitFor();
    assert.equal(await voice(page).getByRole('button', { name: 'Play' }).count(), 0, 'the panel plays no household audio');
    assert.deepEqual(relayed, [], 'the panel never asks for clips');
    await voice(page).getByRole('button', { name: 'Stop', exact: true }).click();
    for (let i = 0; i < 30 && !posts.length; i++) await page.waitForTimeout(100);
    assert.equal(posts.at(-1)?.voice_wake_clips_until, '0');
  });

  engineTest(`${engine.name}: a keyboard user keeps their place in the clip list`, async (t) => {
    const until = Date.now() + 3_600_000;
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 12, until, clips: { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null } });
    const clip = page.locator('[data-clip]').nth(1), id = await clip.getAttribute('data-clip');
    await tabTo(page, clip.getByRole('button', { name: 'Delete' }));
    // The list is read and drawn again after each delete; the second Enter still lands on the same clip.
    for (let press = 1; press <= 2; press++) {
      await page.keyboard.press('Enter');
      await page.waitForFunction((n) => window.wakeClipOps.filter(([op]) => op.endsWith('.delete')).length === n, press);
      await page.waitForFunction(() => document.activeElement.textContent === 'Delete' && !document.activeElement.disabled);
    }
    assert.deepEqual(await page.evaluate(() => window.wakeClipOps.filter(([op]) => op.endsWith('.delete')).map(([, args]) => JSON.parse(args).clips[0])), [id, id]);
    await tabTo(page, page.locator('[data-clip]').first().getByRole('button', { name: 'Play' }));
    for (let press = 1; press <= 2; press++) {
      await page.keyboard.press('Enter');
      await page.waitForFunction((n) => window.played.length === n, press);
      await page.waitForFunction(() => document.activeElement.textContent === 'Play' && !document.activeElement.disabled);
    }
    const more = page.getByRole('button', { name: /^Show \d+ older clips$/ });
    await tabTo(page, more);
    await page.keyboard.press('Enter');
    await more.waitFor({ state: 'detached' });
    await page.waitForFunction(() => document.activeElement.closest('.voice-wake-clips'), null, { timeout: 2_000 });
    // Stop goes with its line; the keyboard stays in the Voice card.
    await tabTo(page, voice(page).getByRole('button', { name: 'Stop', exact: true }));
    await page.keyboard.press('Enter');
    await voice(page).getByRole('button', { name: 'Stop', exact: true }).waitFor({ state: 'detached' });
    await page.waitForFunction(() => document.activeElement.closest('[data-config-group="Voice"]'), null, { timeout: 2_000 });
  });

  engineTest(`${engine.name}: opened from another device, the two owner-only rows show their value and where to change it`, async (t) => {
    const until = Date.now() + 3_600_000;
    const { page, posts } = await open(t, { launcher: engine.type, locked: true, until, clips: { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null } });
    const clips = page.locator('#cfg-voice_wake_clips_until'), rest = page.locator('#cfg-rest_api');
    for (const row of [clips, rest]) assert.equal(await row.locator('small.managed-status').textContent(), ELSEWHERE);
    assert.equal(await clips.locator('select').isDisabled(), true);
    assert.equal(await clips.locator('select').inputValue(), 'on', 'the value still shows');
    await clips.getByText(/^On until /).waitFor();
    const toggle = rest.getByRole('switch', { name: 'REST API' });
    assert.equal(await toggle.getAttribute('aria-disabled'), 'true');
    assert.equal(await toggle.getAttribute('aria-checked'), 'true', 'the value still shows');
    for (const control of [clips.locator('select'), toggle]) {
      const described = (await control.getAttribute('aria-describedby')).split(' ').at(-1);
      assert.equal(await page.locator(`[id="${described}"]`).textContent(), ELSEWHERE, 'the control is described by the line');
    }
    await toggle.click({ force: true });
    await toggle.press('Enter');
    await voice(page).getByText(/the sound of each wake word that starts a conversation is saved/).waitFor();
    assert.equal(await voice(page).getByRole('button', { name: 'Stop', exact: true }).count(), 0, 'no Stop the panel would refuse');
    await page.waitForTimeout(600);
    assert.equal(await toggle.getAttribute('aria-checked'), 'true');
    assert.deepEqual(posts, [], 'nothing was sent');
  });

  engineTest(`${engine.name}: opened from another device in Basic, the notice that clips are kept says where to stop them`, async (t) => {
    const until = Date.now() + 3_600_000;
    const { page, posts } = await open(t, { launcher: engine.type, locked: true, advanced: false, until, clips: { available: true, until, collecting: true, queued: 0, max: 25, paused: null, last_handover: null } });
    const notice = voice(page).locator('[role="status"]').filter({ hasText: /the sound of each wake word that starts a conversation is saved/ });
    await notice.getByText(ELSEWHERE, { exact: true }).waitFor();
    assert.equal(await page.locator('#cfg-voice_wake_clips_until').isVisible(), false, 'the setting\'s own row is Advanced');
    assert.equal(await voice(page).getByRole('button', { name: 'Stop', exact: true }).count(), 0);
    assert.deepEqual(posts, []);
  });

  engineTest(`${engine.name}: on the panel itself the two rows change as before and carry no such line`, async (t) => {
    const { page, posts } = await open(t, { launcher: engine.type, until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    assert.equal(await page.locator('small.managed-status').count(), 0);
    assert.equal(await page.locator('#cfg-voice_wake_clips_until select').isDisabled(), false);
    await page.locator('#cfg-rest_api').getByRole('switch', { name: 'REST API' }).click();
    for (let i = 0; i < 30 && !posts.length; i++) await page.waitForTimeout(100);
    assert.equal(posts.at(-1)?.rest_api, 'false');
  });

  engineTest(`${engine.name}: a refused owner-only change is explained in the page's language`, async (t) => {
    const { page } = await open(t, { launcher: engine.type, refuse: true, until: 0, strings: { 'configure.owner_only.change_elsewhere': 'Ändern Sie dies am Panel.', 'configure.save.refused': 'Nicht gespeichert: {reason}' },
      clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    await page.locator('#cfg-rest_api').getByRole('switch', { name: 'REST API' }).click();
    await page.locator('#cfg-rest_api .cfg-row-message').getByText('Nicht gespeichert: Ändern Sie dies am Panel.', { exact: true }).waitFor();
    assert.equal(await page.locator('#cfg-rest_api').getByRole('switch', { name: 'REST API' }).getAttribute('aria-checked'), 'true', 'the panel\'s value shows again');
  });

  engineTest(`${engine.name}: in Panel Assistant the newest five clips play and delete, and Delete all asks first`, async (t) => {
    const { page, relayed } = await open(t, { launcher: engine.type, embedded: true, until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    const ops = () => page.evaluate(() => window.wakeClipOps);
    await voice(page).getByText('7 in Home Assistant').waitFor();
    assert.equal(await voice(page).getByRole('button', { name: 'Play' }).count(), 5);
    await voice(page).getByRole('button', { name: 'Show 2 older clips' }).waitFor();
    assert.equal(await voice(page).getByText(/waiting on this panel/).count(), 0);
    await voice(page).getByRole('button', { name: 'Delete', exact: true }).first().click();
    await page.waitForFunction(() => window.wakeClipOps.some(([op]) => op === 'voice.wake_clips.delete'));
    assert.deepEqual((await ops()).find(([op]) => op === 'voice.wake_clips.delete'), ['voice.wake_clips.delete', JSON.stringify({ clips: ['00000000000000000000000000000006'] })], 'one clip, no question');
    let asked = 0;
    page.on('dialog', (dialog) => { asked += 1; dialog.accept(); });
    await voice(page).getByRole('button', { name: 'Delete all' }).click();
    await page.waitForFunction(() => window.wakeClipOps.some(([, args]) => args === '{"all":true}'));
    assert.equal(asked, 1);
    await voice(page).getByRole('button', { name: 'Play' }).first().click();
    await page.waitForFunction(() => window.wakeClipOps.some(([op]) => op === 'voice.wake_clips.get'));
    await page.waitForFunction(() => window.played.length > 0);
    assert.deepEqual(await page.evaluate(() => window.played), ['/api/panel_assistant/wake_clips/e/00000000000000000000000000000006?authSig=x'], 'plays the signed link Panel Assistant returned');
    await voice(page).getByRole('button', { name: 'Download all' }).click();
    await page.waitForFunction(() => window.wakeClipOps.some(([op]) => op === 'voice.wake_clips.download'));
    await page.evaluate(() => {
      const real = window.PaneldTransport.request;
      window.PaneldTransport.request = function (op) {
        return op === 'voice.wake_clips.delete' ? Promise.resolve({ outcome: 'failed', code: 'failed' }) : real.apply(this, arguments);
      };
    });
    await voice(page).getByRole('button', { name: 'Delete', exact: true }).first().click();
    await voice(page).getByText('Home Assistant did not confirm the deletion', { exact: false }).waitFor();
    assert.deepEqual(relayed, [], 'no clip op reaches the panel');
  });

  engineTest(`${engine.name}: a pressed Play survives a redraw after the page saves a download or a press follows a release closely`, async (t) => {
    const { page } = await open(t, { launcher: engine.type, embedded: true, until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    const play = voice(page).getByRole('button', { name: 'Play' }).first();
    await play.waitFor();
    const gets = (count) => page.waitForFunction((n) => window.wakeClipOps.filter(([op]) => op === 'voice.wake_clips.get').length === n, count);
    // The download's answer waits for the test; the page then clicks a link of its own to save it.
    await page.evaluate(() => {
      const real = window.PaneldTransport.request;
      window.PaneldTransport.request = function (op) {
        return op === 'voice.wake_clips.download' ? new Promise((resolve) => { window.answerDownload = resolve; }) : real.apply(this, arguments);
      };
      document.addEventListener('click', (event) => { if (event.target.download) window.saved = true; });
    });
    await voice(page).getByRole('button', { name: 'Download all' }).click();
    await play.hover();
    await page.mouse.down();
    await page.evaluate(() => window.answerDownload({ outcome: 'applied', result: { url: '#download' } }));
    await page.waitForFunction(() => window.saved);
    await page.evaluate(() => window.ConfigurePage.render());
    await page.mouse.up();
    await gets(1);

    // A release and the next press handled in one go, as after a stall: the first must not let go of the second.
    await page.mouse.move(1, 1);
    await page.evaluate(() => window.ConfigurePage.render());
    await page.evaluate(() => {
      // Found and pressed in one go: a redraw still owed from the first press may replace the button in between.
      const button = window.pressedPlay = [...document.querySelectorAll('[data-config-group="Voice"] button')].find((b) => b.textContent === 'Play');
      for (const type of ['pointerdown', 'pointerup', 'pointerdown']) button.dispatchEvent(new PointerEvent(type, { bubbles: true }));
    });
    await page.waitForTimeout(50);
    assert.equal(await page.evaluate(() => { window.ConfigurePage.render(); return window.pressedPlay.isConnected; }), true, 'still pressed');
    await page.evaluate(() => window.pressedPlay.dispatchEvent(new PointerEvent('pointerup', { bubbles: true })));
    await page.waitForFunction(() => !window.pressedPlay.isConnected);
  });

  engineTest(`${engine.name}: Show older clips offers only what the next read adds, up to the 50 a read returns`, async (t) => {
    const { page } = await open(t, { launcher: engine.type, embedded: true, stored: 70, until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
    const plays = () => voice(page).getByRole('button', { name: 'Play' }).count();
    await voice(page).getByText('70 in Home Assistant').waitFor();
    for (const [shown, offered] of [[5, 20], [25, 20], [45, 5]]) {
      await page.waitForFunction((n) => document.querySelectorAll('[data-config-group="Voice"] button').length && [...document.querySelectorAll('[data-config-group="Voice"] button')].filter((b) => b.textContent === 'Play').length === n, shown);
      assert.equal(await plays(), shown);
      await voice(page).getByRole('button', { name: `Show ${offered} older clips` }).click();
    }
    await page.waitForFunction(() => [...document.querySelectorAll('[data-config-group="Voice"] button')].filter((b) => b.textContent === 'Play').length === 50);
    assert.equal(await voice(page).getByRole('button', { name: /older clips/ }).count(), 0, 'nothing more a read can return');
  });
}

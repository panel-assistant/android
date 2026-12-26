import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, deferred, json, startHarness } from './fixtures/browser-harness.mjs';

// ---------------------------------------------------------------------------------------------
// Ask the developer on the dashboard's Capabilities card: the same page as in Home Assistant Repairs. Automatic is
// marked already and sends on Submit; Manual shows the diagnostics dump to copy. Nothing is sent or read before Submit.

const english = JSON.parse(readFileSync(new URL('../../app/src/main/assets/i18n/en.json', import.meta.url))).strings;
const say = (key) => english[`dashboard.support_report.${key}`].text;
// The dialog as DashboardPage.kt writes it, with its English.
const kotlin = readFileSync(new URL('../../app/src/main/kotlin/io/panelassistant/android/http/DashboardPage.kt', import.meta.url), 'utf8');
const dialog = kotlin.match(/<dialog id="support-dialog"[^]*?<\/dialog>/)[0].replace(/\$\{text\("(\w+)"\)\}/g, (_, key) => say(key));
const DUMP = '[device] model=NSPanel\n[app] version=1.1.0\n';

function fixture() {
  return `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge({ strings: {} })}</head>
    <body data-hydrate="0" data-hardened="0">
    <canvas id="perfchart" width="600" height="96"></canvas><canvas id="respchart" width="600" height="150"></canvas>
    <table id="perf"></table><table id="smtbl"></table><table id="streamtbl"></table><table id="topproc"></table>
    <table id="noisyentities"></table><small id="smhdr"></small><small id="perfage"></small><small id="sensage"></small>
    <small id="insthdr"></small><table id="senstbl"></table><p id="insthint"></p><div id="ctlzone"></div>
    <div id="dashboard-cards"><div class="card" data-layout-key="captbl"><h2>Capabilities</h2><table id="captbl"></table>
    <button type="button" class="pbtn" id="support-open" onclick="supportOpen()">${say('open')}</button>${dialog}
    </div></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script><script src="/info.js"></script></body></html>`;
}

// `state.answer` is what the panel answers the next send with; `state.hold` keeps that answer back.
async function startSupport(t, viewport = { width: 1000, height: 800 }) {
  const state = { answer: json({ id: 'PA-482913' }), dump: { body: DUMP, type: 'text/plain; charset=utf-8' }, hold: null, sends: [], reads: 0 };
  const harness = await startHarness(async (path, request) => {
    if (path === '/api/v1/diag') { state.reads += 1; return state.dump; }
    if (path !== '/api/v1/support-report') return null;
    state.sends.push(request.method);
    if (state.hold) await state.hold.promise;
    return state.answer;
  }, fixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport });
  page.setDefaultTimeout(4_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.click('#support-open');
  return { page, state };
}
const shown = (page, id) => page.locator(`#support-${id}`).isVisible();
const text = (page, id) => page.locator(`#support-${id}`).textContent();
const until = (page, id) => page.locator(`#support-${id}`).waitFor({ state: 'visible' });
const active = (page) => page.evaluate(() => document.activeElement.id);

browserTest('Ask the developer has Automatic marked, and one Submit sends and shows the reference', async (t) => {
  const { page, state } = await startSupport(t);
  assert.equal(await text(page, 'title'), 'Ask the developer');
  assert.equal(await page.isChecked('#support-automatic'), true);
  assert.equal(await active(page), 'support-automatic');
  assert.match(await text(page, 'choose'), /diagnostics dump and its recent log lines\. Only the developer can read it/);
  assert.equal(await shown(page, 'error'), false);
  await page.click('#support-close');
  assert.equal(await shown(page, 'dialog'), false);
  assert.equal(await active(page), 'support-open');
  assert.deepEqual([state.sends, state.reads], [[], 0], 'opening and Cancel send and read nothing');

  state.hold = deferred();
  await page.click('#support-open');
  await page.click('#support-submit');
  await page.waitForFunction(() => document.getElementById('support-submit').disabled);
  assert.equal(await text(page, 'status'), 'Sending…');
  await page.keyboard.press('Escape');
  assert.equal(await shown(page, 'dialog'), true, 'the reference is still to come');
  state.hold.resolve();

  await until(page, 'sent');
  assert.equal(await text(page, 'title'), 'Report sent');
  assert.equal(await active(page), 'support-title');
  assert.equal(await text(page, 'receipt'), 'The report was sent. Your reference is PA-482913.');
  assert.match(await text(page, 'quote'), /quote PA-482913 in any GitHub discussion/);
  const issue = new URL(await page.getAttribute('#support-issue', 'href'));
  assert.equal(issue.origin + issue.pathname, 'https://github.com/panel-assistant/ha-integration/issues/new');
  assert.equal(issue.searchParams.get('title'), 'Panel problem (support report PA-482913)');
  assert.match(issue.searchParams.get('body'), /^Support report reference: PA-482913\n/);
  await page.click('#support-copy-reference');
  assert.equal(await page.evaluate(() => getSelection().toString()), 'PA-482913', 'only the reference is copied');
  assert.deepEqual([state.sends, state.reads], [['POST'], 0], 'one Submit sends once');

  await page.click('#support-close');
  await page.click('#support-open');
  assert.equal(await text(page, 'title'), 'Ask the developer');
  assert.equal(await shown(page, 'sent'), false, 'the next report starts again');
});

browserTest('Manual shows the diagnostics dump to copy and sends nothing', async (t) => {
  const { page, state } = await startSupport(t);
  await page.check('#support-manual');
  assert.equal(state.reads, 0, 'choosing Manual reads nothing yet');
  await page.click('#support-submit');
  await until(page, 'copy');
  assert.equal(await text(page, 'title'), 'Copy the report');
  assert.equal(await page.inputValue('#support-text'), DUMP);
  assert.equal(await shown(page, 'choose'), false);
  await page.click('#support-copy-report');
  assert.equal(await page.evaluate(() => { const f = document.getElementById('support-text'); return f.value.slice(f.selectionStart, f.selectionEnd); }), DUMP);
  assert.equal(await text(page, 'status'), 'Copied to the clipboard.');
  await page.evaluate(() => { document.execCommand = () => false; });
  await page.click('#support-copy-report');
  assert.match(await text(page, 'status'), /The text is selected/);
  assert.deepEqual(state.sends, []);
  await page.click('#support-close');
  await page.click('#support-open');
  assert.equal(await page.isChecked('#support-automatic'), true, 'Automatic is marked again the next time');
});

browserTest('A failed send keeps its message on the page, where Submit tries again and Manual works', async (t) => {
  const { page, state } = await startSupport(t);
  for (const answer of [json({ error: 'send_failed' }, 502), json({ id: 'PA-012345' })]) {
    state.answer = answer;
    await page.click('#support-submit');
    await until(page, 'error');
    assert.equal(await text(page, 'error'), say('failed'));
    assert.equal(await page.isChecked('#support-automatic'), true);
    assert.equal(await active(page), 'support-submit');
    assert.equal(await shown(page, 'sent'), false);
  }
  state.dump = json({ error: 'busy' }, 503);
  await page.check('#support-manual');
  await page.click('#support-submit');
  await page.waitForFunction((message) => document.getElementById('support-error').textContent === message, say('load_failed'));
  state.dump = { body: DUMP, type: 'text/plain; charset=utf-8' };
  await page.click('#support-submit');
  await until(page, 'copy');
  await page.click('#support-close');
  await page.click('#support-open');
  assert.equal(await shown(page, 'error'), false, 'an old message is gone the next time');
  state.answer = json({ id: 'PA-100001' });
  await page.click('#support-submit');
  await until(page, 'sent');
  assert.match(await text(page, 'receipt'), /PA-100001/);
  assert.equal(state.sends.length, 3);
});

browserTest('Every Ask the developer step fits a small panel', async (t) => {
  const { page } = await startSupport(t, { width: 480, height: 480 });
  const fits = () => page.evaluate(() => {
    const box = document.getElementById('support-dialog'), edge = box.getBoundingClientRect();
    return edge.left >= 0 && edge.right <= innerWidth && edge.top >= 0 && edge.bottom <= innerHeight && box.scrollWidth <= box.clientWidth;
  });
  assert.equal(await fits(), true);
  assert.equal(await page.evaluate(() => ['automatic', 'manual'].every((id) => {
    const radio = document.getElementById(`support-${id}`), words = radio.nextElementSibling;
    return words.getBoundingClientRect().left > radio.getBoundingClientRect().right;
  })), true, 'each choice has its words beside it');
  await page.check('#support-manual');
  await page.click('#support-submit');
  await until(page, 'copy');
  assert.equal(await fits(), true);
});

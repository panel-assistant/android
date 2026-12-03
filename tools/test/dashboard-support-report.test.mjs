import assert from 'node:assert/strict';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, deferred, json, startHarness } from './fixtures/browser-harness.mjs';

// ---------------------------------------------------------------------------------------------
// Send to the developer on the dashboard's Capabilities card. The first press says what is sent and who
// reads it; only the second sends. The panel answers the reference to quote, or an error that leaves the
// owner with the diagnostics dump to share by hand. The markup is DashboardPage.kt's capNote.

function fixture() {
  return `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge({ strings: {} })}</head>
    <body data-hydrate="0" data-hardened="0">
    <canvas id="perfchart" width="600" height="96"></canvas><canvas id="respchart" width="600" height="150"></canvas>
    <table id="perf"></table><table id="smtbl"></table><table id="streamtbl"></table><table id="topproc"></table>
    <table id="noisyentities"></table><small id="smhdr"></small><small id="perfage"></small><small id="sensage"></small>
    <small id="insthdr"></small><table id="senstbl"></table><p id="insthint"></p><div id="ctlzone"></div>
    <div id="dashboard-cards"><div class="card" data-layout-key="captbl"><h2>Capabilities</h2><table id="captbl"></table>
    <p class="note"><a href="api/v1/diag" data-op="diag" data-relay-only data-file="diag.txt" target="_blank">⭳ Diagnostics dump</a> — a copy-paste report.</p>
    <div class="note" id="supportreport"><button type="button" class="pbtn" id="supportreportsend" onclick="supportReportSend()">Send to the developer</button> <button type="button" class="pbtn" id="supportreportcancel" onclick="supportReportCancel()" hidden>Cancel</button>
    <p id="supportreportmsg" role="status" aria-live="polite">Having a problem with this panel? Send its diagnostics dump and recent log lines to the developer.</p></div>
    </div></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script><script src="/info.js"></script></body></html>`;
}

// `state.answer` is what the panel answers the next send with; `state.hold` keeps that answer back.
async function startSendHarness(t) {
  const state = { answer: json({ id: 'PA-482913' }), hold: null, sends: [] };
  const harness = await startHarness(async (path, request) => {
    if (path !== '/api/v1/support-report') return null;
    state.sends.push(request.method);
    if (state.hold) await state.hold.promise;
    return state.answer;
  }, fixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(4_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  return { page, state };
}

const controls = (page) => page.evaluate(() => ({
  send: document.getElementById('supportreportsend').textContent,
  disabled: document.getElementById('supportreportsend').disabled,
  cancel: !document.getElementById('supportreportcancel').hidden,
  message: document.getElementById('supportreportmsg').textContent,
}));
const untilMessage = (page, needle) => page.waitForFunction(
  (text) => document.getElementById('supportreportmsg').textContent.includes(text), needle,
);

browserTest('Send to the developer confirms first, then shows the reference to quote', async (t) => {
  const { page, state } = await startSendHarness(t);

  await page.click('#supportreportsend');
  let shown = await controls(page);
  assert.equal(shown.send, 'Send');
  assert.equal(shown.cancel, true);
  assert.match(shown.message, /Only the developer can read it/);
  assert.match(shown.message, /diagnostics dump and recent log lines/);
  assert.deepEqual(state.sends, [], 'the first press sends nothing');

  await page.click('#supportreportcancel');
  shown = await controls(page);
  assert.equal(shown.send, 'Send to the developer');
  assert.equal(shown.cancel, false);
  assert.deepEqual(state.sends, [], 'cancel sends nothing');

  state.hold = deferred();
  await page.click('#supportreportsend');
  await page.click('#supportreportsend');
  await page.waitForFunction(() => document.getElementById('supportreportsend').disabled);
  shown = await controls(page);
  assert.equal(shown.send, 'Sending…');
  assert.equal(shown.cancel, false);
  state.hold.resolve();

  await untilMessage(page, 'PA-482913');
  shown = await controls(page);
  assert.equal(shown.message, 'Sent. Your reference is PA-482913. Quote it in a GitHub issue or Discord message about this panel.');
  assert.equal(shown.disabled, false);
  assert.equal(shown.send, 'Send to the developer');
  assert.deepEqual(state.sends, ['POST'], 'one confirmed press sends once');
});

browserTest('A failed upload keeps the owner on the diagnostics dump with an error', async (t) => {
  const { page, state } = await startSendHarness(t);
  state.answer = json({ error: 'send_failed' }, 502);

  await page.click('#supportreportsend');
  await page.click('#supportreportsend');
  await untilMessage(page, 'could not be sent');
  const shown = await controls(page);
  assert.equal(shown.message, 'The report could not be sent. Download the diagnostics dump above and attach it to a GitHub issue instead.');
  assert.equal(shown.disabled, false);
  assert.doesNotMatch(shown.message, /PA-/);
  assert.equal(await page.locator('a[data-op="diag"]').count(), 1, 'the dump stays to share by hand');

  // The next confirmed press tries again.
  state.answer = json({ id: 'PA-100001' });
  await page.click('#supportreportsend');
  await page.click('#supportreportsend');
  await untilMessage(page, 'PA-100001');
  assert.deepEqual(state.sends, ['POST', 'POST']);
});

browserTest('An answer without a valid reference reads as a failed send', async (t) => {
  const { page, state } = await startSendHarness(t);
  state.answer = json({ id: 'PA-012345' });

  await page.click('#supportreportsend');
  await page.click('#supportreportsend');
  await untilMessage(page, 'could not be sent');
  assert.doesNotMatch((await controls(page)).message, /PA-012345/);
});

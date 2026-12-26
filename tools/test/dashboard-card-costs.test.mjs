import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, deferred, json, startHarness } from './fixtures/browser-harness.mjs';

// "Find the slowest cards" on the Responsiveness card: measured when the button is pressed and never before.

const english = JSON.parse(readFileSync(new URL('../../app/src/main/assets/i18n/en.json', import.meta.url))).strings;
const say = (key) => english[`dashboard.card_costs.${key}`].text;
const kotlin = readFileSync(new URL('../../app/src/main/kotlin/io/panelassistant/android/http/DashboardPage.kt', import.meta.url), 'utf8');
const section = kotlin.match(/<div id="cardcosts"[^]*?<\/p><\/div>/)[0]
  .replace(/\$\{esc\(strings\.get\("dashboard\.card_costs\.(\w+)"\)\)\}/g, (_, key) => say(key));

const fixture = () => `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge({ strings: {} })}</head>
  <body data-hydrate="0" data-hardened="0">
  <canvas id="perfchart" width="600" height="96"></canvas><canvas id="respchart" width="600" height="150"></canvas>
  <table id="perf"></table><table id="streamtbl"></table><table id="topproc"></table>
  <table id="noisyentities"></table><small id="smhdr"></small><small id="perfage"></small><small id="sensage"></small>
  <small id="insthdr"></small><table id="senstbl"></table><p id="insthint"></p><div id="ctlzone"></div>
  <div id="dashboard-cards"><div class="card" data-layout-key="responsiveness"><table id="smtbl"></table>${section}</div></div>
  <script>window.CardColumnAlignment={attach:()=>()=>{}};</script><script src="/info.js"></script></body></html>`;

async function start(t) {
  const state = { answer: null, hold: null, asked: [] };
  const harness = await startHarness(async (path, request) => {
    if (path !== '/api/v1/dashboard/card-costs') return null;
    state.asked.push(request.method);
    if (state.hold) await state.hold.promise;
    return state.answer;
  }, fixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 420, height: 800 } });
  page.setDefaultTimeout(4_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  return { page, state };
}
const builtin = { ttiColdMs: -1, ttiWarmMedianMs: -1, reloads24h: 0 };
const show = (page, reading) => page.evaluate((data) => window.perf(data, 'known'), reading);
const note = (page) => page.locator('#cardcosts .note');

browserTest('the slowest cards are measured only on the button, and listed as the panel ordered them', async (t) => {
  const { page, state } = await start(t);
  await show(page, { dashboard: { mode: 'companion' } });
  assert.equal(await page.isVisible('#cardcosts'), false, 'another app shows the dashboard, so there is nothing to time');
  await show(page, { dashboard: { mode: 'builtin_direct' }, builtin });
  assert.equal(await page.isVisible('#cardcosts'), true);
  assert.deepEqual(state.asked, []);

  state.hold = deferred();
  state.answer = json({ cards: [{ type: 'invented-chart', name: '<b>Heating</b>', ms: 12.4 }, { type: 'tile', name: '', ms: 2 }] });
  await page.click('#cardcosts button');
  assert.equal(await note(page).textContent(), say('measuring'));
  assert.equal(await page.isDisabled('#cardcosts button'), true);
  state.hold.resolve();
  await page.waitForFunction(() => document.querySelectorAll('#cardcosttbl tr').length === 2);
  assert.deepEqual(await page.locator('#cardcosttbl td').allTextContents(), ['<b>Heating</b> · invented-chart', '12.4 ms', 'tile', '2.0 ms']);
  assert.equal(await note(page).textContent(), say('result'));
  assert.equal(await page.isDisabled('#cardcosts button'), false);
  assert.deepEqual(state.asked, ['POST']);
});

browserTest('a panel that shows no dashboard says what to do, and an earlier list does not stay beside it', async (t) => {
  const { page, state } = await start(t);
  await show(page, { dashboard: { mode: 'builtin_direct' }, builtin });
  state.answer = json({ cards: [{ type: 'tile', name: 'Lamp', ms: 12 }] });
  await page.click('#cardcosts button');
  await page.waitForFunction(() => document.querySelectorAll('#cardcosttbl tr').length === 1);
  state.answer = { ...json({ error: 'not_shown' }), status: 409 };
  await page.click('#cardcosts button');
  await page.waitForFunction((failed) => document.querySelector('#cardcosts .note').textContent === failed, say('failed'));
  assert.equal(await page.locator('#cardcosttbl tr').count(), 0);
  state.answer = json({ cards: [] });
  await page.click('#cardcosts button');
  await page.waitForFunction((none) => document.querySelector('#cardcosts .note').textContent === none, say('none'));
});

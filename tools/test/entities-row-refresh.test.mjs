// The Entities lists re-read their rows when the entities family's rows change (row rates move between scans),
// as the old 10 s poll did, and not when nothing changed.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { test } from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { drawn, tabTo } from './fixtures/keyboard.mjs';

const chrome = process.env.CHROME || '/usr/bin/chromium';
const entitiesSource = fs.readFileSync('../../app/src/main/assets/entities.js', 'utf8');
const i18nSource = fs.readFileSync('../../app/src/main/assets/i18n.js', 'utf8');
const keepFocusSource = fs.readFileSync('../../app/src/main/assets/keep-focus.js', 'utf8');
const transportSource = fs.readFileSync('../../app/src/main/assets/transport.js', 'utf8');

function table(id, filter) {
  return `<section class="entity-list" data-table="${id}" data-filter="${filter}">
    <table><thead><tr><th><button data-sort="entity_id">Entity</button></th></tr></thead><tbody></tbody></table>
    <button class="entity-prev"></button><button class="entity-next"></button>
    <input class="entity-select-page" type="checkbox"><span class="entity-selected"></span><span class="entity-msg"></span>
    <button data-bulk="pinned"></button><button data-bulk="auto"></button><button data-bulk="forced_exclude"></button>
  </section>`;
}

function html({ mockFetch = true } = {}) {
  const status = { state: 'observing', sync_running: false, stream_entity_count: 1, stream_mode: 'filtered', catalog_count: 1, suggested_count: 0, blocking_issue_count: 0, ignored_issue_count: 0, unresolved_count: 0, last_sync_at: 0, db_bytes: 8, auto_static: true, auto_runtime: true, apply_required: false };
  const bootstrap = `window.__polls=[];window.__lists=0;window.__rate=1;window.__setTimeout=window.setTimeout;window.setTimeout=function(fn,ms){if(ms===5000){window.__polls.push(fn);return 0}return window.__setTimeout.apply(window,arguments)};
    window.fetch=async(url)=>{url=String(url);var body;if(url.includes('/entities/issues'))body=Object.assign({items:[],dashboard_issue_count:0,blocking_issue_count:0,ignored_issue_count:0,dynamic_expressions:[]},window.__issues);else if(url.includes('/entities?')&&url.includes('filter=')){window.__lists++;if(window.__listStatus)return new Response(JSON.stringify({message:'busy'}),{status:window.__listStatus,headers:{'content-type':'application/json'}});body={items:window.__items||[],total:window.__total||0}}else if(/dashboard\\/entities(\\?|$)/.test(url))body={items:[{entity_id:'sensor.a',rate:window.__rate}],total:1};else body=${JSON.stringify(status)};return new Response(JSON.stringify(body),{status:200,headers:{'content-type':'application/json'}})};`;
  return `<!doctype html><html lang="en"><body>
    <script id="ha-i18n" type="application/json">{"locale":"en","strings":{},"languages":{}}</script>
    <script>${keepFocusSource}</script><script>${i18nSource.replaceAll('</script>', '<\\/script>')}</script><script>${(mockFetch ? bootstrap : '').replaceAll('</script>', '<\\/script>')}</script><script>${transportSource.replaceAll('</script>', '<\\/script>')}</script>
    <div id="entity-status"></div><input id="entity-search"><div id="entity-search-status"></div>
    <button id="entity-sync"></button><button id="entity-activate"></button><button id="entity-reset"></button><div id="entity-action-result"></div>
    <input id="entity-auto-static" type="checkbox"><input id="entity-auto-runtime" type="checkbox">
    <section id="entity-issues"><div id="entity-issues-summary"></div><div id="entity-issues-list"></div><button id="entity-issues-rescan"></button></section>
    <section id="entity-dynamic" hidden><div id="entity-dynamic-list"></div></section>
    ${table('current', 'subscribed')}${table('suggested', 'candidate')}
    <script>${entitiesSource.replaceAll('</script>', '<\\/script>')}</script></body></html>`;
}

test('Entities re-reads its lists when the family rows change and not otherwise', { skip: !fs.existsSync(chrome), timeout: 20_000 }, async () => {
  const browser = await chromium.launch({ executablePath: chrome, headless: true, args: ['--no-sandbox'] });
  try {
    const page = await browser.newPage();
    await page.setContent(html(), { waitUntil: 'load' });
    await page.waitForFunction(() => window.__polls.length === 1 && window.__lists === 2);
    const poll = () => page.evaluate(async () => { const next = window.__polls.length; window.__polls[next - 1](); await new Promise((resolve) => { const wait = () => (window.__polls.length > next ? resolve() : window.__setTimeout(wait, 5)); wait(); }); });

    await poll();
    await page.waitForTimeout(50);
    assert.equal(await page.evaluate(() => window.__lists), 2, 'unchanged rows re-read nothing');

    await page.evaluate(() => { window.__rate = 2; });
    await poll();
    await page.waitForFunction(() => window.__lists === 4, null, { timeout: 5_000 });

    const spoken = () => page.locator('.entity-msg').evaluateAll((nodes) => nodes.map((node) => node.getAttribute('aria-live')));
    assert.ok((await spoken()).every((live) => live !== 'polite'), 'a background refresh does not read out the row counts');
    await page.locator('[data-table="suggested"] th button').click();
    assert.equal((await spoken())[1], 'polite', 'sorting a table announces its row count');
    await page.waitForFunction(() => window.__lists === 5, null, { timeout: 5_000 });

    // Every later read answers the page, not the owner: a changed count is silent, and a failure is written once.
    await page.evaluate(() => {
      window.__spoken = [];
      const line = document.querySelector('[data-table="suggested"] .entity-msg');
      new MutationObserver(() => window.__spoken.push([line.getAttribute('aria-live'), line.textContent])).observe(line, { childList: true, characterData: true, subtree: true });
      window.__total = 9; window.__rate = 3;
    });
    await poll();
    await page.waitForFunction(() => window.__spoken.length === 1, null, { timeout: 5_000 });
    for (const rate of [4, 5, 6]) {
      const lists = await page.evaluate((next) => { window.__listStatus = 503; window.__rate = next; return window.__lists; }, rate);
      await poll();
      await page.waitForFunction((before) => window.__lists === before + 2, lists, { timeout: 5_000 });
      await page.waitForTimeout(50);
    }
    const written = await page.evaluate(() => window.__spoken);
    assert.deepEqual(written.map(([live]) => live), ['off', 'off'], 'a background read after a sort is not announced, and a repeated failure is not rewritten');
    assert.match(written[1][1], /This list could not be loaded/);

    await page.evaluate(() => { window.__listStatus = 0; });
    await page.locator('[data-table="suggested"] th button').click();
    assert.equal((await spoken())[1], 'polite', 'sorting again announces again');
    await page.locator('#entity-search').fill('light');
    await page.waitForFunction(() => [...document.querySelectorAll('.entity-msg')].every((line) => line.getAttribute('aria-live') !== 'polite'), null, { timeout: 5_000 });
  } finally {
    await browser.close();
  }
});

for (const [engine, type, options] of [['chromium', chromium, { executablePath: chrome, args: ['--no-sandbox'] }], ['webkit', webkit, {}]]) {
  test(`${engine}: promotion edits wait for the saved pair and preserve the other option across reloads`, { timeout: 30_000 }, async (t) => {
    const browser = await type.launch(options);
    t.after(() => browser.close());
    const page = await browser.newPage();
    page.setDefaultTimeout(5_000);
    const firstStatus = Promise.withResolvers();
    let failNextStatus = false;
    let saved = { auto_static: true, auto_runtime: false };
    const writes = [];
    await page.route('http://panel.test/entities', route => route.fulfill({ contentType: 'text/html', body: html({ mockFetch: false }) }));
    await page.route('**/api/v1/dashboard/**', async route => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith('/sync')) {
        await firstStatus.promise;
        if (failNextStatus) {
          failNextStatus = false;
          return route.fulfill({ status: 503, json: { error: 'unavailable' } });
        }
        return route.fulfill({ json: { state: 'observing', stream_entity_count: 1, catalog_count: 1, ...saved } });
      }
      if (path.endsWith('/policy')) {
        saved = route.request().postDataJSON();
        writes.push(saved);
        failNextStatus = saved.auto_runtime === saved.auto_static;
        return route.fulfill({ json: { ok: true, ...saved } });
      }
      return route.fulfill({ json: { items: [], total: 0 } });
    });

    const boxes = page.locator('#entity-auto-static, #entity-auto-runtime');
    const pending = page.waitForRequest('**/entities/sync');
    await page.goto('http://panel.test/entities');
    await pending;
    const disabled = await boxes.evaluateAll(nodes => nodes.map(node => node.disabled));
    firstStatus.resolve();
    assert.deepEqual(disabled, [true, true], 'neither option can be edited before the panel reports both values');

    async function checkPair(expected) {
      await page.locator('#entity-auto-static:enabled').waitFor();
      await page.locator('#entity-auto-runtime:enabled').waitFor();
      assert.deepEqual(await boxes.evaluateAll(nodes => nodes.map(node => node.checked)), [expected.auto_static, expected.auto_runtime]);
    }
    let expected = { ...saved };
    await checkPair(expected);
    // Each option changes once with its sibling on and once with its sibling off.
    for (const option of ['runtime', 'static', 'runtime', 'static']) {
      const key = 'auto_' + option;
      expected = { ...expected, [key]: !expected[key] };
      await page.locator('#entity-auto-' + option).click();
      await checkPair(expected);
      assert.deepEqual(writes.splice(0), [expected]);
      assert.equal(failNextStatus, false, 'the refresh after a successful save failed');
      if (option === 'static') {
        await page.reload();
        await checkPair(expected);
      }
    }
  });

  test(`${engine}: a keyboard user keeps their place in the entity rows`, { timeout: 30_000 }, async () => {
    const browser = await type.launch(options);
    try {
      const page = await browser.newPage();
      page.setDefaultTimeout(5_000);
      await page.setContent(html(), { waitUntil: 'load' });
      await page.waitForFunction(() => window.__polls.length === 1 && window.__lists === 2);
      const poll = () => page.evaluate(async () => { const next = window.__polls.length; window.__polls[next - 1](); await new Promise((resolve) => { const wait = () => (window.__polls.length > next ? resolve() : window.__setTimeout(wait, 5)); wait(); }); });
      const show = async (rows, rate) => {
        const lists = await page.evaluate(([names, next]) => { window.__items = names.map((entity_id) => ({ entity_id })); window.__total = names.length; window.__rate = next; return window.__lists; }, [rows, rate]);
        await poll();
        await page.waitForFunction((before) => window.__lists >= before + 2, lists);
        await drawn(page);
      };
      await show(['light.b', 'light.c'], 2);
      const current = page.locator('[data-table="current"]'), chosen = () => current.locator('.entity-select:checked').evaluateAll((ticks) => ticks.map((tick) => tick.dataset.id));
      await tabTo(page, current.locator('[data-id="light.c"].entity-select'));
      await page.keyboard.press('Space');
      assert.deepEqual(await chosen(), ['light.c']);
      await page.keyboard.press('Space');
      assert.deepEqual(await chosen(), []);
      // A refresh that puts another entity in this row's place leaves the person on their own entity.
      await show(['light.a', 'light.b', 'light.c'], 3);
      await page.keyboard.press('Space');
      assert.deepEqual(await chosen(), ['light.c']);
    } finally { await browser.close(); }
  });
  test(`${engine}: a keyboard user stays on a compatibility check's button while the panel repeats the list`, { timeout: 30_000 }, async () => {
    const browser = await type.launch(options);
    try {
      const page = await browser.newPage();
      page.setDefaultTimeout(5_000);
      const issues = (summary) => ({ items: ['one', 'two'].map((fingerprint) => ({ fingerprint, blocking: true, rule: summary, view_title: fingerprint })), blocking_issue_count: 2 });
      await page.setContent(html().replace('window.__polls=[]', `window.__issues=${JSON.stringify(issues('before'))};window.__polls=[]`), { waitUntil: 'load' });
      await page.waitForFunction(() => window.__polls.length === 1);
      const poll = () => page.evaluate(async () => { const next = window.__polls.length; window.__polls[next - 1](); await new Promise((resolve) => { const wait = () => (window.__polls.length > next ? resolve() : window.__setTimeout(wait, 5)); wait(); }); });
      const search = page.locator('.entity-issue[data-fingerprint="two"] .entity-issue-search');
      await search.waitFor();
      await tabTo(page, search);
      // The same list again, then one whose text changed.
      for (const summary of ['before', 'after']) {
        await page.evaluate((next) => { window.__issues = next; window.__rate += 1; }, issues(summary));
        await poll();
        await page.locator('.entity-issue[data-fingerprint="two"]', { hasText: summary }).waitFor();
        await drawn(page);
      }
      await page.keyboard.press('Enter');
      await page.waitForFunction(() => document.activeElement.id === 'entity-search');
    } finally { await browser.close(); }
  });
}

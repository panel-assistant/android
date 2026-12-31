import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const source = readFileSync(new URL('../../app/src/main/assets/setup.js', import.meta.url), 'utf8');
const url = 'http://panel.test/setup';

test('Changing only the area on a return visit preserves the saved dashboard', { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  // Energy is also the account's own default, which following it (a blank choice) must not turn into a fixed path.
  for (const [reload, changed] of [[true, '/energy'], [false, '/energy'], [false, '']]) {
    let stored = '/garden', listed = Promise.resolve();
    const saved = Promise.withResolvers();
    const page = await browser.newPage();
    page.setDefaultTimeout(4000);
    await page.route(url, route => route.fulfill({ contentType: 'text/html',
      body: `<!doctype html><html lang="en"><head><base href="/">${i18nBridge()}</head>
      <body data-ui-socket="ui"><ol id="wiz-dots"></ol><div id="wiz-step"></div><p class="wiz-escape"></p>
      <script src="/assets/setup.js"></script></body></html>` }));
    await page.route('**/assets/setup.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
    await page.routeWebSocket('**/ui', socket => socket.onMessage(async raw => {
      const { command_id, op, settings } = JSON.parse(raw);
      const reply = result => socket.send(JSON.stringify({ command_id, outcome: 'applied', result }));
      if (op === 'setup') reply({
        complete: true, next: null, repair: false,
        home_dashboard: { value: stored, answered: true },
        entity_filter: { relevant: true, answered: true, enabled: false },
        steps: ['ha_credentials', 'home_dashboard', 'entity_filter', 'render_proof']
          .map(stage => ({ stage, status: 'satisfied', detail: '' })),
      });
      else if (op === 'config.home_dashboards') await listed.then(() => reply({
        queried: true, default: { explicit: true, path: '/energy' },
        items: [{ path: '/garden', title: 'Garden' }, { path: '/energy', title: 'Energy' }],
      }));
      else if (op === 'config.ha_area') reply({
        queried: true, editable: true, requested: 'Hall', device: { found: true, area_name: 'Hall' },
        areas: [{ name: 'Hall' }, { name: 'Kitchen' }],
      });
      else if (op === 'settings') saved.resolve(settings);
      else reply({});
    }));
    await page.goto(url);
    const revisit = page.getByRole('link', { name: 'Dashboard', exact: true });
    const picker = page.locator('#wiz-home_dashboard');
    await revisit.click();
    assert.equal(await picker.inputValue(), stored);
    await page.getByRole('link', { name: /Continue setup/ }).click();
    await page.getByRole('link', { name: 'Configure the panel' }).waitFor();

    stored = changed; // another settings client changes the panel while this tab is on Done
    if (reload) await page.reload();
    const list = Promise.withResolvers();
    listed = list.promise;
    await revisit.click();
    await page.getByText('Fetching your dashboards from Home Assistant').waitFor();
    const use = page.locator('button.wiz-primary');
    assert.equal(await use.isDisabled(), true, 'nothing can be saved before the page shows it');
    list.resolve();
    const shown = await picker.inputValue();
    await page.locator('#wiz-ha_area').selectOption('Kitchen');
    await use.click();
    const write = await saved.promise;
    assert.equal(write.ha_area, 'Kitchen');
    assert.deepEqual({ shown, saved: write.home_dashboard ?? stored }, { shown: stored, saved: stored });
    await page.close();
  }
});

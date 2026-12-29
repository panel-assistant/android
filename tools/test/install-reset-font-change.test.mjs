import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const source = readFileSync(new URL('../../app/src/main/assets/install.js', import.meta.url), 'utf8');
const url = 'http://panel.test/install';

test('Changing only text size after Reset leaves display density at its default', { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  // A device without a recommended density. The reset card renders its firmware default.
  let reset = false;
  const applied = Promise.withResolvers();
  const page = await browser.newPage();
  page.setDefaultTimeout(4000);
  await page.route(url, route => route.fulfill({ contentType: 'text/html',
    body: `<!doctype html><html lang="en"><head><base href="/">${i18nBridge()}</head>
    <body data-ui-socket="ui"><div class="card" id="cfg-display">
      <form method="post" action="api/v1/display/density">
        <input name="density" type="number" min="80" max="640" value="${reset ? 240 : 320}">
        <input name="font" type="number" min="0.5" max="1.5" step="0.05" value="${reset ? 1 : 1.1}">
        <button type="submit">Apply</button>
        <button type="submit" name="action" value="reset" formnovalidate>Reset</button>
      </form></div>
    <script src="/assets/install.js"></script></body></html>` }));
  await page.route('**/assets/install.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
  await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
    const { command_id, op, args } = JSON.parse(raw);
    const reply = result => socket.send(JSON.stringify({ command_id, outcome: 'applied', result }));
    if (op !== 'display.density') return reply({});
    if (args.action === 'reset') {
      reset = true;
      reply({ ok: true, status: 'applied', message: 'Applied.', return_to: 'install#cfg-display' });
    } else applied.resolve(args);
  }));
  await page.goto(url);
  const density = page.locator('input[name=density]');
  assert.equal(await density.inputValue(), '320');
  // The page reloads itself, so the card shows the panel's new values and its buttons work again.
  await Promise.all([page.waitForEvent('load'), page.getByRole('button', { name: 'Reset' }).click()]);
  assert.equal(page.url(), url + '#cfg-display');
  assert.equal(await page.getByRole('button', { name: 'Reset' }).isEnabled(), true);
  assert.equal(reset, true);
  const shown = await density.inputValue();
  await page.locator('input[name=font]').fill('1.2');
  await page.getByRole('button', { name: 'Apply' }).click();
  const write = await applied.promise;
  assert.equal(write.font, '1.2');
  assert.deepEqual({ shown, applied: write.density ?? '240' }, { shown: '240', applied: '240' });
  await page.close();
});

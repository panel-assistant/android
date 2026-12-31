import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const source = readFileSync(new URL('../../app/src/main/assets/setup.js', import.meta.url), 'utf8');
const url = 'http://panel.test/setup';

test('Save never submits a discovered server absent from the visible field', { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  const address = 'http://discovered.test:8123';
  const journey = { complete: false, next: 'ha_url', discovery: {}, steps: [
    { stage: 'ha_url', status: 'blocked', detail: '' },
    { stage: 'ha_credentials', status: 'blocked', detail: '' },
  ] };

  for (const focusFirst of [false, true]) {
    const discovery = Promise.withResolvers();
    const subscribed = Promise.withResolvers();
    const saved = Promise.withResolvers();
    const page = await browser.newPage();
    page.setDefaultTimeout(4000);
    await page.route(url, route => route.fulfill({ contentType: 'text/html',
      body: `<!doctype html><html lang="en"><head><base href="/">${i18nBridge()}</head>
      <body data-ui-socket="ui"><ol id="wiz-dots"></ol><div id="wiz-step"></div><p class="wiz-escape"></p>
      <script src="/assets/setup.js"></script></body></html>` }));
    await page.route('**/assets/setup.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
    await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
      const { command_id, op, settings } = JSON.parse(raw);
      const reply = result => socket.send(JSON.stringify({ command_id, outcome: 'applied', result }));
      if (op === 'subscribe') {
        reply({ subscription: command_id });
        subscribed.resolve(value => socket.send(JSON.stringify({
          subscription: command_id, observations: [{ state: 'known', value }],
        })));
      } else if (op === 'setup') reply(journey);
      else if (op === 'config.discovery') discovery.resolve(reply);
      else if (op === 'settings') saved.resolve(settings.ha_url);
      else reply({});
    }));
    await page.goto(url);
    const field = page.locator('#wiz-ha_url');
    assert.equal(await field.inputValue(), '');
    if (focusFirst) await field.click();
    const dot = await page.locator('#wiz-dots [aria-current]').elementHandle();
    const publish = await subscribed.promise;
    const deliver = await discovery.promise;
    deliver({ ha_url: address });
    // The next socket message redraws the progress strip after discovery was delivered.
    const next = { ...journey, steps: [journey.steps[0], { ...journey.steps[1], status: 'unknown' }] };
    publish({ setup: next, 'ha.oauth.status': { in_flight: false } });
    await dot.waitForElementState('hidden');
    const visible = await field.inputValue();
    if (!focusFirst) assert.equal(visible, address);
    await page.getByRole('button', { name: 'Save and continue' }).click();
    const result = await Promise.race([
      saved.promise,
      page.locator('#wiz-err:not(:empty)').waitFor().then(() => null),
    ]);
    assert.equal(result, visible || null, 'an empty address requires validation before saving');
    await page.close();
  }
});

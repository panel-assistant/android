import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const source = readFileSync(new URL('../../app/src/main/assets/setup.js', import.meta.url), 'utf8');
const url = 'http://panel.test/setup';

const markup = `<!doctype html><html lang="en"><head><base href="/">${i18nBridge()}</head>
  <body data-ui-socket="ui"><ol id="wiz-dots"></ol><div id="wiz-step"></div><p class="wiz-escape"></p>
  <script src="/assets/setup.js"></script></body></html>`;

test('Browser sign-in uses the server in the latest Setup update', { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  const current = 'http://current.test:8123';
  const journey = (address, signIn = 'blocked') => ({ complete: false, repair: false, next: 'ha_credentials', steps: [
    { stage: 'ha_url', status: 'satisfied', detail: address },
    { stage: 'ha_credentials', status: signIn, detail: '' },
  ] });

  // The last case is a page the browser kept in the background: it follows the panel again but has heard nothing yet.
  for (const [initial, missed] of [[current, false], ['http://previous.test:8123', false], ['http://previous.test:8123', true]]) {
    let address = initial;
    let subscribed = Promise.withResolvers();
    const started = Promise.withResolvers();
    const page = await browser.newPage();
    page.setDefaultTimeout(4000);
    await page.route(url, route => route.fulfill({ contentType: 'text/html', body: markup }));
    await page.route('**/assets/setup.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
    await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
      const { command_id, op, args } = JSON.parse(raw);
      const reply = result => socket.send(JSON.stringify({ command_id, outcome: 'applied', result }));
      if (op === 'subscribe') {
        reply({ subscription: command_id });
        subscribed.resolve(value => socket.send(JSON.stringify({
          subscription: command_id, observations: [{ state: 'known', value }],
        })));
      } else if (op === 'setup') reply(journey(address));
      else if (op === 'ha.oauth.start') started.resolve(args);
      else reply({});
    }));
    await page.goto(url);
    const button = page.getByRole('button', { name: 'Sign in from this browser' });
    await button.waitFor();
    const dot = await page.locator('#wiz-dots [aria-current]').elementHandle();
    const publish = await subscribed.promise;
    if (missed) {
      subscribed = Promise.withResolvers();
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true })));
      address = current;
      await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
      await subscribed.promise;
    } else {
      address = current;
      publish({ setup: journey(current, 'in_flight'), 'ha.oauth.status': { in_flight: false } });
      // Wait for Setup to consume the update, even though the step has not changed.
      await dot.waitForElementState('hidden');
    }
    await button.click();
    const request = await started.promise;
    assert.equal(request.return_surface, 'setup');
    assert.equal(request.ha_url, current);
    await page.close();
  }
});

for (const [when, late] of [['before it opens', false], ['while it is open', true]])
test('Sign-in reopened from completed Setup uses a server changed ' + when, { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  const started = Promise.withResolvers();
  let address = 'http://previous.test:8123';
  const page = await browser.newPage();
  page.setDefaultTimeout(4000);
  await page.route(url, route => route.fulfill({ contentType: 'text/html', body: markup }));
  await page.route('**/assets/setup.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
  await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
    const { command_id, op, args } = JSON.parse(raw);
    if (op === 'ha.oauth.start') started.resolve(args);
    socket.send(JSON.stringify({ command_id, outcome: 'applied', result: op !== 'setup' ? {} : {
      complete: true, next: null, repair: false, steps: [
        { stage: 'ha_url', status: 'satisfied', detail: address },
        { stage: 'ha_credentials', status: 'satisfied', detail: '' },
        { stage: 'render_proof', status: 'satisfied', detail: '' },
      ] } }));
  }));
  await page.goto(url);
  await page.getByRole('link', { name: 'Configure the panel' }).waitFor();
  const change = () => { address = 'http://current.test:8123'; }; // elsewhere, and no message tells this page
  if (!late) change();
  await page.locator('#wiz-dots a[href="#signin"]').click();
  const button = page.getByRole('button', { name: 'Sign in from this browser' });
  await button.waitFor();
  if (late) change();
  await button.click();
  assert.equal((await started.promise).ha_url, address);
});

test('Sign-in says so when the panel cannot be reached', { timeout: 20_000 }, async (t) => {
  const browser = await chromium.launch({ executablePath: process.env.CHROME || '/usr/bin/chromium' });
  t.after(() => browser.close());
  let lost = false;
  const page = await browser.newPage();
  page.setDefaultTimeout(4000);
  await page.route(url, route => route.fulfill({ contentType: 'text/html', body: markup }));
  await page.route('**/assets/setup.js', route => route.fulfill({ contentType: 'application/javascript', body: source }));
  await page.routeWebSocket('**/ui', socket => socket.onMessage(raw => {
    const { command_id, op } = JSON.parse(raw);
    if (lost) return socket.send(JSON.stringify({ command_id, outcome: 'failed' }));
    socket.send(JSON.stringify({ command_id, outcome: 'applied', result: op !== 'setup' ? {} : {
      complete: false, next: 'ha_credentials', repair: false, steps: [
        { stage: 'ha_url', status: 'satisfied', detail: 'http://current.test:8123' },
        { stage: 'ha_credentials', status: 'blocked', detail: '' },
      ] } }));
  }));
  await page.goto(url);
  const button = page.getByRole('button', { name: 'Sign in from this browser' });
  await button.waitFor();
  lost = true;
  await button.click();
  await page.getByText('reach the panel').waitFor();
  assert.equal(await button.isEnabled(), true);
});

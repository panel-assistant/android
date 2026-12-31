// The Dashboard's screenshot card: the overlay, taps through it, capture failures, and in the sidebar the last
// capture shown through the transport while a live one is taken.
import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { browserTest, chrome, json, startHarness as startHarnessWith } from './fixtures/browser-harness.mjs';
import { initialScreenshot } from './fixtures/screenshot-images.mjs';
import { screenshotFixture, screenshotRoutes } from './fixtures/dashboard-screenshot.mjs';
import { tabTo } from './fixtures/keyboard.mjs';

const startHarness = (routes, pageFixture) => startHarnessWith(routes, pageFixture);

browserTest('Loaded screenshot opens a fitted modal and one exact click replaces both images', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 420 } });
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  const link = page.locator('#shotcard .shot');
  await link.click();
  const dialog = page.locator('#screenshot-dialog');
  await dialog.waitFor({ state: 'visible' });
  await page.getByRole('dialog', { name: 'Screenshot · live panel' }).waitFor();
  assert.equal(await page.getByRole('button', { name: 'Close' }).evaluate((element) => document.activeElement === element), true);
  const headerLayout = await dialog.locator('.screenshot-dialog-bar').evaluate((bar) => {
    const title = bar.querySelector('h2').getBoundingClientRect();
    const refresh = bar.querySelector('.screenshot-dialog-refresh').getBoundingClientRect();
    const close = bar.querySelector('.screenshot-dialog-close').getBoundingClientRect();
    return { titleLeft: title.left, refreshLeft: refresh.left, closeLeft: close.left, closeRight: close.right, barRight: bar.getBoundingClientRect().right };
  });
  assert.ok(headerLayout.titleLeft < headerLayout.refreshLeft, `title should be left aligned: ${JSON.stringify(headerLayout)}`);
  assert.ok(headerLayout.refreshLeft < headerLayout.closeLeft, `Close should follow Refresh: ${JSON.stringify(headerLayout)}`);
  assert.ok(headerLayout.closeRight <= headerLayout.barRight, `Close should be rightmost: ${JSON.stringify(headerLayout)}`);
  const image = page.locator('#screenshot-dialog-image');
  const box = await image.boundingBox();
  assert.ok(box.width <= 478 && box.height <= 320, `unexpected modal image bounds ${JSON.stringify(box)}`);
  const natural = await image.evaluate((element) => ({ width: element.naturalWidth, height: element.naturalHeight }));
  const clientX = Math.floor(box.x + box.width * 0.37);
  const clientY = Math.floor(box.y + box.height * 0.61);
  const x = Math.floor((clientX - box.x) * natural.width / box.width);
  const y = Math.floor((clientY - box.y) * natural.height / box.height);
  await page.mouse.click(clientX, clientY);
  await page.locator('#screenshot-dialog-status').getByText('Screenshot updated.').waitFor();
  assert.deepEqual(calls.filter((call) => call.path === '/api/v1/input'), [
    { method: 'POST', path: '/api/v1/input', body: `x=${x}&y=${y}&capture=1`, contentType: 'application/x-www-form-urlencoded' },
  ]);
  assert.equal(await dialog.getAttribute('data-input-id'), 'tap-17');
  assert.equal(await dialog.getAttribute('data-input-route'), 'accessibility');
  assert.equal(await dialog.getAttribute('data-screenshot-route'), 'daemon');
  assert.equal(await dialog.getAttribute('data-screenshot-id'), 'a'.repeat(64));
  const cardSrc = await page.locator('#shotcard img').getAttribute('src');
  assert.match(cardSrc, /^blob:/);
  assert.equal(await image.getAttribute('src'), cardSrc);

  await page.getByRole('button', { name: 'Close' }).click();
  assert.equal(await link.evaluate((element) => document.activeElement === element), true);
  await link.click();
  assert.ok((await image.evaluate((element) => element.naturalWidth)) > 0);
  await page.keyboard.press('Escape');
  assert.equal(await link.evaluate((element) => document.activeElement === element), true);
});

browserTest('Keyboard activation opens the overlay without injecting a tap', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').focus();
  await page.keyboard.press('Enter');
  await page.locator('#screenshot-dialog').waitFor({ state: 'visible' });
  await page.keyboard.press('Enter');
  await page.waitForTimeout(100);
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 0);
});

// In the sidebar the page has no cached image URL it can load itself (only the transport reaches the panel), so
// the last capture must come through the transport, or a failed or slow live capture leaves the card empty.
browserTest('In the sidebar a failed live capture still shows the last capture', async (t) => {
  const id = 'c'.repeat(64);
  const calls = [];
  const harness = await startHarness(screenshotRoutes({
    calls,
    screenshot: (path, request) => (new URL(request.url, 'http://panel.test').searchParams.get('cached') === id
      ? { status: 200, headers: { 'content-type': 'image/png' }, body: initialScreenshot }
      : { status: 503, headers: { 'content-type': 'text/plain' }, body: 'screenshot-unavailable\n' }),
  }), () => screenshotFixture()
    .replace('<body>', '<body data-hydrate="1" data-ui-relay><div id="bannerzone"></div>')
    .replace('<img src="/initial.png" ', '<img '));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.route('**/api/v1/info*', (route) => route.fulfill({ status: 200, contentType: 'application/json',
    body: JSON.stringify({ banners: '', cards: {}, controls: '', shot: true, shotCached: `api/v1/screenshot.png?cached=${id}` }) }));
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.waitForFunction(() => {
    const shot = document.querySelector('#shotcard .shot'), image = shot && shot.querySelector('img');
    return !!(shot && shot.classList.contains('loaded') && image.complete && image.naturalWidth > 0);
  });
  assert.ok(calls.some((call) => call.path === '/api/v1/screenshot.png'), 'a live capture was asked for too');
});

// A warm render does not hydrate, so in the sidebar the card itself names the last capture.
browserTest('In the sidebar a warm Dashboard shows the last capture when the live one fails', async (t) => {
  const id = 'd'.repeat(64);
  const harness = await startHarness(screenshotRoutes({
    screenshot: (path, request) => (new URL(request.url, 'http://panel.test').searchParams.get('cached') === id
      ? { status: 200, headers: { 'content-type': 'image/png' }, body: initialScreenshot }
      : { status: 503, headers: { 'content-type': 'text/plain' }, body: 'screenshot-unavailable\n' }),
  }), () => screenshotFixture()
    .replace('<body>', '<body data-ui-relay>')
    .replace('data-capture-ok="0">', `data-capture-ok="1" data-cached-shot="api/v1/screenshot.png?cached=${id}">`)
    .replace('<img src="/initial.png" ', '<img '));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.waitForFunction(() => {
    const shot = document.querySelector('#shotcard .shot'), image = shot && shot.querySelector('img');
    return !!(shot && shot.classList.contains('loaded') && image.complete && image.naturalWidth > 0);
  });
});

browserTest('Missing, modified and unsupported screenshot activations retain the ordinary link', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture({ supported: false }));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  const unsupportedPopupPromise = page.waitForEvent('popup');
  await page.locator('#shotcard .shot').click();
  const unsupportedPopup = await unsupportedPopupPromise;
  await unsupportedPopup.waitForLoadState('load');
  assert.equal(new URL(unsupportedPopup.url()).pathname, '/api/v1/screenshot.png');
  await unsupportedPopup.close();

  await page.evaluate(() => { HTMLDialogElement.prototype.showModal = function() { this.setAttribute('open', ''); }; setupScreenshotOverlay(); });
  await page.locator('#shotcard .shot').evaluate((element) => element.classList.remove('loaded'));
  const missingPopupPromise = page.waitForEvent('popup');
  await page.locator('#shotcard .shot').click();
  const missingPopup = await missingPopupPromise;
  await missingPopup.waitForLoadState('load');
  assert.equal(new URL(missingPopup.url()).pathname, '/api/v1/screenshot.png');
  await missingPopup.close();
  const fallback = await page.locator('#shotcard .shot').evaluate((element) => {
    const image = element.querySelector('img');element.classList.add('loaded');image.src='/initial.png';
    const modified = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0, ctrlKey: true }); element.dispatchEvent(modified);
    return { modified: modified.defaultPrevented };
  });
  assert.deepEqual(fallback, { modified: false });
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 0);
});

browserTest('A legacy security marker does not disable screenshot taps', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture({ hardened: true }));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog').waitFor({ state: 'visible' });
  assert.equal(await page.locator('#screenshot-dialog-status').textContent(), 'Click the screenshot to tap the panel.');
  await page.locator('#screenshot-dialog-image').click({ position: { x: 5, y: 5 } });
  await page.getByText('Screenshot updated.').waitFor();
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
});

browserTest('Tap admission failure retains the image and does not capture or retry', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls, input: async () => json({ error: 'rest_api_off' }, 403) }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  const original = await page.locator('#shotcard img').getAttribute('src');
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('This page can only view the panel').waitFor({ timeout: 2000 });
  assert.equal(await page.locator('#shotcard img').getAttribute('src'), original);
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
  assert.equal(calls.filter((call) => call.path === '/api/v1/screenshot.png').length, 0);
});

browserTest('The local socket reports admission refusals without retrying a tap or using HTTP', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture()
    .replace('<body>', '<body data-ui-socket="ui">')
    .replace('<div id="ctlzone"></div>', `<div id="ctlzone"><button onclick="act('dashboard')">Show dashboard</button></div>`));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  const ops = [];
  await page.routeWebSocket('**/ui', (socket) => {
    socket.onMessage((raw) => {
      const { op, command_id } = JSON.parse(raw);
      ops.push(op);
      if (op === 'input' || op === 'action.dashboard') {
        socket.send(JSON.stringify({ command_id, outcome: 'refused', code: 'not_commandable', status: 403, result: { error: 'rest_api_off' } }));
      } else {
        socket.send(JSON.stringify({ command_id, outcome: 'applied', result: {} }));
      }
    });
  });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  const original = await page.locator('#shotcard img').getAttribute('src');
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('This page can only view the panel').waitFor({ timeout: 2000 });
  assert.equal(await page.locator('#shotcard img').getAttribute('src'), original);
  assert.equal(ops.filter((op) => op === 'input').length, 1);
  assert.equal(ops.filter((op) => op === 'screenshot').length, 0);
  assert.deepEqual(calls, []);
  await page.getByRole('button', { name: 'Close' }).click();
  await page.getByRole('button', { name: 'Show dashboard' }).click();
  await page.locator('#ctlmsg', { hasText: 'This page can only view the panel' }).waitFor({ timeout: 2000 });
});

browserTest('Controls and remote debugging say what is known when the panel refuses, fails or does not answer', async (t) => {
  const harness = await startHarness(screenshotRoutes({}), () => screenshotFixture()
    .replace('<body>', '<body data-ui-socket="ui">'));
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  let answer = { outcome: 'applied', result: {} };
  await page.routeWebSocket('**/ui', (socket) => {
    socket.onMessage((raw) => {
      const { op, kind, command_id } = JSON.parse(raw);
      const asked = kind === 'command' || op === 'inspect.start' || op === 'inspect.stop';
      socket.send(JSON.stringify({ command_id, ...(asked ? answer : { outcome: 'applied', result: {} }) }));
    });
  });
  page.on('dialog', (dialog) => dialog.accept());
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  // The sidebar answers a request it lost this way: the panel may have acted on it.
  const lost = { outcome: 'failed', code: 'failed', result: null };
  for (const [reply, call, target, text] of [
    [{ outcome: 'refused', code: 'not_commandable', status: 409, result: { error: 'device-credential' } }, "act('reboot')", '#ctlmsg', 'has a screen lock'],
    [lost, "act('reboot')", '#ctlmsg', 'normal while it reboots'],
    [lost, "act('reload')", '#ctlmsg', 'may or may not have run'],
    [{ outcome: 'failed', code: 'hardware_unavailable' }, "act('reload')", '#ctlmsg', '(hardware_unavailable)'],
    [lost, 'inspStart()', '#insthint', 'may or may not be on'],
    [lost, 'inspStop()', '#insthint', 'may still be open'],
    [{ outcome: 'applied', result: { status: 'failed', running: true, port: 9222 } }, 'inspStart()', '#insthint', 'may still be open'],
    [{ outcome: 'applied', result: { status: 'failed', running: false, port: 9222 } }, 'inspStart()', '#insthint', 'could not be started'],
  ]) {
    answer = reply;
    await page.evaluate(call);
    await page.locator(target, { hasText: text }).waitFor();
  }
});

browserTest('Confirmed capture failure performs one delayed safe GET and never retries the tap', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({
    calls,
    input: async () => ({ status: 503, headers: { 'content-type': 'application/json', 'X-ha-paneld-Input-Route': 'su' }, body: '{}' }),
  }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_500);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('Screenshot updated.').waitFor();
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
  assert.equal(calls.filter((call) => call.path === '/api/v1/screenshot.png').length, 1);
});

browserTest('Ambiguous network failure performs one safe screenshot GET without retrying input', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_500);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.evaluate(() => {
    const realFetch = window.fetch;
    window.inputAttempts = 0;
    window.fetch = (url, options) => {
      if (url === 'api/v1/input') { window.inputAttempts++; return Promise.reject(new TypeError('network unavailable')); }
      return realFetch(url, options);
    };
  });
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('The panel did not confirm the tap. This screenshot is new, so check it before you tap again.').waitFor();
  assert.equal(await page.evaluate(() => window.inputAttempts), 1);
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 0);
  assert.equal(calls.filter((call) => call.path === '/api/v1/screenshot.png').length, 1);
});

for (const [engine, type, options] of [['chromium', chromium, { executablePath: chrome }], ['webkit', webkit, {}]]) browserTest(`${engine}: Refresh in the dialog says when no new picture came, until one does`, async (t) => {
  let fails = true;
  const harness = await startHarness(screenshotRoutes({
    screenshot: async (path, request, fresh) => (fails ? { status: 503, headers: { 'content-type': 'text/plain' }, body: 'screenshot-unavailable\n' }
      : { status: 200, headers: { 'content-type': 'image/png' }, body: await fresh }),
  }), () => screenshotFixture());
  const browser = await type.launch(options);
  const page = await browser.newPage();
  page.setDefaultTimeout(10_000);  // WebKit on a busy CI machine can take seconds to answer
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  await page.getByRole('button', { name: 'Refresh' }).click();
  await page.locator('#screenshot-dialog-status.error', { hasText: 'could not be refreshed' }).waitFor();
  // Reaching the old picture with the keyboard does not take that away, nor does closing it and opening it again.
  const image = page.locator('#screenshot-dialog-image'), warning = page.locator('#screenshot-dialog-status.error', { hasText: 'could not be refreshed' });
  for (let opened = 0; opened < 2; opened++) {
    await tabTo(page, image);
    await page.locator('.screenshot-dialog-cross').waitFor();
    assert.equal(await warning.count(), 1, `opened ${opened} times again`);
    await page.keyboard.press('Escape');
    await image.waitFor({ state: 'hidden' });
    await page.keyboard.press('Enter');
    await image.waitFor();
  }
  fails = false;
  await page.getByRole('button', { name: 'Refresh' }).click();
  await page.locator('#screenshot-dialog-status:not(.error)', { hasText: 'Screenshot updated.' }).waitFor();
});

browserTest('A tap the panel could not confirm does not invite a second tap', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({
    calls, input: async () => json({ ok: false, error: 'tap-failed' }, 502),
  }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_500);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('check the picture before you tap again').waitFor();
});

browserTest('An expired queued tap is reported as not accepted without a fallback capture', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({
    calls,
    input: async () => json({ ok: false, error: 'tap-expired' }, 504),
  }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('The tap was not carried out. Wait a moment, then tap again.').waitFor({ timeout: 2000 });
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
  assert.equal(calls.filter((call) => call.path === '/api/v1/screenshot.png').length, 0);
});

browserTest('Duplicate overlay clicks stay single-flight while the combined response is pending', async (t) => {
  const calls = [];
  const harness = await startHarness(screenshotRoutes({ calls, input: async (_path, _request, fresh) => {
    await new Promise((resolve) => setTimeout(resolve, 300));
    return { status: 200, headers: { 'content-type': 'image/png' }, body: await fresh };
  } }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.locator('#shotcard .shot').click();
  const image = page.locator('#screenshot-dialog-image');
  await image.dblclick({ position: { x: 9, y: 9 }, delay: 20 });
  await page.getByText('Screenshot updated.').waitFor();
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
});

browserTest('An older background capture cannot overwrite the post-tap screenshot', async (t) => {
  const calls = [];
  const oldCapture = initialScreenshot;
  const harness = await startHarness(screenshotRoutes({ calls, screenshot: async () => {
    await new Promise((resolve) => setTimeout(resolve, 350));
    return { status: 200, headers: { 'content-type': 'image/png' }, body: await oldCapture };
  } }), () => screenshotFixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
  await page.evaluate(() => refreshScreenshot(document.getElementById('shotcard')));
  await page.locator('#shotcard .shot').click();
  await page.locator('#screenshot-dialog-image').click({ position: { x: 8, y: 8 } });
  await page.getByText('Screenshot updated.').waitFor();
  const postTapSize = await page.locator('#shotcard img').evaluate((image) => [image.naturalWidth, image.naturalHeight]);
  await page.waitForTimeout(450);
  assert.deepEqual(await page.locator('#shotcard img').evaluate((image) => [image.naturalWidth, image.naturalHeight]), postTapSize);
  assert.equal(calls.filter((call) => call.path === '/api/v1/input').length, 1);
  assert.equal(calls.filter((call) => call.path === '/api/v1/screenshot.png').length, 1);
});

for (const [engine, type, options] of [['chromium', chromium, { executablePath: chrome }], ['webkit', webkit, {}]]) {
  browserTest(`${engine}: the keyboard taps a chosen point on the screenshot`, async (t) => {
    const calls = [];
    const harness = await startHarness(screenshotRoutes({ calls }), () => screenshotFixture());
    const browser = await type.launch(options);
    const page = await browser.newPage({ viewport: { width: 480, height: 420 } });
    page.setDefaultTimeout(3_000);
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    await page.goto(harness.url, { waitUntil: 'load', timeout: 5_000 });
    const link = page.locator('#shotcard .shot'), image = page.locator('#screenshot-dialog-image'), cross = page.locator('.screenshot-dialog-cross');
    await tabTo(page, link);
    await page.keyboard.press('Enter');
    assert.equal(await cross.isVisible(), false, 'the cross shows only while the picture has keyboard focus');
    await tabTo(page, image);
    await cross.waitFor();
    await page.locator('#screenshot-dialog-status').getByText('Move the cross with the arrow keys').waitFor();
    for (const key of ['ArrowRight', 'ArrowRight', 'ArrowUp', 'Shift+ArrowUp']) await page.keyboard.press(key);
    const natural = await image.evaluate((element) => ({ width: element.naturalWidth, height: element.naturalHeight }));
    const aimed = () => calls.filter((call) => call.path === '/api/v1/input').map((call) => new URLSearchParams(call.body));
    await page.keyboard.press('Enter');
    await page.locator('#screenshot-dialog-status').getByText('Screenshot updated.').waitFor();
    assert.equal(aimed().length, 1);
    assert.ok(Math.abs(Number(aimed()[0].get('x')) - natural.width * 0.6) <= 1, `x ${aimed()[0]}`);
    assert.ok(Math.abs(Number(aimed()[0].get('y')) - natural.height * 0.44) <= 1, `y ${aimed()[0]}`);
    // The picture was replaced by the tap's own; the next Enter taps again from the same place.
    await page.keyboard.press('Enter');
    for (let i = 0; i < 30 && aimed().length < 2; i++) await page.waitForTimeout(100);
    assert.equal(aimed().length, 2);
    await page.keyboard.press('Escape');
    await page.keyboard.press('Enter');
    await image.waitFor();
  });
}

import assert from 'node:assert/strict';
import { readFileSync, mkdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

const asset = readFileSync(fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
const notification = (id = 'laundry', message = 'The washing machine has finished.') => ({ id, title: 'Laundry ready', message });
const show = (page, value) => page.evaluate((value) => window.__panelNotifications.show(value), value);
const mainBox = (page) => page.locator('home-assistant-main').boundingBox();
const settle = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
const ready = (page) => page.waitForFunction(() => window.notificationEvents?.at(-1)?.payload.ready === true);

for (const engine of Object.keys(engines)) {
  test(`${engine}: notification reader protects the dashboard and the message being read`, async (t) => {
    const browser = await launch(engine);
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
    await page.setContent('<home-assistant></home-assistant>');
    await page.evaluate(() => {
      document.querySelector('home-assistant').attachShadow({ mode: 'open' }).innerHTML = '<style>home-assistant-main{position:fixed;inset:0;display:block}header{position:fixed;top:0;height:56px}button{margin-top:80px}</style><home-assistant-main><header>Dashboard</header><button id="dashboard-control" onclick="this.textContent=\'Kitchen\'">Overview</button></home-assistant-main>';
      window.notificationEvents = [];
      window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
      window.__panelNotificationStrings = { close: 'Fermer', dismiss: 'Effacer' };
    });
    await page.addScriptTag({ content: asset });
    await ready(page);
    const before = await page.locator('#dashboard-control').boundingBox();
    assert.equal((await mainBox(page)).y, 48);
    assert.equal(await show(page, notification()), true);
    assert.deepEqual(await page.locator('#dashboard-control').boundingBox(), before);
    assert.equal(await show(page, notification('replacement', '<img src=x onerror="window.unsafe=true">')), true);
    await page.locator('#notification-toggle').click();
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    assert.equal(await page.evaluate(() => !!window.unsafe), false);
    assert.equal(await show(page, notification('busy')), false);
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    await page.getByRole('button', { name: 'Fermer' }).click();
    assert.equal(await page.locator('#notification-toggle').isEnabled(), true);
    assert.deepEqual(await page.locator('#dashboard-control').boundingBox(), before);
    assert.equal(await show(page, notification('long', 'A long reminder. '.repeat(200))), true);
    await page.locator('#notification-toggle').click();
    const close = await page.getByRole('button', { name: 'Fermer' }).boundingBox();
    assert.ok(close.height >= 48 && close.y + close.height <= 480);
    const expanded = await mainBox(page);
    await page.evaluate(() => { const now = Date.now; Date.now = () => now() + 300001; document.dispatchEvent(new Event('visibilitychange')); });
    assert.equal(await page.locator('#notification-dismiss').isEnabled(), false);
    assert.deepEqual(await mainBox(page), expanded, 'expiry leaves the reader open until Close');
    await page.getByRole('button', { name: 'Fermer' }).click();
    assert.equal(await show(page, notification('dismiss')), true);
    await page.locator('#notification-toggle').click();
    await page.getByRole('button', { name: 'Effacer' }).click();
    assert.equal(await page.locator('#notification-toggle').isEnabled(), false);
    await page.locator('#dashboard-control').click();
    assert.equal(await page.locator('#dashboard-control').textContent(), 'Kitchen');
    await page.evaluate(() => { window.removedMain = document.querySelector('home-assistant').shadowRoot.querySelector('home-assistant-main'); window.removedMain.remove(); });
    await page.waitForFunction(() => window.notificationEvents.at(-1).payload.ready === false);
    assert.equal(await show(page, notification('detached')), false);
    await page.evaluate(() => document.querySelector('home-assistant').shadowRoot.append(window.removedMain));
    await ready(page);
    await page.evaluate(() => window.__panelNotifications.teardown());
    assert.equal(await page.locator('panel-assistant-notification-surface').count(), 0);
    assert.equal((await mainBox(page)).y, 0);
    assert.equal(await show(page, notification('stopped')), false);
  });

  test(`${engine}: mounted Home Assistant keeps navigation, kiosk controls and themes usable`, { skip: !process.env.NOTIFICATIONS_HA_URL || !process.env.NOTIFICATIONS_HA_TOKEN_FILE }, async (t) => {
    const url = process.env.NOTIFICATIONS_HA_URL.replace(/\/$/, '');
    const dashboard = process.env.NOTIFICATIONS_HA_DASHBOARD || '/panel-notifications-preview/overview';
    const tokenDocument = JSON.parse(readFileSync(process.env.NOTIFICATIONS_HA_TOKEN_FILE, 'utf8'));
    const token = tokenDocument.token;
    const browser = await launch(engine);
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
    page.setDefaultTimeout(15000);
    await page.addInitScript(({ token, asset, url }) => {
      if (location.origin !== url) return;
      localStorage.hassTokens = JSON.stringify({ access_token: token, token_type: 'Bearer', expires_in: 172800, hassUrl: url, clientId: url + '/', expires: Date.now() + 172800000, refresh_token: '' });
      window.notificationEvents = [];
      window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
      eval(asset);
    }, { token, asset, url });
    await page.goto(url + dashboard);
    await ready(page);
    await page.locator('#ha-launch-screen').waitFor({ state: 'detached' });
    await page.getByText('View kitchen', { exact: true }).waitFor();
    await settle(page);
    const control = page.getByText('View kitchen', { exact: true });
    const baseline = await control.boundingBox();
    assert.equal(await show(page, notification()), true);
    assert.deepEqual(await control.boundingBox(), baseline, 'arrival reserves no extra space');
    assert.equal(await show(page, notification('second')), true);
    assert.deepEqual(await control.boundingBox(), baseline, 'replacement reserves no extra space');
    await control.click();
    await page.waitForURL('**/kitchen');
    await page.getByText('Back to overview', { exact: true }).waitFor();
    assert.equal(await page.locator('#notification-label').textContent(), 'Laundry ready');
    await page.locator('#notification-toggle').click();
    assert.equal(await show(page, notification('read-protection')), false);
    const readerClose = await page.getByRole('button', { name: 'Close', exact: true }).boundingBox();
    assert.ok(readerClose.height >= 48 && readerClose.y + readerClose.height <= 480);
    if (process.env.NOTIFICATIONS_EVIDENCE_DIR) {
      mkdirSync(process.env.NOTIFICATIONS_EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-reader.png` });
    }
    await page.getByRole('button', { name: 'Close', exact: true }).click();
    await page.getByText('Back to overview', { exact: true }).click();
    await page.waitForURL('**/overview');
    // HA's native kiosk property is what its external integration consumes. This is browser-local,
    // so the test exercises the real hidden-header renderer without changing server preferences.
    const menu = page.locator('ha-menu-button');
    assert.equal(await menu.isVisible(), true);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: true }));
    await settle(page);
    await menu.waitFor({ state: 'hidden' });
    const kioskBefore = await control.boundingBox();
    assert.equal(await show(page, notification('kiosk')), true);
    assert.deepEqual(await control.boundingBox(), kioskBefore);
    assert.ok((await mainBox(page)).y >= 48);
    const screenshotDir = process.env.NOTIFICATIONS_EVIDENCE_DIR;
    if (screenshotDir) {
      mkdirSync(screenshotDir, { recursive: true });
      await page.screenshot({ path: `${screenshotDir}/${engine}-kiosk.png` });
    }
    // selectedTheme is HA's persisted per-browser theme selection. Reload proves the document-start
    // mount and actual HA light/dark theme consumers, rather than styling the test surface itself.
    const colors = [];
    for (const dark of [false, true]) {
      await page.evaluate((dark) => { localStorage.selectedTheme = JSON.stringify({ theme: 'default', dark }); }, dark);
      await page.reload();
      await ready(page);
      await page.locator('#ha-launch-screen').waitFor({ state: 'detached' });
      await page.getByText('View kitchen', { exact: true }).waitFor();
      await settle(page);
      assert.equal(await page.locator('#notification-toggle').isEnabled(), false, 'reload does not retain content');
      assert.equal(await show(page, notification('theme')), true);
      colors.push(await page.locator('panel-assistant-notification-surface').evaluate((element) => getComputedStyle(element).backgroundColor));
      if (screenshotDir) await page.screenshot({ path: `${screenshotDir}/${engine}-${dark ? 'dark' : 'light'}.png` });
    }
    assert.notEqual(colors[0], colors[1], 'notification surface follows actual HA light/dark theme');
    await page.setViewportSize({ width: 360, height: 640 });
    await page.locator('#notification-toggle').click();
    assert.ok((await page.locator('#notification-close').boundingBox()).height >= 48);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
    await page.getByRole('button', { name: 'Dismiss', exact: true }).click();
    await page.getByText('View kitchen', { exact: true }).click();
    await page.waitForURL('**/kitchen');
    const config = await page.evaluate(() => document.querySelector('home-assistant').hass.config);
    console.log(JSON.stringify({ engine, browser: browser.version(), ha: config.version, fixture: dashboard, themeColors: colors }));
  });
}

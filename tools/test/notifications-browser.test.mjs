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
const geometry = async (page, control) => ({ main: await mainBox(page), control: await control.boundingBox(), viewport: await page.evaluate(() => ({ width: innerWidth, height: innerHeight, scrollWidth: document.documentElement.scrollWidth, scrollHeight: document.documentElement.scrollHeight })) });
const unchanged = async (page, control, baseline, phase) => assert.deepEqual(await geometry(page, control), baseline, phase);
const empty = async (page) => {
  assert.equal(await page.locator('#notification-toggle').isVisible(), false, 'no indicator when there is no unread notification');
  assert.equal(await page.locator('#notification-details').isVisible(), false, 'no reader when there is no notification');
};
const unread = async (page) => {
  const button = page.locator('#notification-toggle');
  assert.equal(await button.isVisible(), true);
  const bounds = await button.boundingBox();
  assert.ok(bounds.width <= 32 && bounds.height <= 32, 'unread indicator stays compact');
  const color = await page.locator('#notification-dot').evaluate((element) => getComputedStyle(element).backgroundColor);
  const channels = color.match(/[\d.]+/g).map(Number);
  assert.ok(channels[0] > 180 && channels[1] > 130 && channels[2] < 120, 'unread indicator is yellow');
};
const menuIndicator = async (page, menu) => {
  await settle(page);
  const menuBox = await menu.boundingBox();
  const indicatorBox = await page.locator('#notification-toggle').boundingBox();
  assert.ok(menuBox && indicatorBox && indicatorBox.x >= menuBox.x && indicatorBox.x + indicatorBox.width <= menuBox.x + menuBox.width + 1 && indicatorBox.y >= menuBox.y && indicatorBox.y + indicatorBox.height <= menuBox.y + menuBox.height + 1, 'unread dot shares the native hamburger footprint');
  return menuBox;
};
const settle = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
const ready = (page) => page.waitForFunction(() => window.notificationEvents?.at(-1)?.payload.ready === true);

for (const engine of Object.keys(engines)) {
  test(`${engine}: notification reader protects the dashboard and the message being read`, async (t) => {
    const browser = await launch(engine);
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
    await page.setContent('<home-assistant></home-assistant>');
    await page.evaluate(() => {
      document.querySelector('home-assistant').attachShadow({ mode: 'open' }).innerHTML = '<style>home-assistant-main{position:fixed;inset:0;display:block}header{position:fixed;top:0;height:56px}button{margin-top:80px;width:100px}</style><home-assistant-main><header>Dashboard</header><button id="dashboard-control" onclick="this.textContent=\'Kitchen\'">Overview</button></home-assistant-main>';
      window.notificationEvents = [];
      window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
      window.__panelNotificationStrings = { close: 'Fermer', dismiss: 'Effacer' };
    });
    const control = page.locator('#dashboard-control');
    const before = await geometry(page, control);
    await page.addScriptTag({ content: asset });
    await ready(page);
    await empty(page);
    await unchanged(page, control, before, 'enabling with no notification preserves dashboard and viewport');
    assert.equal(await show(page, notification()), true);
    await unread(page);
    await unchanged(page, control, before, 'notification state preserves dashboard and viewport');
    assert.equal(await show(page, notification('replacement', '<img src=x onerror="window.unsafe=true">')), true);
    await page.locator('#notification-toggle').click();
    await unchanged(page, control, before, 'opening reader preserves dashboard and viewport');
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    assert.equal(await page.evaluate(() => !!window.unsafe), false);
    assert.equal(await show(page, notification('busy')), false);
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    await page.getByRole('button', { name: 'Fermer' }).click();
    assert.equal(await page.locator('#notification-toggle').isEnabled(), true);
    await unchanged(page, control, before, 'notification state preserves dashboard and viewport');
    assert.equal(await show(page, notification('long', 'A long reminder. '.repeat(200))), true);
    await page.locator('#notification-toggle').click();
    const close = await page.getByRole('button', { name: 'Fermer' }).boundingBox();
    assert.ok(close.height >= 48 && close.y + close.height <= 480);
    await unchanged(page, control, before, 'long reader preserves dashboard and viewport');
    await page.evaluate(() => { const now = Date.now; Date.now = () => now() + 300001; document.dispatchEvent(new Event('visibilitychange')); });
    assert.equal(await page.locator('#notification-dismiss').isEnabled(), false);
    assert.equal(await page.locator('#notification-details').isVisible(), true, 'expiry leaves reader open until Close');
    await unchanged(page, control, before, 'expiry preserves dashboard and viewport');
    await page.getByRole('button', { name: 'Fermer' }).click();
    await empty(page);
    await unchanged(page, control, before, 'closing expired reader preserves dashboard and viewport');
    assert.equal(await show(page, notification('dismiss')), true);
    await page.locator('#notification-toggle').click();
    await page.getByRole('button', { name: 'Effacer' }).click();
    await empty(page);
    await unchanged(page, control, before, 'dismiss preserves dashboard and viewport');
    await page.locator('#dashboard-control').click();
    assert.equal(await page.locator('#dashboard-control').textContent(), 'Kitchen');
    await page.evaluate(() => { window.removedMain = document.querySelector('home-assistant').shadowRoot.querySelector('home-assistant-main'); window.removedMain.remove(); });
    await page.waitForFunction(() => window.notificationEvents.at(-1).payload.ready === false);
    assert.equal(await show(page, notification('detached')), false);
    await page.evaluate(() => document.querySelector('home-assistant').shadowRoot.append(window.removedMain));
    await ready(page);
    await page.evaluate(() => window.__panelNotifications.teardown());
    assert.equal(await page.locator('panel-assistant-notification-surface').count(), 0);
    await unchanged(page, control, before, 'teardown restores original dashboard and viewport');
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
      if (localStorage.notificationBrowserEnabled === 'true') eval(asset);
    }, { token, asset, url });
    await page.goto(url + dashboard);
    await page.locator('#ha-launch-screen').waitFor({ state: 'detached' });
    await page.getByText('View kitchen', { exact: true }).waitFor();
    await settle(page);
    const control = page.getByText('View kitchen', { exact: true });
    const baseline = await geometry(page, control);
    assert.equal(await page.locator('panel-assistant-notification-surface').count(), 0, 'feature-disabled dashboard baseline');
    await page.addScriptTag({ content: asset });
    await ready(page);
    await empty(page);
    await unchanged(page, control, baseline, 'empty enabled renderer matches feature-disabled dashboard');
    await page.evaluate(() => { localStorage.notificationBrowserEnabled = 'true'; });
    assert.equal(await show(page, notification()), true);
    await unchanged(page, control, baseline, 'arrival matches feature-disabled dashboard');
    assert.equal(await show(page, notification('second')), true);
    await unchanged(page, control, baseline, 'replacement matches feature-disabled dashboard');
    await control.click();
    await page.waitForURL('**/kitchen');
    await page.getByText('Back to overview', { exact: true }).waitFor();
    await unread(page);
    const kitchenControl = page.getByText('Back to overview', { exact: true });
    const kitchenBefore = await geometry(page, kitchenControl);
    await page.locator('#notification-toggle').click();
    assert.equal(await show(page, notification('read-protection')), false);
    await unchanged(page, kitchenControl, kitchenBefore, 'real dashboard stays fixed while reading');
    const readerClose = await page.getByRole('button', { name: 'Close', exact: true }).boundingBox();
    assert.ok(readerClose.height >= 48 && readerClose.y + readerClose.height <= 480);
    if (process.env.NOTIFICATIONS_EVIDENCE_DIR) {
      mkdirSync(process.env.NOTIFICATIONS_EVIDENCE_DIR, { recursive: true });
      await page.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-reader.png` });
    }
    await page.evaluate(() => { const now = Date.now; Date.now = () => now() + 300001; document.dispatchEvent(new Event('visibilitychange')); });
    assert.equal(await page.locator('#notification-details').isVisible(), true);
    assert.equal(await page.locator('#notification-dismiss').isEnabled(), false);
    await unchanged(page, kitchenControl, kitchenBefore, 'expiry does not move the real dashboard');
    await page.getByRole('button', { name: 'Close', exact: true }).click();
    await empty(page);
    await unchanged(page, kitchenControl, kitchenBefore, 'Close after expiry does not move real dashboard');
    await page.getByText('Back to overview', { exact: true }).click();
    await page.waitForURL('**/overview');
    // HA's native kiosk property is what its external integration consumes. This is browser-local,
    // so the test exercises the real hidden-header renderer without changing server preferences.
    const menu = page.locator('ha-menu-button');
    assert.equal(await menu.isVisible(), true);
    // A trusted click at the native hamburger center still reaches HA's own menu action.
    await page.evaluate(() => {
      window.menuActions = 0;
      document.querySelector('home-assistant').addEventListener('hass-toggle-menu', () => { window.menuActions++; });
    });
    assert.equal(await show(page, notification('menu')), true);
    await settle(page);
    const menuBox = await menuIndicator(page, menu);
    if (process.env.NOTIFICATIONS_EVIDENCE_DIR) await page.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-unread.png` });
    await page.mouse.click(menuBox.x + menuBox.width / 2, menuBox.y + menuBox.height / 2);
    await page.waitForFunction(() => window.menuActions === 1);
    assert.equal(await page.locator('#notification-details').isVisible(), false, 'native menu action does not open notification details');
    await page.mouse.click(470, 240); // Close HA's temporary drawer through its scrim.
    await settle(page);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: true }));
    await settle(page);
    await menu.waitFor({ state: 'hidden' });
    const kioskBefore = await geometry(page, control);
    // The same unread item follows a disappearing and returning native menu, without
    // a replacement arrival, route change or resize to force repositioning.
    await unread(page);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: false }));
    await menu.waitFor({ state: 'visible' });
    await menuIndicator(page, menu);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: true }));
    await menu.waitFor({ state: 'hidden' });
    await settle(page);
    assert.equal(await show(page, notification('kiosk')), true);
    // Also cover an item first arriving while the header is absent.
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: false }));
    await menu.waitFor({ state: 'visible' });
    await menuIndicator(page, menu);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: true }));
    await menu.waitFor({ state: 'hidden' });
    await settle(page);
    await unchanged(page, control, kioskBefore, 'kiosk arrival preserves dashboard and viewport');
    await unread(page);
    const kioskDot = await page.locator('#notification-toggle').boundingBox();
    assert.ok(kioskDot.x >= 420 && kioskDot.y >= 420 && kioskDot.x + kioskDot.width <= 480 && kioskDot.y + kioskDot.height <= 480, 'kiosk uses a compact corner indicator');
    if (process.env.NOTIFICATIONS_EVIDENCE_DIR) await page.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-kiosk-unread.png` });
    await page.locator('#notification-toggle').click();
    await unchanged(page, control, kioskBefore, 'kiosk reader preserves dashboard and viewport');
    await page.getByRole('button', { name: 'Dismiss', exact: true }).click();
    await empty(page);
    await unchanged(page, control, kioskBefore, 'kiosk dismiss preserves dashboard and viewport');
    const screenshotDir = process.env.NOTIFICATIONS_EVIDENCE_DIR;
    if (screenshotDir) {
      mkdirSync(screenshotDir, { recursive: true });
      await page.screenshot({ path: `${screenshotDir}/${engine}-kiosk.png` });
    }
    // selectedTheme is HA's persisted per-browser theme selection. Reload proves the document-start
    // mount and actual HA light/dark theme consumers, rather than styling the test surface itself.
    const colors = [];
    for (const dark of [false, true]) {
      await page.evaluate((dark) => { localStorage.selectedTheme = JSON.stringify({ theme: 'default', dark }); localStorage.notificationBrowserEnabled = 'false'; }, dark);
      await page.reload();
      await page.locator('#ha-launch-screen').waitFor({ state: 'detached' });
      await page.getByText('View kitchen', { exact: true }).waitFor();
      await settle(page);
      const disabledTheme = await geometry(page, control);
      await page.evaluate(() => { localStorage.notificationBrowserEnabled = 'true'; });
      await page.reload();
      await ready(page);
      await page.locator('#ha-launch-screen').waitFor({ state: 'detached' });
      await control.waitFor();
      await settle(page);
      await empty(page);
      await unchanged(page, control, disabledTheme, 'document-start empty renderer matches disabled theme baseline');
      assert.equal(await show(page, notification('theme')), true);
      await unchanged(page, control, disabledTheme, 'themed unread indicator preserves geometry');
      await page.locator('#notification-toggle').click();
      await unchanged(page, control, disabledTheme, 'themed details preserve geometry');
      colors.push(await page.locator('#notification-details').evaluate((element) => getComputedStyle(element).backgroundColor));
      if (screenshotDir) await page.screenshot({ path: `${screenshotDir}/${engine}-${dark ? 'dark' : 'light'}.png` });
      await page.getByRole('button', { name: 'Close', exact: true }).click();
    }
    assert.notEqual(colors[0], colors[1], 'notification surface follows actual HA light/dark theme');
    await page.setViewportSize({ width: 360, height: 640 });
    const narrowBefore = await geometry(page, control);
    await page.locator('#notification-toggle').click();
    await unchanged(page, control, narrowBefore, 'narrow reader preserves dashboard and viewport');
    assert.ok((await page.locator('#notification-close').boundingBox()).height >= 48);
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
    await page.getByRole('button', { name: 'Dismiss', exact: true }).click();
    await empty(page);
    await unchanged(page, control, narrowBefore, 'narrow dismiss preserves dashboard and viewport');
    await page.evaluate(() => window.__panelNotifications.teardown());
    await unchanged(page, control, narrowBefore, 'mounted teardown preserves dashboard and viewport');
    await page.getByText('View kitchen', { exact: true }).click();
    await page.waitForURL('**/kitchen');
    const config = await page.evaluate(() => document.querySelector('home-assistant').hass.config);
    console.log(JSON.stringify({ engine, browser: browser.version(), ha: config.version, fixture: dashboard, themeColors: colors }));
  });
}

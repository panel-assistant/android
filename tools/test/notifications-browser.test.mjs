import assert from 'node:assert/strict';
import { readFileSync, mkdirSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
const ready = (page) => page.waitForFunction(() => window.notificationEvents?.at(-1)?.payload.ready === true);
const settle = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
const show = (page, id, prominence = 'passive', extra = {}) => page.evaluate((value) => window.__panelNotifications.show(value), { id, prominence, ...extra });
const record = (id, message = 'The washing machine has finished.', title = 'Laundry ready') => ({ [id]: { notification_id: id, title, message, created_at: new Date().toISOString() } });
const queue = (page, type, notifications) => page.evaluate((event) => window.queueUpdate(event), { type, notifications });
const geometry = async (page, control) => ({ main: await page.locator('home-assistant-main').boundingBox(), control: await control.boundingBox(), viewport: await page.evaluate(() => ({ width: innerWidth, height: innerHeight, scrollWidth: document.documentElement.scrollWidth, scrollHeight: document.documentElement.scrollHeight })) });
const unchanged = async (page, control, before, phase) => assert.deepEqual(await geometry(page, control), before, phase);
const hidden = async (page) => assert.equal(await page.locator('#notification-arrival').isVisible(), false);
const screenshot = async (page, engine, name) => {
  if (!process.env.NOTIFICATIONS_EVIDENCE_DIR) return;
  mkdirSync(process.env.NOTIFICATIONS_EVIDENCE_DIR, { recursive: true });
  await page.screenshot({ path: `${process.env.NOTIFICATIONS_EVIDENCE_DIR}/${engine}-${name}.png` });
};
async function synthetic(browser, context = null) {
  const page = await (context || browser).newPage({ viewport: { width: 480, height: 480 } });
  if (context) {
    // A real origin, so the document has the storage a rebuilt WebView shares with the one before it.
    await page.route('http://ha.test/**', (route) => route.fulfill({ contentType: 'text/html', body: '<home-assistant></home-assistant>' }));
    await page.goto('http://ha.test/');
  } else await page.setContent('<home-assistant></home-assistant>');
  await page.evaluate(() => {
    const root = document.querySelector('home-assistant');
    root.attachShadow({ mode: 'open' }).innerHTML = '<style>home-assistant-main{position:fixed;inset:0;display:block}button{margin-top:80px;width:120px}</style><home-assistant-main><button id="dashboard-control" onclick="this.textContent=\'Kitchen\'">Overview</button></home-assistant-main>';
    const listeners = {};
    window.notificationEvents = [];
    window.nativeRecords = {};
    window.serviceCalls = [];
    window.subscriptionRemovals = 0;
    window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
    window.connectionEvent = (type) => (listeners[type] || []).forEach((cb) => cb());
    root.hass = { connected: true, connection: {
      addEventListener(type, cb) { (listeners[type] ||= []).push(cb); },
      removeEventListener(type, cb) { listeners[type] = (listeners[type] || []).filter((item) => item !== cb); },
      subscribeMessage(cb, request) {
        if (request.type !== 'persistent_notification/subscribe') throw Error('Wrong native subscription');
        window.queueUpdate = (event) => {
          if (event.type === 'current') window.nativeRecords = {};
          for (const [id, value] of Object.entries(event.notifications)) {
            if (event.type === 'removed') delete window.nativeRecords[id]; else window.nativeRecords[id] = value;
          }
          cb(event);
        };
        queueMicrotask(() => cb({ type: 'current', notifications: window.nativeRecords }));
        return Promise.resolve(() => { window.subscriptionRemovals++; });
      }
    }, callService(domain, service, data) {
      window.serviceCalls.push({ domain, service, data });
      if (window.failDismiss) return Promise.reject(Error('Service unavailable'));
      if (window.deferDismiss) return new Promise((resolve) => { window.finishDismiss = resolve; });
      window.queueUpdate({ type: 'removed', notifications: { [data.notification_id]: null } });
      return Promise.resolve();
    } };
  });
  return page;
}
for (const engine of Object.keys(engines)) {
  test(`${engine}: clearing panel cards cancels waiting arrivals and keeps HA delivery live`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const page = await synthetic(browser, await browser.newContext());
    await page.addScriptTag({ content: asset });
    await ready(page);
    const records = { ...record('front', 'Front'), ...record('behind'), ...record('fresh', 'Fresh') };
    await queue(page, 'added', records);
    await show(page, 'front', 'critical');
    assert.equal(await show(page, 'behind'), true);
    await page.locator('#notification-arrival').waitFor();
    assert.equal(await page.locator('#notification-message').textContent(), 'Front');
    await page.evaluate(() => {
      window.waiting = window.__panelNotifications.show({ id: 'late' });
      window.__panelNotifications.clear?.();
    });
    await hidden(page);
    await queue(page, 'added', record('late'));
    assert.equal(await page.evaluate(() => window.waiting), false);
    assert.deepEqual(await page.evaluate(() => [window.serviceCalls, window.subscriptionRemovals]), [[], 0]);
    assert.equal(await show(page, 'fresh'), true);
    assert.equal(await page.locator('#notification-message').textContent(), 'Fresh');
    await page.locator('#notification-dismiss').click();
    await hidden(page);
    await page.addScriptTag({ content: asset });
    await settle(page);
    await hidden(page);
  });

  test(`${engine}: a held card survives a rebuilt dashboard until it is dismissed, removed or times out`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const context = await browser.newContext();
    const open = async (records) => {
      const page = await synthetic(browser, context);
      await page.evaluate((value) => { window.nativeRecords = value; }, records);
      await page.addScriptTag({ content: asset });
      await page.waitForFunction(() => window.notificationEvents.some((e) => e.payload?.ready === true));
      return page;
    };
    const text = (page) => page.locator('#notification-message').textContent();
    const unseen = (p) => p.evaluate(() => window.notificationEvents.filter((e) => e.type === 'notificationUnseen').map((e) => e.payload.id));
    let page = await open({});
    await queue(page, 'added', record('door', 'Someone is at the door.', 'Doorbell'));
    assert.equal(await show(page, 'door', 'active'), true);
    await queue(page, 'added', record('timed', 'Back in a second.', 'Short'));
    assert.equal(await show(page, 'timed', 'passive', { timeout: 2 }), true);
    await queue(page, 'added', record('dismissed', 'Dismissed already.', 'Gone'));
    assert.equal(await show(page, 'dismissed', 'critical'), true);
    await page.locator('#notification-dismiss').click();
    const records = await page.evaluate(() => window.nativeRecords);
    await page.close();
    // The theme changes at dusk and the dashboard is rebuilt: a new document, the same HA records.
    await new Promise((resolve) => setTimeout(resolve, 2100));
    page = await open(records);
    await page.locator('#notification-arrival').waitFor();
    assert.equal(await text(page), 'Someone is at the door.', 'the held card is back on the rebuilt dashboard');
    assert.deepEqual(await unseen(page), [], 'a timed card that was on screen and ran out during the rebuild is no miss');
    await page.locator('#notification-dismiss').click();
    await hidden(page);
    await page.close();
    // Dismissed, timed out or gone from HA's list: nothing comes back.
    page = await open(records);
    await settle(page); await hidden(page);
    await queue(page, 'added', record('late', 'Removed while away.', 'Later'));
    assert.equal(await show(page, 'late', 'active'), true);
    const kept = await page.evaluate(() => window.nativeRecords);
    delete kept.late;
    await page.close();
    page = await open(kept);
    await settle(page); await hidden(page);
    // A timed card waiting behind a critical one runs out while the dashboard is being rebuilt: the new document reports it, once.
    await queue(page, 'added', record('bell', 'Someone is at the door.', 'Doorbell'));
    assert.equal(await show(page, 'bell', 'critical'), true);
    await queue(page, 'added', record('low', 'A short reminder.', 'Short'));
    assert.equal(await show(page, 'low', 'passive', { timeout: 1 }), true);
    await new Promise((resolve) => setTimeout(resolve, 250));
    const both = await page.evaluate(() => window.nativeRecords);
    await page.close();
    await new Promise((resolve) => setTimeout(resolve, 1050));
    page = await open(both);
    await page.locator('#notification-arrival').waitFor();
    assert.equal(await text(page), 'Someone is at the door.');
    assert.deepEqual(await unseen(page), ['low']);
    await page.close();
    page = await open(both);
    await page.locator('#notification-arrival').waitFor();
    assert.deepEqual(await unseen(page), [], 'reported once');
  });

  test(`${engine}: every arrival is a card held over the dashboard until it is dismissed or times out`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const page = await synthetic(browser);
    const control = page.locator('#dashboard-control');
    const before = await geometry(page, control);
    await page.clock.install();
    await page.addScriptTag({ content: asset }); await ready(page);
    assert.equal(await page.locator('#notification-toggle').count(), 0, 'no custom pending dot');
    await hidden(page);
    await unchanged(page, control, before, 'enabling empty does not reserve space');
    // Panel Assistant sends a plain notify action as passive: nobody watches a wall panel, so it is a card.
    await queue(page, 'added', record('quiet'));
    assert.equal(await show(page, 'quiet'), true);
    assert.equal(await page.locator('#notification-arrival').isVisible(), true, 'a plain send shows a card');
    assert.equal(await page.locator('#notification-close').isVisible(), false, 'Dismiss is the one way off');
    assert.equal(await page.locator('#notification-dismiss').isVisible(), true);
    await page.clock.fastForward(3_600_000);
    assert.equal(await page.locator('#notification-message').textContent(), 'The washing machine has finished.', 'still there an hour later');
    await page.locator('#notification-dismiss').press('Escape');
    assert.equal(await page.locator('#notification-arrival').isVisible(), true, 'Escape does not take it away');
    await queue(page, 'added', record('active', '<img src=x onerror="window.unsafe=true">'));
    await control.focus();
    assert.equal(await show(page, 'active', 'active', { message: 'Untrusted duplicate text', title: 'Wrong title' }), true);
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    assert.equal(await page.evaluate(() => !!window.unsafe), false);
    assert.equal(await control.evaluate((node) => node.getRootNode().activeElement === node), true, 'arrival does not steal focus');
    await unchanged(page, control, before, 'an arrival does not move dashboard or viewport');
    await queue(page, 'added', record('critical', 'Someone is at the door.'));
    assert.equal(await show(page, 'critical', 'critical'), true);
    await queue(page, 'added', record('lower', 'A later, lower card.'));
    assert.equal(await show(page, 'lower', 'time-sensitive'), true);
    assert.equal(await page.locator('#notification-arrival').getAttribute('data-prominence'), 'critical', 'a lower arrival waits behind a critical card');
    await queue(page, 'updated', record('critical', 'The caller has left.'));
    assert.equal(await page.locator('#notification-message').textContent(), 'The caller has left.');
    await unchanged(page, control, before, 'higher prominence and updates preserve geometry');
    // Dismissing one shows the next, most prominent first, then newest: no card is lost behind another.
    const order = [];
    for (let i = 0; i < 4; i++) {
      order.push(await page.locator('#notification-message').textContent());
      await page.locator('#notification-dismiss').click();
    }
    assert.deepEqual(order, ['The caller has left.', 'A later, lower card.', '<img src=x onerror="window.unsafe=true">', 'The washing machine has finished.']);
    await hidden(page);
    assert.deepEqual(await page.evaluate(() => window.serviceCalls.map((call) => call.data.notification_id)), ['critical', 'lower', 'active', 'quiet'], 'each Dismiss removes its own record');
    await queue(page, 'added', record('long', 'Long reminder. '.repeat(600)));
    assert.equal(await show(page, 'long', 'critical'), true);
    const dismiss = await page.locator('#notification-dismiss').boundingBox();
    assert.ok(dismiss.height >= 48 && dismiss.y + dismiss.height <= 480);
    await page.locator('#notification-dismiss').click(); await hidden(page);
    await queue(page, 'added', record('timed'));
    assert.equal(await show(page, 'timed', 'active', { timeout: 30 }), true);
    await page.clock.fastForward(29_000);
    assert.equal(await page.locator('#notification-arrival').isVisible(), true);
    await page.clock.fastForward(1_001); await hidden(page);
    assert.equal(await page.evaluate(() => !!window.nativeRecords.timed), true, 'a timeout ends the card, not the record');
    const unseen = () => page.evaluate(() => window.notificationEvents.filter((e) => e.type === 'notificationUnseen').map((e) => e.payload.id));
    assert.deepEqual(await unseen(), [], 'a card that was on screen is no miss');
    // A timed card that runs out behind a more prominent one is never shown: the app is told, so the panel log says so.
    await queue(page, 'added', record('door', 'Someone is at the door.'));
    assert.equal(await show(page, 'door', 'critical'), true);
    await queue(page, 'added', record('behind', 'A short reminder.'));
    assert.equal(await show(page, 'behind', 'passive', { timeout: 1 }), true);
    await page.clock.fastForward(1_001);
    assert.deepEqual(await unseen(), ['behind']);
    await page.locator('#notification-dismiss').click(); await hidden(page);
    assert.equal(await page.evaluate(() => !!window.nativeRecords.behind), true, 'the record stays in the list');
    await queue(page, 'added', record('dismiss'));
    await page.evaluate(() => { window.serviceCalls = []; });
    await show(page, 'dismiss', 'time-sensitive');
    await page.locator('#notification-dismiss').click(); await hidden(page);
    assert.deepEqual(await page.evaluate(() => window.serviceCalls), [{ domain: 'persistent_notification', service: 'dismiss', data: { notification_id: 'dismiss' } }]);
    await unchanged(page, control, before, 'all presentation states preserve original geometry');
    await control.click(); assert.equal(await control.textContent(), 'Kitchen');
  });

  test(`${engine}: delayed canonical state obeys cancellation, disconnect, dismissal and document ownership`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const page = await synthetic(browser);
    await page.clock.install();
    await page.addScriptTag({ content: asset }); await ready(page);
    await page.evaluate(() => {
      window.permitted = true;
      window.result = undefined;
      window.__panelNotifications.show({ id: 'late', prominence: 'critical' }, () => window.permitted).then((value) => { window.result = value; });
    });
    await hidden(page);
    await queue(page, 'added', record('late', 'Canonical content arrived later.'));
    await page.waitForFunction(() => window.result === true);
    assert.equal(await page.locator('#notification-message').textContent(), 'Canonical content arrived later.');
    await queue(page, 'removed', { late: null }); await hidden(page);
    await page.evaluate(() => {
      window.result = undefined;
      window.__panelNotifications.show({ id: 'cancelled', prominence: 'critical' }, () => window.permitted).then((value) => { window.result = value; });
      window.permitted = false;
    });
    await queue(page, 'added', record('cancelled'));
    assert.equal(await page.evaluate(() => window.result), false); await hidden(page);
    await page.evaluate(() => {
      window.result = undefined;
      window.__panelNotifications.show({ id: 'missing', prominence: 'critical' }).then((value) => { window.result = value; });
    });
    await page.clock.fastForward(2001);
    await page.waitForFunction(() => window.result === false);
    await queue(page, 'added', record('missing')); await hidden(page);
    await queue(page, 'added', record('failed'));
    await show(page, 'failed', 'time-sensitive');
    await page.evaluate(() => { window.failDismiss = true; });
    await page.locator('#notification-dismiss').click();
    await page.waitForFunction(() => {
      const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
      return !s.getElementById('notification-dismiss').disabled;
    });
    assert.equal(await page.locator('#notification-arrival').isVisible(), true, 'failed dismissal does not pretend removal');
    await page.evaluate(() => { window.failDismiss = false; window.deferDismiss = true; });
    await page.locator('#notification-dismiss').click();
    await queue(page, 'added', record('replacement'));
    await show(page, 'replacement', 'critical');
    await page.evaluate(() => window.finishDismiss());
    assert.equal(await page.locator('#notification-message').textContent(), 'The washing machine has finished.');
    assert.equal(await page.locator('#notification-arrival').getAttribute('data-prominence'), 'critical');
    await page.evaluate(() => window.connectionEvent('disconnected')); await hidden(page);
    assert.equal(await show(page, 'replacement', 'critical'), false);
    await queue(page, 'current', record('replacement'));
    await page.locator('#notification-message').filter({ hasText: 'The washing machine has finished.' }).waitFor();
    assert.ok(await page.evaluate(() => window.notificationEvents.some((e) => e.type === 'notificationRendererReady' && e.payload.ready)), 'ready again');
    await queue(page, 'added', record('old'));
    await show(page, 'old', 'critical');
    await queue(page, 'current', {}); await hidden(page);
    await page.evaluate(() => window.__panelNotifications.teardown());
    assert.equal(await page.locator('panel-assistant-notification-surface').count(), 0);
    assert.equal(await page.evaluate(() => window.subscriptionRemovals), 1);
    assert.equal(await show(page, 'stopped'), false);
  });

  test(`${engine}: real HA pending list and dismissal remain canonical in normal and kiosk dashboards`, { skip: !process.env.NOTIFICATIONS_HA_URL || !process.env.NOTIFICATIONS_HA_TOKEN_FILE }, async (t) => {
    const url = process.env.NOTIFICATIONS_HA_URL.replace(/\/$/, '');
    const dashboard = process.env.NOTIFICATIONS_HA_DASHBOARD || '/panel-notification-indicator-browser/overview';
    const { token } = JSON.parse(readFileSync(process.env.NOTIFICATIONS_HA_TOKEN_FILE, 'utf8'));
    const browser = await launch(engine);
    const ids = [];
    let page;
    t.after(async () => {
      try {
        const cleanup = await Promise.all(ids.map((id) => fetch(url + '/api/services/persistent_notification/dismiss', {
          method: 'POST', headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }, body: JSON.stringify({ notification_id: id })
        })));
        assert.ok(cleanup.every((response) => response.ok), 'owned native item cleanup services succeed');
        if (page && !page.isClosed()) {
          const remaining = await page.evaluate(() => document.querySelector('home-assistant').hass.callWS({ type: 'persistent_notification/get' }));
          assert.deepEqual(remaining.filter((item) => ids.includes(item.notification_id)), [], 'all owned canonical items removed; unrelated items preserved');
          console.log(JSON.stringify({ engine, ownedNativeItemsRemoved: ids.length, ownedNativeItemsRemaining: 0 }));
        }
      } finally { await browser.close(); }
    });
    page = await browser.newPage({ viewport: { width: 480, height: 480 } }); page.setDefaultTimeout(15000);
    await page.addInitScript(({ token, asset, url }) => {
      if (location.origin !== url) return;
      localStorage.hassTokens = JSON.stringify({ access_token: token, token_type: 'Bearer', expires_in: 172800, hassUrl: url, clientId: url + '/', expires: Date.now() + 172800000, refresh_token: '' });
      window.notificationEvents = [];
      window.haPaneldV2 = { postMessage(value) { window.notificationEvents.push(JSON.parse(value)); } };
      if (localStorage.notificationBrowserEnabled === 'true') eval(asset);
    }, { token, asset, url });
    await page.goto(url + dashboard);
    const control = page.getByText('View kitchen', { exact: true });
    await page.locator('#ha-launch-screen').waitFor({ state: 'detached' }); await control.waitFor(); await settle(page);
    const before = await geometry(page, control);
    await page.clock.install();
    await page.addScriptTag({ content: asset }); await ready(page);
    await hidden(page); await unchanged(page, control, before, 'native enabled empty matches disabled baseline');
    assert.equal(await page.locator('#notification-toggle').count(), 0);
    const create = async (name, message = 'Canonical native message.') => {
      const id = `panel_browser_${engine}_${Date.now()}_${name}`; ids.push(id);
      await page.evaluate(({ id, message }) => document.querySelector('home-assistant').hass.callService('persistent_notification', 'create', { notification_id: id, title: 'Panel browser notification', message }), { id, message });
      return id;
    };
    const remove = (id) => page.evaluate((id) => document.querySelector('home-assistant').hass.callService('persistent_notification', 'dismiss', { notification_id: id }), id);
    const nativeList = () => page.evaluate(() => document.querySelector('home-assistant').hass.callWS({ type: 'persistent_notification/get' }));
    const advisory = await create('advisory', 'Quiet advisory in the native pending list.');
    assert.equal(await show(page, advisory, 'passive', { timeout: 30 }), true);
    assert.equal(await page.locator('#notification-arrival').isVisible(), true, 'a quiet send is a card on a wall panel');
    await unchanged(page, control, before, 'the card does not move the dashboard');
    await screenshot(page, engine, 'advisory-card');
    await page.clock.fastForward(30_001); await hidden(page);
    assert.ok((await nativeList()).some((item) => item.notification_id === advisory), 'a timeout keeps the native item');
    await page.locator('ha-menu-button').click();
    await page.locator('#sidebar-notifications').click();
    await page.locator('notification-drawer').getByText('Quiet advisory in the native pending list.', { exact: true }).waitFor();
    await screenshot(page, engine, 'native-drawer');
    await page.locator('persistent-notification-item').filter({ hasText: 'Quiet advisory in the native pending list.' }).getByRole('button', { name: 'Dismiss', exact: true }).click();
    assert.equal((await nativeList()).some((item) => item.notification_id === advisory), false, 'native drawer dismissal removes the canonical item');
    // Start the arrival comparison from a fresh, closed native dashboard after exercising its drawer.
    await page.evaluate(() => { localStorage.notificationBrowserEnabled = 'true'; });
    await page.reload(); await ready(page); await page.locator('#ha-launch-screen').waitFor({ state: 'detached' }); await control.waitFor(); await settle(page);
    await hidden(page);
    const active = await create('active', '<img src=x onerror="window.unsafe=true">');
    await control.focus();
    assert.equal(await show(page, active, 'active', { message: 'Not canonical' }), true);
    assert.equal(await page.locator('#notification-message').textContent(), '<img src=x onerror="window.unsafe=true">');
    assert.equal(await page.evaluate(() => !!window.unsafe), false);
    await unchanged(page, control, before, 'real active toast preserves dashboard');
    await screenshot(page, engine, 'active');
    await page.evaluate((id) => document.querySelector('home-assistant').hass.callService('persistent_notification', 'create', { notification_id: id, title: 'Laundry ready', message: 'The washing machine has finished.' }), active);
    await page.locator('#notification-message').filter({ hasText: 'The washing machine has finished.' }).waitFor();
    await screenshot(page, engine, 'active-display');
    await page.clock.fastForward(60_000);
    assert.equal(await page.locator('#notification-arrival').isVisible(), true, 'the card stays until it is dismissed');
    await page.locator('#notification-dismiss').click(); await page.locator('#notification-arrival').waitFor({ state: 'hidden' });
    assert.equal((await nativeList()).some((item) => item.notification_id === active), false);
    const critical = await create('critical', 'Someone is at the front door.');
    await show(page, critical, 'critical');
    const low = await create('low'); await show(page, low, 'active');
    assert.equal(await page.locator('#notification-message').textContent(), 'Someone is at the front door.');
    await unchanged(page, control, before, 'critical card preserves real dashboard geometry');
    await screenshot(page, engine, 'critical');
    await remove(critical);
    await page.locator('#notification-message').filter({ hasText: 'Canonical native message.' }).waitFor();
    await remove(low);
    await page.locator('#notification-arrival').waitFor({ state: 'hidden' });
    const banner = await create('banner', 'A time-sensitive reminder.'); await show(page, banner, 'time-sensitive');
    await screenshot(page, engine, 'time-sensitive');
    await page.locator('#notification-dismiss').click();
    await page.locator('#notification-arrival').waitFor({ state: 'hidden' });
    assert.equal((await nativeList()).some((item) => item.notification_id === banner), false);
    await page.evaluate(() => document.querySelector('home-assistant')._updateHass({ kioskMode: true }));
    await page.locator('ha-menu-button').waitFor({ state: 'hidden' }); await settle(page);
    const kioskBefore = await geometry(page, control);
    const kiosk = await create('kiosk', 'Doorbell while the header is hidden.'); await show(page, kiosk, 'critical');
    await unchanged(page, control, kioskBefore, 'kiosk critical does not move controls');
    await screenshot(page, engine, 'kiosk-critical');
    await page.locator('#notification-dismiss').click(); await page.locator('#notification-arrival').waitFor({ state: 'hidden' });
    const colors = [];
    for (const dark of [false, true]) {
      await page.evaluate((dark) => { localStorage.selectedTheme = JSON.stringify({ theme: 'default', dark }); localStorage.notificationBrowserEnabled = 'false'; }, dark);
      await page.reload(); await page.locator('#ha-launch-screen').waitFor({ state: 'detached' }); await control.waitFor(); await settle(page);
      const disabled = await geometry(page, control);
      await page.evaluate(() => { localStorage.notificationBrowserEnabled = 'true'; });
      await page.reload(); await ready(page); await page.locator('#ha-launch-screen').waitFor({ state: 'detached' }); await control.waitFor(); await settle(page);
      await hidden(page); await unchanged(page, control, disabled, 'reload retains canonical items without replay or displacement');
      const theme = await create(`theme-${dark}`); await show(page, theme, 'critical');
      colors.push(await page.locator('#notification-arrival').evaluate((node) => getComputedStyle(node).backgroundColor));
      await screenshot(page, engine, dark ? 'dark' : 'light');
      await page.locator('#notification-dismiss').click(); await page.locator('#notification-arrival').waitFor({ state: 'hidden' });
    }
    assert.notEqual(colors[0], colors[1]);
    await page.setViewportSize({ width: 360, height: 640 }); await settle(page);
    const narrow = await geometry(page, control);
    const long = await create('long', 'Long reminder. '.repeat(250)); await show(page, long, 'critical');
    const dismiss = await page.locator('#notification-dismiss').boundingBox();
    assert.ok(dismiss.height >= 48 && dismiss.y + dismiss.height <= 640);
    await unchanged(page, control, narrow, 'narrow real card preserves geometry');
    await screenshot(page, engine, 'narrow-critical');
    await page.evaluate(() => window.__panelNotifications.teardown());
    await unchanged(page, control, narrow, 'teardown preserves real dashboard');
    const config = await page.evaluate(() => document.querySelector('home-assistant').hass.config);
    console.log(JSON.stringify({ engine, browser: browser.version(), ha: config.version, fixture: dashboard, themeColors: colors }));
  });
}

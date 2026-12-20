import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || fileURLToPath(new URL('../../app/src/main/assets/notifications.js', import.meta.url)), 'utf8');
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});

/** The mounted HA document as notifications.js sees it, with the app bridge and a fake clock. */
async function page(browser, { bridge = true } = {}) {
  const context = await browser.newContext({ viewport: { width: 480, height: 480 } });
  const p = await context.newPage();
  await p.clock.install();
  await p.setContent('<!doctype html><home-assistant></home-assistant>');
  await p.evaluate((bridge) => {
    const root = document.querySelector('home-assistant');
    root.attachShadow({ mode: 'open' }).innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>';
    window.bridged = [];
    window.dismissed = [];
    if (bridge) window.haPaneldV2 = { postMessage(value) { window.bridged.push(JSON.parse(value)); } };
    root.hass = {
      auth: { data: { hassUrl: location.origin } },
      connected: true,
      connection: {
        addEventListener() {}, removeEventListener() {},
        subscribeMessage(cb) { window.queueUpdate = cb; queueMicrotask(() => cb({ type: 'current', notifications: {} })); return Promise.resolve(() => {}); },
      },
      callService(domain, service, data) { window.dismissed.push(data.notification_id); return Promise.resolve(); },
    };
  }, bridge);
  await p.addScriptTag({ content: asset });
  await p.waitForFunction(() => window.__panelNotifications && document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface'));
  await p.clock.runFor(10);
  return p;
}
const GARAGE = [{ action: 'CLOSE_GARAGE', title: 'Close it' }, { action: 'URI', title: 'Cameras', uri: '/lovelace/cameras' }];
const add = (p, id, message = 'Garage door open') => p.evaluate(({ id, message }) => window.queueUpdate({ type: 'added', notifications: { [id]: { notification_id: id, title: id, message } } }), { id, message });
const remove = (p, id) => p.evaluate((id) => window.queueUpdate({ type: 'removed', notifications: { [id]: null } }), id);
const show = (p, value) => p.evaluate((v) => window.__panelNotifications.show(v), { prominence: 'passive', ...value });
const card = (p) => p.evaluate(() => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  const section = s.getElementById('notification-arrival');
  const visible = (id) => !s.getElementById(id).hidden;
  return {
    shown: !section.hidden, title: s.getElementById('notification-title').textContent,
    prominence: section.getAttribute('data-prominence'),
    actions: Array.from(s.querySelectorAll('.notification-action')).map((b) => ({ title: b.textContent, disabled: b.disabled })),
    close: visible('notification-close'), dismiss: visible('notification-dismiss'),
  };
});
const click = (p, label) => p.evaluate((label) => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  Array.from(s.querySelectorAll('button')).find((b) => b.textContent === label && !b.hidden).click();
}, label);
const closeCard = (p) => p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-close').click());
const taps = (p) => p.evaluate(() => window.bridged.filter((m) => m.type === 'notificationCallback').map((m) => m.payload));

for (const engine of Object.keys(engines)) {
  test(`${engine}: native notices receive the held action band's geometry and release it with the card`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    const reported = () => p.evaluate(() => window.bridged.filter((m) => m.type === 'notificationActions').at(-1)?.payload.bounds);
    const actionTop = () => p.evaluate(() => {
      const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
      return s.querySelector('.actions').getBoundingClientRect().top / innerHeight;
    });
    await add(p, 'held', 'A message '.repeat(80));
    await show(p, { id: 'held', actions: GARAGE });
    await p.waitForFunction(() => window.bridged.some((m) => m.type === 'notificationActions' && m.payload.bounds !== null), null, { timeout: 2000 });
    assert.ok(Math.abs((await reported()).top - await actionTop()) < 0.001);
    assert.ok((await reported()).top < 0.95, 'the action band has a real clearance');
    await p.setViewportSize({ width: 800, height: 480 });
    await p.clock.runFor(200);
    await p.waitForFunction(() => {
      const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
      return Math.abs(window.bridged.filter((m) => m.type === 'notificationActions').at(-1).payload.bounds.top - s.querySelector('.actions').getBoundingClientRect().top / innerHeight) < 0.001;
    });
    await click(p, 'Close it');
    assert.equal((await taps(p))[0].action, 'CLOSE_GARAGE');
    await remove(p, 'held');
    assert.equal(await reported(), null, 'native notices return to their normal bottom positions');
    await add(p, 'again'); await show(p, { id: 'again', actions: GARAGE });
    await p.evaluate(() => window.__panelNotifications.teardown());
    assert.equal(await reported(), null, 'document teardown releases native placement');
  });

  test(`${engine}: a card with actions is held past every arrival timer until a tap, and the tap reaches the bridge once`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'garage');
    // Phone automations rarely set an interruption level: quiet delivery still shows the buttons.
    assert.equal(await show(p, { id: 'garage', actions: GARAGE }), true);
    let state = await card(p);
    assert.equal(state.shown, true); assert.equal(state.prominence, 'active');
    assert.deepEqual(state.actions, [{ title: 'Close it', disabled: false }, { title: 'Cameras', disabled: false }]);
    assert.equal(state.close, false, 'Close would strand the buttons');
    assert.equal(state.dismiss, true);
    await p.clock.runFor(60_000);
    await p.evaluate(() => document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.querySelector('.notification-action').focus());
    await p.keyboard.press('Escape');
    assert.equal((await card(p)).shown, true, 'held through the 20 s card timer, a minute and Escape');

    await click(p, 'Close it'); await click(p, 'Close it');
    const sent = await taps(p);
    assert.equal(sent.length, 1, 'a second press while the first is in flight sends nothing');
    assert.equal(sent[0].id, 'garage'); assert.equal(sent[0].action, 'CLOSE_GARAGE'); assert.match(sent[0].tap, /^[0-9a-f]{24}$/);
    assert.equal(sent[0].uri, undefined);
    assert.deepEqual((await card(p)).actions.map((a) => a.disabled), [true, true]);
    // Sticky, or refused as stale: the card is still listed, so its buttons re-arm.
    await p.clock.runFor(1500);
    assert.deepEqual((await card(p)).actions.map((a) => a.disabled), [false, false]);
    await click(p, 'Cameras');
    const uri = (await taps(p))[1];
    assert.equal(uri.action, 'URI'); assert.equal(uri.uri, '/lovelace/cameras'); assert.notEqual(uri.tap, sent[0].tap);
    // Panel Assistant removes the HA record; that removal retires the card.
    await remove(p, 'garage');
    assert.equal((await card(p)).shown, false);
    assert.deepEqual(await p.evaluate(() => window.dismissed), [], 'the panel never dismissed it itself');
  });

  test(`${engine}: higher arrivals pass over a held card, which comes back; the newest held card shows first`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'garage'); await show(p, { id: 'garage', actions: GARAGE });
    await add(p, 'door'); await show(p, { id: 'door', prominence: 'critical' });
    assert.equal((await card(p)).title, 'door');
    assert.equal((await card(p)).actions.length, 0);
    await p.clock.runFor(20_000);
    assert.equal((await card(p)).title, 'door', 'a plain card stays until it is closed');
    await closeCard(p);
    let state = await card(p);
    assert.equal(state.title, 'garage', 'the held card returns when the arrival is closed');
    assert.equal(state.actions.length, 2);
    await add(p, 'washer'); await show(p, { id: 'washer', actions: [{ action: 'OK', title: 'OK' }] });
    assert.equal((await card(p)).title, 'washer');
    await remove(p, 'washer');
    assert.equal((await card(p)).title, 'garage', 'removing the newest shows the next still listed');
    // A quiet plain arrival is newer, so it shows; the held card returns when it is closed.
    await add(p, 'quiet'); await show(p, { id: 'quiet' });
    assert.equal((await card(p)).title, 'quiet');
    await closeCard(p);
    assert.equal((await card(p)).title, 'garage');
  });

  test(`${engine}: timeout ends the card but not the HA record; a plain arrival honours it too`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'garage'); await show(p, { id: 'garage', actions: GARAGE, timeout: 30 });
    await p.clock.runFor(29_000);
    assert.equal((await card(p)).shown, true);
    await p.clock.runFor(1_100);
    assert.equal((await card(p)).shown, false);
    assert.deepEqual(await p.evaluate(() => window.dismissed), []);
    await add(p, 'door'); await show(p, { id: 'door', prominence: 'critical', timeout: 2 });
    await p.clock.runFor(1_900);
    assert.equal((await card(p)).shown, true);
    await p.clock.runFor(200);
    assert.equal((await card(p)).shown, false);
    for (const timeout of [0, 1.5, 86_401, '30']) assert.equal(await show(p, { id: `t${timeout}`, timeout }), false);
  });

  test(`${engine}: Dismiss on a held card reports cleared through the bridge and falls back to HA only if nothing removes it`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'garage'); await show(p, { id: 'garage', actions: GARAGE });
    await click(p, 'Dismiss');
    const [cleared] = await taps(p);
    assert.equal(cleared.id, 'garage'); assert.equal(cleared.action, undefined);
    await remove(p, 'garage');
    await p.clock.runFor(5_000);
    assert.deepEqual(await p.evaluate(() => window.dismissed), [], 'Panel Assistant removed it');
    // Panel Assistant no longer knows it (Core restarted under the card): HA's own dismissal still runs.
    await add(p, 'stale'); await show(p, { id: 'stale', actions: GARAGE });
    await click(p, 'Dismiss');
    await p.clock.runFor(3_100);
    assert.deepEqual(await p.evaluate(() => window.dismissed), ['stale']);
  });

  test(`${engine}: reconnect keeps held cards HA still lists; a revised or removed record takes its buttons`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'kept'); await show(p, { id: 'kept', actions: GARAGE });
    await add(p, 'gone'); await show(p, { id: 'gone', actions: GARAGE });
    await add(p, 'edited'); await show(p, { id: 'edited', actions: GARAGE });
    // The same records, re-sent as new objects; one was edited while the socket was down.
    await p.evaluate(() => window.queueUpdate({ type: 'current', notifications: {
      kept: { notification_id: 'kept', title: 'kept', message: 'Garage door open' },
      edited: { notification_id: 'edited', title: 'edited', message: 'Edited while disconnected' } } }));
    let state = await card(p);
    assert.equal(state.title, 'kept', 'unchanged content keeps its card; the edited one lost its buttons'); assert.equal(state.actions.length, 2);
    await add(p, 'gone');
    assert.equal((await card(p)).title, 'kept', 'a record that reappears is not a new arrival');
    await add(p, 'kept', 'Replaced under the same id');
    assert.equal((await card(p)).shown, false, 'old buttons never act for a revised record');
    await p.clock.runFor(60_000);
    assert.equal((await card(p)).shown, false);
    assert.deepEqual(await taps(p), []);
  });

  test(`${engine}: a held card revised while hidden behind a newer one never comes back with its old buttons`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'a'); await show(p, { id: 'a', actions: [{ action: 'OPEN', title: 'Old action' }] });
    await add(p, 'b'); await show(p, { id: 'b', actions: [{ action: 'B', title: 'B action' }] });
    assert.equal((await card(p)).title, 'b');
    await add(p, 'a', 'REPLACED text');
    await remove(p, 'b');
    const state = await card(p);
    assert.equal(state.shown && state.actions.some((x) => x.title === 'Old action'), false, JSON.stringify(state));
    assert.deepEqual(await taps(p), []);
  });

  test(`${engine}: a refused Dismiss still reaches HA when a higher arrival covers the card meanwhile`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'stale'); await show(p, { id: 'stale', actions: GARAGE });
    await click(p, 'Dismiss');
    await add(p, 'door'); await show(p, { id: 'door', prominence: 'critical' });
    await p.clock.runFor(3_100);
    assert.deepEqual(await p.evaluate(() => window.dismissed), ['stale']);
  });

  test(`${engine}: an equal plain arrival over a held card survives unrelated HA events; several URI buttons are admitted`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    await add(p, 'garage'); await show(p, { id: 'garage', actions: GARAGE });
    await add(p, 'door'); await show(p, { id: 'door', prominence: 'active' });
    await add(p, 'unrelated');
    assert.equal((await card(p)).title, 'door', 'plain arrival not cut short');
    await p.clock.runFor(5_100);
    assert.equal((await card(p)).title, 'door', 'a plain card stays until it is closed');
    await closeCard(p);
    assert.equal((await card(p)).title, 'garage', 'the held card returns when it is closed');
    await add(p, 'links');
    assert.equal(await show(p, { id: 'links', actions: [{ action: 'URI', title: 'Cameras', uri: '/lovelace/cameras' }, { action: 'URI', title: 'Map', uri: '/map' }] }), true);
    assert.deepEqual((await card(p)).actions.map((a) => a.title), ['Cameras', 'Map']);
  });

  test(`${engine}: without the app bridge, malformed or excess actions, the arrival is plain or refused; held cards are bounded`, async (t) => {
    const browser = await launch(engine);
    t.after(() => browser.close());
    const bare = await page(browser, { bridge: false });
    await add(bare, 'garage');
    assert.equal(await show(bare, { id: 'garage', actions: GARAGE }), true);
    const plain = await card(bare);
    assert.equal(plain.shown, true, 'no route for a tap: the text is still a card');
    assert.equal(plain.actions.length, 0, 'but without buttons');
    const p = await page(browser);
    for (const actions of [[], [{ action: 'A', title: 'A' }, { action: 'A', title: 'B' }], [{ action: 'URI', title: 'U' }],
      [{ action: 'URI', title: 'U', uri: 'https://example.org' }], [{ action: 'A', title: 'A', uri: '/x' }], [{ action: '', title: 'A' }],
      Array.from({ length: 4 }, (_, i) => ({ action: `A${i}`, title: 'A' }))]) {
      assert.equal(await show(p, { id: 'bad', actions }), false, JSON.stringify(actions));
    }
    for (let i = 0; i < 9; i++) { await add(p, `h${i}`); await show(p, { id: `h${i}`, actions: [{ action: 'OK', title: `OK ${i}` }] }); }
    for (let i = 8; i >= 1; i--) { assert.equal((await card(p)).title, `h${i}`); await remove(p, `h${i}`); }
    assert.equal((await card(p)).shown, false, 'the oldest of nine was released, its text left in HA');
  });

  test(`${engine}: three long action labels and Dismiss fit a 480 px panel without overflow`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser);
    const long = (n) => `${n} `.padEnd(96, 'Wide label ');
    for (const prominence of ['passive', 'time-sensitive', 'critical']) {
      await add(p, prominence, 'Someone is at the door. '.repeat(20));
      await show(p, { id: prominence, prominence, actions: [1, 2, 3].map((n) => ({ action: `A${n}`, title: long(n) })) });
      const box = await p.evaluate(() => {
        const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
        const c = s.getElementById('notification-arrival').getBoundingClientRect();
        const buttons = Array.from(s.querySelectorAll('.notification-action, #notification-dismiss')).map((b) => b.getBoundingClientRect());
        return { c: { left: c.left, right: c.right, top: c.top, bottom: c.bottom }, buttons: buttons.map((b) => ({ left: b.left, right: b.right, top: b.top, bottom: b.bottom, height: b.height })),
          scroll: document.documentElement.scrollWidth, width: innerWidth, height: innerHeight };
      });
      assert.ok(box.c.left >= 0 && box.c.right <= box.width && box.c.top >= 0 && box.c.bottom <= box.height, `${prominence} card inside the viewport`);
      assert.ok(box.scroll <= box.width, 'no horizontal page scroll');
      for (const b of box.buttons) {
        assert.ok(b.left >= box.c.left && b.right <= box.c.right && b.bottom <= box.c.bottom + 0.5, `${prominence} button inside the card`);
        assert.ok(b.height >= 48, 'touch target');
      }
      await remove(p, prominence);
    }
  });
}

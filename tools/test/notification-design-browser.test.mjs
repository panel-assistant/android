import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

// The notification card is drawn in the native Notice's language (Notice.kt), its colours generated
// from tools/tokens/tokens.json. These checks read the rendered card, light and dark, at the panel sizes.
const root = (path) => fileURLToPath(new URL(`../../${path}`, import.meta.url));
const asset = readFileSync(process.env.NOTIFICATIONS_ASSET_FILE || root('app/src/main/assets/notifications.js'), 'utf8');
const mark = readFileSync(root('app/src/main/assets/icon.svg'), 'utf8');
const tokens = JSON.parse(readFileSync(root('tools/tokens/tokens.json'), 'utf8'));
const notice = tokens.native.notice.fields;
const palette = (theme) => Object.fromEntries(Object.entries(notice).map(([k, v]) => [k, v[theme].toLowerCase()]));
const DARK_CARD = palette('dark'), LIGHT_CARD = palette('light');
const WARN = tokens.native.chip.fields.warningBorder;
const CRITICAL = (tokens.web.fixed['edge-crit'] || tokens.web.themed['edge-crit'].dark).toLowerCase();
const engines = { chromium, webkit };
const launch = (name) => engines[name].launch(name === 'chromium' ? { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] } : {});
const hex = (rgb) => '#' + rgb.match(/\d+/g).slice(0, 3).map((n) => Number(n).toString(16).padStart(2, '0')).join('');

async function page(browser, { dark, width = 480, height = 480 }) {
  const context = await browser.newContext({ viewport: { width, height } });
  const p = await context.newPage();
  await p.clock.install();
  await p.setContent('<!doctype html><body style="margin:0"><home-assistant></home-assistant></body>');
  await p.evaluate(({ dark, mark }) => {
    const host = document.querySelector('home-assistant');
    host.attachShadow({ mode: 'open' }).innerHTML = '<home-assistant-main style="position:fixed;inset:0;display:block"></home-assistant-main>';
    window.__panelNotificationStrings = {};
    window.__panelNotificationMark = mark;
    window.haPaneldV2 = { postMessage() {} };
    // A picture arrives through the dashboard's sign-in only when a test supplies one (window.picture).
    host.hass = { themes: { darkMode: dark }, auth: { data: { hassUrl: 'http://ha.test' } }, connected: true,
      fetchWithAuth: (path) => (window.picture ? window.picture() : new Promise(() => {}))
        .then((r) => Object.defineProperty(r, 'url', { value: 'http://ha.test' + path })),
      connection: { addEventListener() {}, removeEventListener() {},
        subscribeMessage(cb) { window.q = cb; queueMicrotask(() => cb({ type: 'current', notifications: {} })); return Promise.resolve(() => {}); } },
      callService() { return Promise.resolve(); } };
  }, { dark, mark });
  await p.addScriptTag({ content: asset });
  await p.clock.runFor(20);
  return p;
}
const arrive = async (p, id, value, message = 'The garage door has been open for 15 minutes.') => {
  await p.evaluate(({ id, message }) => window.q({ type: 'added', notifications: { [id]: { notification_id: id, title: 'Garage door open', message } } }), { id, message });
  assert.equal(await p.evaluate((v) => window.__panelNotifications.show(v), { id, ...value }), true);
  await p.clock.runFor(20);
};
const look = (p) => p.evaluate(() => {
  const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
  const card = s.getElementById('notification-arrival'), cs = getComputedStyle(card);
  const box = (el) => { const r = el.getBoundingClientRect(); return { left: r.left, right: r.right, top: r.top, bottom: r.bottom, width: r.width, height: r.height }; };
  const buttons = Array.from(s.querySelectorAll('button')).filter((b) => b.offsetParent !== null);
  return {
    form: card.getAttribute('data-form'), background: cs.backgroundColor, edge: cs.borderTopColor, edgeWidth: parseFloat(cs.borderTopWidth),
    radius: parseFloat(cs.borderTopLeftRadius), card: box(card), viewport: { width: innerWidth, height: innerHeight },
    pill: s.getElementById('notification-pill').textContent, pillShown: getComputedStyle(s.querySelector('.pill')).display !== 'none',
    dot: getComputedStyle(s.querySelector('.dot')).backgroundColor,
    title: box(s.getElementById('notification-title')), titleWeight: getComputedStyle(s.getElementById('notification-title')).fontWeight,
    image: s.getElementById('notification-image').hidden ? null : box(s.getElementById('notification-image')),
    stacked: s.getElementById('notification-actions').classList.contains('stacked'),
    buttons: buttons.map((b) => ({ text: b.textContent, primary: b.classList.contains('primary'), background: getComputedStyle(b).backgroundColor, box: box(b) })),
    markShown: getComputedStyle(s.querySelector('.mark')).display !== 'none',
    contentFits: (() => { const c = s.querySelector('.content'); return c.scrollHeight <= c.clientHeight + 1; })(),
    message: (() => { const m = s.getElementById('notification-message'), lines = m.clientHeight / parseFloat(getComputedStyle(m).lineHeight); return { whole: m.scrollHeight <= m.clientHeight + 1, lines }; })(),
  };
});

for (const engine of Object.keys(engines)) {
  for (const dark of [false, true]) {
    const card = dark ? LIGHT_CARD : DARK_CARD, edge = dark ? DARK_CARD.accent : LIGHT_CARD.accent;
    test(`${engine} ${dark ? 'dark' : 'light'} dashboard: a held card is the Notice, inverted, its first action filled`, async (t) => {
      const browser = await launch(engine); t.after(() => browser.close());
      const p = await page(browser, { dark });
      await arrive(p, 'garage', { prominence: 'time-sensitive', actions: [{ action: 'C', title: 'Close it' }, { action: 'L', title: 'Leave open' }] });
      const v = await look(p);
      assert.equal(v.form, 'card');
      assert.equal(hex(v.background), card.surface, 'the card is inverted against the dashboard');
      assert.equal(hex(v.edge), edge, "edged in the backdrop's accent");
      assert.ok(v.edgeWidth >= 3 && v.radius >= 23, `4 px edge and 24 px corner, got ${v.edgeWidth}/${v.radius}`);
      assert.equal(v.pill, 'Time-sensitive');
      assert.equal(hex(v.dot), (dark ? WARN.light : WARN.dark).toLowerCase(), 'time-sensitive is an amber dot, not a fill');
      assert.equal(Number(v.titleWeight), 500);
      assert.deepEqual(v.buttons.map((b) => [b.text, b.primary]), [['Close it', true], ['Leave open', false], ['Dismiss', false]]);
      assert.equal(hex(v.buttons[0].background), card.accent, 'the first action is filled in the accent');
      assert.ok(v.buttons.every((b) => b.box.height >= 48), 'touch targets');
      assert.ok(v.card.top < 20, 'cards sit at the top, as the Notice overlay does');
    });

    test(`${engine} ${dark ? 'dark' : 'light'} dashboard: severity is the pill word and dot; a routine toast is the compact notice`, async (t) => {
      const browser = await launch(engine); t.after(() => browser.close());
      const p = await page(browser, { dark });
      await arrive(p, 'leak', { prominence: 'critical' });
      let v = await look(p);
      assert.equal(v.pill, 'Critical'); assert.equal(hex(v.dot), CRITICAL);
      assert.equal(hex(v.edge), CRITICAL, 'a critical card is edged in the critical red');
      await p.evaluate(() => window.q({ type: 'removed', notifications: { leak: null } }));
      await arrive(p, 'toast', { prominence: 'active' }, 'The washing machine has finished.');
      v = await look(p);
      assert.equal(v.form, 'compact'); assert.equal(v.pillShown, false); assert.equal(v.markShown, true);
      assert.equal(hex(v.background), card.surface);
      assert.deepEqual(v.buttons.map((b) => [b.box.width >= 48, b.box.height >= 48]), [[true, true]], 'one full-size close');
      assert.ok(v.card.bottom > v.viewport.height - 30 && v.card.width < v.viewport.width - 30, 'a compact notice at the bottom, sized to its text');
    });
  }

  test(`${engine}: a card with a timeout counts down on its Dismiss button and leaves at zero`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser, { dark: false });
    await arrive(p, 'gate', { prominence: 'time-sensitive', timeout: 3605, actions: [{ action: 'C', title: 'Close it' }] });
    const dismiss = () => p.evaluate(() => { const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot;
      return { text: s.getElementById('notification-dismiss').textContent, shown: !s.getElementById('notification-arrival').hidden }; });
    assert.deepEqual(await dismiss(), { text: 'Dismiss1:00:05', shown: true });
    await p.clock.runFor(1000);
    assert.equal((await dismiss()).text, 'Dismiss1:00:04');
    await p.clock.runFor(5000);
    assert.equal((await dismiss()).text, 'Dismiss59:59');
    // Most of the hour is one jump, as when the panel sleeps: stepping through it fired 18,000 theme polls
    // and 3,600 countdown ticks, two to three minutes per engine. The last ten seconds still tick.
    await p.clock.fastForward(3589 * 1000);
    assert.equal((await dismiss()).text, 'Dismiss0:10', 'the countdown catches up after a jump');
    await p.clock.runFor(9500);
    assert.deepEqual(await dismiss(), { text: 'Dismiss0:01', shown: true });
    await p.clock.runFor(1000);
    assert.equal((await dismiss()).shown, false, 'the card leaves when its time is up');
    await arrive(p, 'plain', { prominence: 'time-sensitive', actions: [{ action: 'C', title: 'Close it' }] });
    assert.deepEqual(await dismiss(), { text: 'Dismiss', shown: true }, 'no countdown without a timeout');
  });

  test(`${engine}: a compact notice keeps its title to one line and opens the list from a tap or a key`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser, { dark: false });
    await p.evaluate(() => { window.opened = 0; document.querySelector('home-assistant').shadowRoot.querySelector('home-assistant-main').addEventListener('hass-show-notifications', () => { window.opened++; }); });
    await p.evaluate(() => window.q({ type: 'added', notifications: { wash: { notification_id: 'wash', title: 'The washing machine in the utility room has finished its long cotton cycle', message: 'Unload it soon.' } } }));
    assert.equal(await p.evaluate(() => window.__panelNotifications.show({ id: 'wash', prominence: 'active' })), true);
    await p.clock.runFor(20);
    const s = () => 'document.querySelector("home-assistant").shadowRoot.querySelector("panel-assistant-notification-surface").shadowRoot';
    const title = await p.evaluate((q) => { const h = eval(q).getElementById('notification-title'); return { h: h.getBoundingClientRect().height, line: parseFloat(getComputedStyle(h).lineHeight) }; }, s());
    assert.ok(title.h < title.line * 1.5, `one line of title, got ${title.h} at ${title.line}`);
    const content = await p.evaluate((q) => { const c = eval(q).querySelector('.content'); return { role: c.getAttribute('role'), tab: c.tabIndex }; }, s());
    assert.deepEqual(content, { role: 'button', tab: 0 }, 'reachable without touch');
    await p.evaluate((q) => eval(q).querySelector('.content').dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true })), s());
    assert.equal(await p.evaluate(() => window.opened), 1, 'Enter opens the list');
    assert.equal((await look(p)).card.height, 0, 'and the notice goes');
    await p.evaluate(() => window.q({ type: 'added', notifications: { dry: { notification_id: 'dry', title: 'Dryer done', message: 'Unload it soon.' } } }));
    await p.evaluate(() => window.__panelNotifications.show({ id: 'dry', prominence: 'active' })); await p.clock.runFor(20);
    await p.evaluate((q) => eval(q).querySelector('.content').click(), s());
    assert.equal(await p.evaluate(() => window.opened), 2, 'a tap opens the list');
  });

  test(`${engine}: a held card follows a theme switch and a resized window`, async (t) => {
    const browser = await launch(engine); t.after(() => browser.close());
    const p = await page(browser, { dark: false });
    await arrive(p, 'garage', { prominence: 'time-sensitive', actions: [{ action: 'C', title: 'Close it' }] });
    assert.equal(hex((await look(p)).background), DARK_CARD.surface);
    // Home Assistant's own switch: no media change and no event, only the mode it reports.
    await p.evaluate(() => { document.querySelector('home-assistant').hass.themes.darkMode = true; });
    await p.waitForTimeout(150); await p.clock.runFor(200);
    assert.equal(hex((await look(p)).background), LIGHT_CARD.surface, 'inverted again after the switch');
    // And a dashboard with no theme of its own follows the system setting.
    await p.evaluate(() => { delete document.querySelector('home-assistant').hass.themes.darkMode; });
    await p.emulateMedia({ colorScheme: 'light' }); await p.waitForTimeout(150); await p.clock.runFor(200);
    assert.equal(hex((await look(p)).background), DARK_CARD.surface, 'inverted again after the system switch');
    const before = (await look(p)).buttons[0].box.height;
    await p.setViewportSize({ width: 320, height: 320 }); await p.waitForTimeout(150); await p.clock.runFor(200);
    assert.ok((await look(p)).buttons[0].box.height >= 48 && (await look(p)).card.right <= 320, 'laid out again for the new size');
    assert.ok(before >= 48);
  });

  for (const [width, height] of [[480, 480], [360, 640], [1024, 600]]) {
    test(`${engine} ${width}x${height}: long labels stack inside the card; an image is a tile beside the title`, async (t) => {
      const browser = await launch(engine); t.after(() => browser.close());
      const p = await page(browser, { dark: false, width, height });
      const long = (n) => `${n} `.padEnd(60, 'Long label ');
      await arrive(p, 'long', { prominence: 'active', image: '/api/image_proxy/image.cam', actions: [1, 2, 3].map((n) => ({ action: `A${n}`, title: long(n) })) });
      await p.evaluate(() => { const s = document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot; s.getElementById('notification-image').hidden = false; });
      const v = await look(p);
      assert.equal(v.form, 'card', 'a toast with a picture is a card');
      assert.ok(v.card.left >= 0 && v.card.right <= width && v.card.bottom <= height, 'card inside the viewport');
      assert.ok(v.card.width <= 600 + 1, 'never wider than the Notice');
      assert.equal(v.stacked, true, 'labels that do not fit side by side go two to a row');
      const [a, b, c, d] = v.buttons.map((x) => x.box);
      assert.ok(Math.abs(a.top - b.top) < 1 && Math.abs(c.top - d.top) < 1 && c.top >= a.bottom, 'two buttons to each row');
      assert.ok(Math.abs(a.width - b.width) < 1 && b.left > a.right, 'two equal columns');
      for (const b of v.buttons) assert.ok(b.box.left >= v.card.left && b.box.right <= v.card.right + 0.5, `${b.text.slice(0, 8)} inside the card`);
      assert.ok(v.image.right <= v.title.left && Math.abs(v.image.width - v.image.height) < 1, 'a square tile beside the title');
    });

    test(`${engine} ${width}x${height}: a crowded card is never cut mid-line; the message gives way only where it must`, async (t) => {
      const browser = await launch(engine); t.after(() => browser.close());
      const p = await page(browser, { dark: true, width, height });
      const message = 'A parcel was left on the step at 14:02. The courier says it needs a signature, so please bring it in before it rains this afternoon.';
      await p.evaluate(() => {
        const c = Object.assign(document.createElement('canvas'), { width: 64, height: 64 });
        c.getContext('2d').fillRect(0, 0, 64, 64);
        window.picture = () => new Promise((resolve) => c.toBlob((b) => resolve(new Response(b, { headers: { 'content-type': 'image/png' } })), 'image/png'));
      });
      await arrive(p, 'parcel', { prominence: 'critical', image: '/api/image_proxy/image.cam', actions: [{ action: 'C', title: 'Open the cameras' }, { action: 'B', title: 'I have brought it in' }] }, message);
      // The picture lands after the card is laid out, as it does on a panel.
      await p.waitForFunction(() => !document.querySelector('home-assistant').shadowRoot.querySelector('panel-assistant-notification-surface').shadowRoot.getElementById('notification-image').hidden);
      const v = await look(p);
      assert.ok(v.image, 'the picture is shown');
      assert.ok(v.contentFits, 'title and message fit without scrolling');
      assert.ok(v.message.lines >= 1 && Math.abs(v.message.lines - Math.round(v.message.lines)) < 0.05, `whole lines of message, got ${v.message.lines}`);
      if (height < 600) assert.ok(!v.message.whole, 'the message gives way on a small panel');
      else assert.ok(v.message.whole, 'the whole message on a larger panel');
    });

    test(`${engine} ${width}x${height}: a long critical message with buttons side by side ends on a whole line`, async (t) => {
      const browser = await launch(engine); t.after(() => browser.close());
      const p = await page(browser, { dark: false, width, height });
      const message = Array.from({ length: 12 }, (_, i) => `Sensor ${i + 1} under the sink reports water.`).join(' ');
      await arrive(p, 'leak', { prominence: 'critical', actions: [{ action: 'OK', title: 'OK' }] }, message);
      await p.evaluate(() => window.q({ type: 'changed', notifications: {} }));
      const v = await look(p);
      assert.equal(v.stacked, false, 'one short button stays side by side');
      assert.ok(v.contentFits, 'title and message fit without scrolling');
      assert.ok(v.message.lines >= 1 && Math.abs(v.message.lines - Math.round(v.message.lines)) < 0.05, `whole lines of message, got ${v.message.lines}`);
    });
  }
}

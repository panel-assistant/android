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
    host.hass = { themes: { darkMode: dark }, auth: { data: { hassUrl: location.origin } }, connected: true,
      fetchWithAuth: () => new Promise(() => {}),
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
      assert.equal(hex(v.edge), edge, 'critical keeps the Notice edge; its signal is the word and dot');
      await p.evaluate(() => window.q({ type: 'removed', notifications: { leak: null } }));
      await arrive(p, 'toast', { prominence: 'active' }, 'The washing machine has finished.');
      v = await look(p);
      assert.equal(v.form, 'compact'); assert.equal(v.pillShown, false); assert.equal(v.markShown, true);
      assert.equal(hex(v.background), card.surface);
      assert.deepEqual(v.buttons.map((b) => [b.box.width >= 48, b.box.height >= 48]), [[true, true]], 'one full-size close');
      assert.ok(v.card.bottom > v.viewport.height - 30 && v.card.width < v.viewport.width - 30, 'a compact notice at the bottom, sized to its text');
    });
  }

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
      assert.equal(v.stacked, true, 'labels that do not fit side by side stack at full width');
      for (const b of v.buttons) assert.ok(b.box.left >= v.card.left && b.box.right <= v.card.right + 0.5, `${b.text.slice(0, 8)} inside the card`);
      assert.ok(v.image.right <= v.title.left && Math.abs(v.image.width - v.image.height) < 1, 'a square tile beside the title');
    });
  }
}

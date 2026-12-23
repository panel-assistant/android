// HaNotice.row (i18n.js) and the server's notice() must draw the same row, so a banner looks the same whether
// the server painted it at first load or a script redrew it later. Run NoticeFixtureTest first: it writes the
// rows the server draws.
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const chrome = process.env.CHROME || '/usr/bin/chromium';
// [[severity, title, detail, action], the markup notice() draws from them in English].
const rows = JSON.parse(await readFile(new URL('../../app/build/test-fixtures/notices/rows.json', import.meta.url), 'utf8'));

test('HaNotice.row draws the same markup as the server notice()', { skip: !existsSync(chrome) && `no Chromium at ${chrome}` }, async (t) => {
  const browser = await chromium.launch({ headless: true, executablePath: chrome, args: ['--no-sandbox'] });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.setContent(`<!doctype html><html lang="en"><head>${i18nBridge()}</head><body></body></html>`);
  assert.ok(rows.length > 0, 'the server drew some rows');
  for (const [args, expected] of rows) {
    const html = await page.evaluate((a) => window.HaNotice.row(...a).outerHTML, args);
    assert.equal(html, expected, `HaNotice.row(${JSON.stringify(args)})`);
  }
});

// The shared pill rule (info.css .pill/.notice-pill) must leave a row's quietness to the row: an
// Unavailable or Resolved row is dim as a whole, pill included, and only the five that ask for
// attention carry the accent dot.
test('a notice pill takes its row\'s colour and the dot marks only the severities that ask for attention', { skip: !existsSync(chrome) && `no Chromium at ${chrome}` }, async (t) => {
  const css = await readFile(new URL('../../app/src/main/assets/info.css', import.meta.url), 'utf8');
  const browser = await chromium.launch({ headless: true, executablePath: chrome, args: ['--no-sandbox'] });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.setContent(`<!doctype html><html lang="en"><head><style>${css}</style>${i18nBridge()}</head><body></body></html>`);
  const severities = ['action_needed', 'warning', 'working', 'update', 'note', 'unavailable', 'resolved'];
  const seen = await page.evaluate((list) => list.map((severity) => {
    const row = document.body.appendChild(window.HaNotice.row(severity, 'Title', 'Detail', ''));
    const pill = row.querySelector('.notice-pill');
    return { severity, row: getComputedStyle(row).color, pill: getComputedStyle(pill).color, dot: getComputedStyle(pill, '::before').display !== 'none' };
  }), severities);
  for (const { severity, row, pill, dot } of seen) {
    assert.equal(pill, row, `${severity}: the pill word is the row's colour`);
    assert.equal(dot, !['unavailable', 'resolved'].includes(severity), `${severity}: accent dot`);
  }
  assert.notEqual(seen.find((s) => s.severity === 'resolved').row, seen.find((s) => s.severity === 'warning').row, 'a resolved row is quieter than a warning');
});

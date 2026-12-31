// Every page in light and dark against WCAG 2.2 level A and AA: text contrast, names on controls and touch target
// size, as axe-core measures them in the state the layout gate's fixtures reach. Colours a fixture does not show are
// held by tokens-contrast.test.mjs. Narrow a run with LAYOUT_PAGES.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import test from 'node:test';
import { PAGE_WAIT_MS, THEMES, VIEWS, launch, loadCatalogues, selection, startLayoutServer } from './language-layout/harness.mjs';
import { PAGES } from './language-layout/pages/index.mjs';

const AXE = readFileSync(createRequire(import.meta.url).resolve('axe-core/axe.min.js'), 'utf8');
const RULES = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
const { catalogues, locales } = await loadCatalogues();
const server = await startLayoutServer(PAGES, catalogues, locales);
const origin = `http://127.0.0.1:${server.address().port}`;
const browser = await launch('chromium');
test.after(async () => { await browser.close(); await new Promise((done) => server.close(done)); });
const view = VIEWS.find((item) => item.name === 'direct-desktop');

/** The page's failures, one line per rule, element and measured value. */
async function failures(pageDef, theme, prepare) {
  // Reduced motion stops a transition from being measured half way through its colours.
  const page = await browser.newPage({ viewport: { width: view.width, height: view.height }, reducedMotion: 'reduce' });
  page.setDefaultTimeout(PAGE_WAIT_MS);
  try {
    await page.goto(`${origin}${pageDef.path}?lang=en&theme=${theme}`, { waitUntil: 'domcontentloaded' });
    await pageDef.ready(page.mainFrame(), { locale: 'en', theme, view });
    if (pageDef.exercise) await pageDef.exercise(page.mainFrame(), { locale: 'en', theme, view });
    // Off-screen cards skip rendering until scrolled to; axe must see them all.
    await page.addStyleTag({ content: '*{content-visibility:visible!important}' });
    if (prepare) await page.evaluate(prepare);
    await page.evaluate(AXE);
    return await page.evaluate(async (runOnly) => {
      const { violations } = await axe.run(document, { runOnly, resultTypes: ['violations'] });
      // A sleep lane's name starts with the label it shows and then says in words what its strip draws, so the short
      // state words inside the strip are deliberately not part of the name.
      const described = (rule, node) => rule.id === 'label-content-name-mismatch' && document.querySelector(node.target.join(' ')).closest('.auto-sleep-lane');
      // The profile note's links sit on the lines of a text note, so its line height sets their size.
      const inNote = (rule, node) => rule.id === 'target-size' && document.querySelector(node.target.join(' ')).closest('.profile-reference-links');
      return violations.flatMap((rule) => rule.nodes.filter((node) => !described(rule, node) && !inNote(rule, node)).map((node) => {
        const seen = node.any[0]?.data;
        return `${rule.id} ${node.target.flat().join(' ')}${seen?.contrastRatio ? ` ${seen.contrastRatio}:1, ${seen.fgColor} on ${seen.bgColor}` : ''}`;
      }));
    }, RULES);
  } finally { await page.close(); }
}

for (const name of selection(PAGES, locales).pages) for (const theme of THEMES) {
  test(`${name} in ${theme} meets WCAG 2.2 AA`, { timeout: 60_000 }, async () => {
    const found = await failures(PAGES.find((page) => page.name === name), theme);
    assert.deepEqual(found, [], `${found.length} accessibility failure(s)`);
  });
}

test('the check fails on faint text, an unnamed control and a target too small to press', { timeout: 60_000 }, async () => {
  const found = await failures(PAGES.find((page) => page.name === 'setup'), 'light', () => {
    document.body.insertAdjacentHTML('beforeend', '<p id="t-faint" style="color:#999;background:#fff">Faint text</p><select id="t-unnamed"><option>One</option></select>'
      + '<div style="line-height:0"><button id="t-small" aria-label="One" style="all:unset;width:12px;height:12px"></button><button aria-label="Two" style="all:unset;width:12px;height:12px"></button></div>');
  });
  for (const expected of ['color-contrast #t-faint', 'select-name #t-unnamed', 'target-size #t-small']) {
    assert.ok(found.some((line) => line.startsWith(expected)), `${expected} is reported: ${found.join('; ')}`);
  }
});

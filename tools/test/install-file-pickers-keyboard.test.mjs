// The Install page's three file pickers are labels drawn as buttons, so their inputs must take keyboard focus and
// the label must show it.
import assert from 'node:assert/strict';
import test from 'node:test';
import { BROWSERS, PAGE_WAIT_MS, launch, loadCatalogues, startLayoutServer } from './language-layout/harness.mjs';
import install from './language-layout/pages/install.mjs';

for (const engine of BROWSERS) {
  test(`${engine}: Tab reaches every Install file picker and shows where it is`, async (t) => {
    const browser = await launch(engine);
    const { catalogues, locales } = await loadCatalogues();
    const server = await startLayoutServer([install], catalogues, locales);
    t.after(async () => { await browser.close(); await new Promise((resolve) => server.close(resolve)); });
    const page = await browser.newPage();
    page.setDefaultTimeout(PAGE_WAIT_MS);
    await page.goto(`http://127.0.0.1:${server.address().port}${install.path}?lang=en`);
    for (const [before, picker] of [['#apk-allow', '#apk-file'], ['#rs-pw', '#rs-file'], ['button[onclick^="configExport"]', '#cfg-import-file']]) {
      await page.locator(before).focus();
      await page.keyboard.press('Tab');
      assert.equal(await page.evaluate(() => '#' + document.activeElement.id), picker);
      assert.equal(await page.locator(picker).evaluate((input) => getComputedStyle(input.closest('label')).outlineStyle), 'solid', `${picker} shows its focus`);
    }
  });
}

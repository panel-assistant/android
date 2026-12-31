import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { chrome, json, browserTest } from './fixtures/browser-harness.mjs';
import { requestBody } from './fixtures/dashboard-screenshot.mjs';
import { fixture, startHarness } from './fixtures/configure-page.mjs';
import { tabTo } from './fixtures/keyboard.mjs';

const endonyms = {
  sv: 'Svenska',
  da: 'Dansk',
  'pt-PT': 'Português (Portugal)',
  nb: 'Norsk bokmål',
  ro: 'Română',
  hu: 'Magyar',
  'zh-Hant': '繁體中文',
  fi: 'Suomi',
};
const options = ['auto', 'en', 'de', 'fr', 'it', 'es', 'zh-Hans', 'nl', 'pl', 'uk', 'cs', 'pt-BR', ...Object.keys(endonyms)];
const chooser = '#cfg-ui_language select';

const browserOverrides = new Map([
  ['pt', true],
  ['no-NO', true],
  ['zh-HK', true],
  ['pt-AO', false],
  ['nn-NO', false],
]);

for (const [engine, launcher] of [['Chromium', chromium], ['WebKit', webkit]]) {
  browserTest(`Class C Configure language chooser saves each canonical tag and returns to English in ${engine}`, async (t) => {
    let language = 'auto';
    let documents = 0;
    const posts = [];
    const schemaReads = [];
    const harness = await startHarness(async (path, request) => {
      if (path === '/api/v1/config/schema') {
        schemaReads.push([language, new URL(request.url, 'http://panel.test').searchParams.get('lang')]);
        return json([{ key: 'ui_language', label: 'Interface language', labelLanguage: 'en',
          group: 'System', type: 'ENUM', available: true, options }]);
      }
      if (path === '/api/v1/config') {
        if (request.method === 'POST') {
          const body = new URLSearchParams(await requestBody(request));
          posts.push(Object.fromEntries(body));
          language = body.get('ui_language');
          return json({ ok: true, message: 'Saved.' });
        }
        return json({ settings: { ui_language: language }, ha_expose: {}, ha_auth: { configured: false } });
      }
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
      if (path === '/api/v1/config/discovery') return json({});
      if (path === '/health') return { body: 'ok cfg=class-c-locale' };
    }, () => {
      documents++;
      return fixture({}, language === 'auto' ? 'en' : language);
    });
    t.after(() => new Promise(resolve => harness.server.close(resolve)));
    const browser = await launcher.launch(engine === 'Chromium' ? { executablePath: chrome } : {});
    t.after(() => browser.close());
    for (const [tag, endonym] of Object.entries(endonyms)) {
      language = 'auto';
      const startDocuments = documents;
      const startPosts = posts.length;
      const startReads = schemaReads.length;
      const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
      page.setDefaultTimeout(8_000);
      try {
        await page.addInitScript(() => {
          if (sessionStorage.getItem('chooser-entered')) return;
          sessionStorage.setItem('chooser-entered', 'yes');
          localStorage.setItem('selectedLanguage', JSON.stringify('fr'));
        });
        await page.goto(harness.url + '?lang=fr');
        const select = page.locator(chooser);
        assert.equal(await select.locator(`option[value="${tag}"]`).textContent(), endonym, tag);
        assert.equal(await select.locator('option[value="en"]').textContent(), 'English', tag);

        for (const value of [tag, 'en']) {
          await page.evaluate(() => { window.beforeLanguageSave = true; });
          await select.selectOption(value);
          await page.waitForFunction(({ selector, saved }) => !window.beforeLanguageSave &&
            document.querySelector(selector)?.value === saved, { selector: chooser, saved: value });
          assert.equal(new URL(page.url()).searchParams.has('lang'), false, value);
          assert.equal(await page.evaluate(() => localStorage.getItem('selectedLanguage')), null, value);
          await select.scrollIntoViewIfNeeded();
          assert.equal(await select.evaluate(control => {
            const bounds = control.getBoundingClientRect();
            return bounds.left >= 0 && bounds.right <= window.innerWidth && bounds.width > 0;
          }), true, value);
        }
        assert.equal(documents - startDocuments, 3, tag);
        assert.deepEqual(posts.slice(startPosts), [{ ui_language: tag }, { ui_language: 'en' }], tag);
        const reads = schemaReads.slice(startReads);
        assert.ok(reads.some(([locale, override]) => locale === tag && override === null), tag);
        assert.ok(reads.some(([locale, override]) => locale === 'en' && override === null), tag);
      } finally {
        await page.close();
      }
    }
  });
  browserTest(`A keyboard user who chooses a language is still on its row after the page reloads in ${engine}`, async (t) => {
    let language = 'auto', on = 'false';
    const harness = await startHarness(async (path, request) => {
      if (path === '/api/v1/config/schema') return json([
        { key: 'ui_language', label: 'Interface language', labelLanguage: 'en', group: 'System', type: 'ENUM', available: true, options },
        { key: 'boot_start', label: 'Next setting', group: 'System', type: 'BOOL', available: true }]);
      if (path === '/api/v1/config') {
        if (request.method === 'POST') {
          const body = new URLSearchParams(await requestBody(request));
          language = body.get('ui_language') ?? language; on = body.get('boot_start') ?? on;
          return json({ ok: true, message: 'Saved.' });
        }
        return json({ settings: { ui_language: language, boot_start: on }, ha_expose: {}, ha_auth: { configured: false } });
      }
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
    }, () => fixture({}, language === 'auto' ? 'en' : language));
    const browser = await launcher.launch(engine === 'Chromium' ? { executablePath: chrome } : {});
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    const page = await browser.newPage();
    page.setDefaultTimeout(5_000);
    await page.goto(harness.url);
    const select = page.locator(chooser);
    await select.waitFor();
    await tabTo(page, select);
    await page.evaluate(() => { window.beforeReload = true; });
    await select.selectOption('da');
    await page.waitForFunction((selector) => !window.beforeReload && document.activeElement?.matches(selector), chooser);
    // The next setting is a few stops on, as it was before the reload.
    await tabTo(page, page.locator('#cfg-boot_start [role=switch]'), 3);
    // The switch shows the change before the panel answers, so wait for the answer as well.
    await Promise.all([
      page.waitForResponse((response) => response.url().endsWith('/api/v1/config') && response.request().method() === 'POST'),
      page.keyboard.press('Enter'),
    ]);
    await page.locator('#cfg-boot_start [role=switch][aria-checked=true]').waitFor();
    assert.equal(on, 'true');
  });
  browserTest(`Class C Configure preserves an admitted alias and uses the connected HA language for an unsupported tag in ${engine}`, async (t) => {
    const schemaReads = [];
    const harness = await startHarness((path, request) => {
      if (path === '/api/v1/config/schema') {
        const query = new URL(request.url, 'http://panel.test').searchParams;
        const browserLanguage = query.get('lang');
        const haLanguage = query.get('ha_lang');
        schemaReads.push([browserLanguage, haLanguage]);
        const label = haLanguage ? 'Anzeigename' : 'Friendly name';
        return json([
          { key: 'friendly_name', label, group: 'Identity', type: 'STRING', available: true },
          { key: 'ha_url', label: 'Home Assistant URL', group: 'Home Assistant connection', type: 'STRING', available: true },
        ]);
      }
      if (path === '/api/v1/config') {
        return json({
          settings: { friendly_name: 'Panel', ui_language: 'auto', ha_url: 'http://ha.test' }, ha_expose: {},
          ha_auth: { configured: true },
        });
      }
      if (path === '/api/v1/ha/oauth/status') {
        return json({ phase: 'connected', display_name: 'Owner', language: 'de-DE' });
      }
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
      if (path === '/api/v1/config/discovery') return json({});
      if (path === '/api/v1/config/home-dashboards') {
        return json({ queried: true, items: [], default: { explicit: false, path: '' } });
      }
    });
    t.after(() => new Promise(resolve => harness.server.close(resolve)));
    const browser = await launcher.launch(engine === 'Chromium' ? { executablePath: chrome } : {});
    t.after(() => browser.close());

    for (const [tag, admitted] of browserOverrides) {
      const before = schemaReads.length;
      const page = await browser.newPage();
      page.setDefaultTimeout(5_000);
      try {
        await page.addInitScript((value) => localStorage.setItem('selectedLanguage', JSON.stringify(value)), tag);
        await page.goto(harness.url);
        await page.getByText('Connected as Owner', { exact: true }).waitFor();
        await page.getByText(admitted ? 'Friendly name' : 'Anzeigename', { exact: true }).waitFor();
        assert.equal(await page.evaluate(() => JSON.parse(localStorage.getItem('selectedLanguage'))), tag);
        const expected = admitted ? [[tag, null]] : [[tag, null], [tag, 'de-DE']];
        assert.deepEqual(schemaReads.slice(before), expected, tag);
      } finally {
        await page.close();
      }
    }
  });

}

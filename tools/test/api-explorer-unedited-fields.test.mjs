import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium } from 'playwright-core';

const htmlAsset = fileURLToPath(new URL('../../app/src/main/assets/api.html', import.meta.url));
const apiAsset = fileURLToPath(new URL('../../app/src/main/assets/api.js', import.meta.url));
const helperAsset = fileURLToPath(new URL('../../app/src/main/assets/i18n.js', import.meta.url));
const chrome = process.env.CHROME || '/usr/bin/chromium';

function jsonResponse(response, body, status = 200) {
  response.writeHead(status, { 'content-type': 'application/json; charset=utf-8' });
  response.end(typeof body === 'string' ? body : JSON.stringify(body));
}

async function rig(t, { strings = {}, spec, failSpec = false, initScript } = {}) {
  assert.ok(existsSync(chrome), `Chromium is required for the API Explorer browser gate: ${chrome}`);
  const [htmlSource, apiSource, helperSource, transportSource] = await Promise.all([
    readFile(htmlAsset, 'utf8'), readFile(apiAsset, 'utf8'), readFile(helperAsset, 'utf8'),
    readFile(new URL('../../app/src/main/assets/transport.js', import.meta.url), 'utf8'),
  ]);
  const requests = [];
  const payload = JSON.stringify({
    locale: 'zh-Hans',
    strings,
    languages: Object.fromEntries(Object.keys(strings).map((key) => [key, 'zh-Hans'])),
  }).replaceAll('<', '\\u003c');
  const pageHtml = htmlSource
    .replace('__API_BRAND__', '')
    .replace('__API_LANG__', 'zh-Hans')
    .replace('__API_BACK_HREF__', '/?lang=zh-Hans')
    .replace('__API_I18N_PAYLOAD__', payload);
  const server = createServer(async (request, response) => {
    const url = new URL(request.url, 'http://panel.test');
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    requests.push({ method: request.method, path: url.pathname, search: url.search, headers: { ...request.headers }, body: Buffer.concat(chunks) });
    if (url.pathname === '/api') {
      response.writeHead(200, { 'content-type': 'text/html; charset=utf-8' }); response.end(pageHtml); return;
    }
    if (url.pathname === '/assets/i18n.js') {
      response.writeHead(200, { 'content-type': 'application/javascript' }); response.end(helperSource); return;
    }
    if (url.pathname === '/assets/transport.js') {
      response.writeHead(200, { 'content-type': 'application/javascript' }); response.end(transportSource); return;
    }
    if (url.pathname === '/assets/api.js') {
      response.writeHead(200, { 'content-type': 'application/javascript' }); response.end(apiSource); return;
    }
    if (url.pathname === '/api/v1/openapi.json') {
      if (failSpec) { response.destroy(); return; }
      jsonResponse(response, spec); return;
    }
    jsonResponse(response, {ok:true});
  });
  await new Promise((done) => server.listen(0, '127.0.0.1', done));
  let browser;
  t.after(async () => {
    if (browser) await browser.close().catch(() => {});
    if (server.listening) {
      server.closeAllConnections?.();
      await new Promise((done) => server.close(done));
    }
  });
  browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(5_000);
  if (initScript) await page.addInitScript(initScript);
  await page.goto(`http://127.0.0.1:${server.address().port}/api?lang=zh-Hans`, { waitUntil: 'domcontentloaded' });
  if (!failSpec) await page.waitForFunction((count) => document.querySelectorAll('details.ep').length === count, Object.values(spec.paths).reduce((n, ops) => n + Object.keys(ops).length, 0));
  return { page, requests };
}


const spec = JSON.parse(await readFile(new URL('../../app/src/main/assets/openapi.json', import.meta.url), 'utf8'));

async function submit(t, path, key, value, choice = {}) {
  const {page, requests} = await rig(t, {spec});
  const form = page.locator('details.ep')
      .filter({has: page.locator('summary .path', {hasText:new RegExp('^' + path + '$')})})
      .filter({has: page.locator('summary .m', {hasText:'POST'})});
  await form.locator('summary').click();
  await form.getByLabel(new RegExp('^' + key + '(?: |$)')).fill(value);
  for (const [name, option] of Object.entries(choice)) await form.getByLabel(new RegExp('^' + name + '(?: |$)')).selectOption(option);
  const [request] = await Promise.all([
    page.waitForRequest(r => new URL(r.url()).pathname === path && r.method() === 'POST'),
    form.locator('button').click()
  ]);
  const params = new URLSearchParams(request.postData());
  assert.equal(params.get(key), value, 'the actual edit must reach the server');
  return Object.fromEntries(params);
}

test('renaming a panel leaves every optional setting the owner did not touch out of the request', async t => {
  assert.deepEqual(await submit(t, '/api/v1/config', 'friendly_name', 'Garden'), {friendly_name:'Garden'});
});

test('control a form without optional enums sends only the edited value', async t => {
  assert.deepEqual(await submit(t, '/api/v1/ui/layout', 'layout', 'compact'), {layout:'compact'});
});

test('a choice the owner makes is sent, and only that one', async t => {
  assert.deepEqual(await submit(t, '/api/v1/config', 'friendly_name', 'Garden', {voice_sensitivity:'low'}),
    {friendly_name:'Garden', voice_sensitivity:'low'});
});

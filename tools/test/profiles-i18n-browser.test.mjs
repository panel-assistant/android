import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { launch } from './language-layout/harness.mjs';
import { profilesBody } from './language-layout/pages/profiles.mjs';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const asset = new URL('../../app/src/main/assets/profiles.js', import.meta.url);
const english = JSON.parse(await readFile(new URL('../../app/src/main/assets/i18n/en.json', import.meta.url), 'utf8')).strings;
const translated = Object.fromEntries(Object.entries(english).map(([key, record]) => [key, record.text]));

async function rig(t, browserName, data, outcome = 'applied') {
  const html = `<!doctype html><html><head><meta charset="utf-8">${i18nBridge({ strings: translated })}</head><body>${profilesBody({t: key => translated[key]})}</body></html>`;
  const server = createServer(async (request, response) => {
    response.setHeader('content-type', request.url.endsWith('.js') ? 'application/javascript' : 'text/html');
    response.end(request.url.endsWith('.js') ? await readFile(asset) : html);
  });
  await new Promise(done => server.listen(0, '127.0.0.1', done));
  const browser = await launch(browserName);
  t.after(async () => { await browser.close(); server.closeAllConnections?.(); await new Promise(done => server.close(done)); });
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.addInitScript(({data, outcome}) => {
    window.profileRequests = [];
    window.PaneldTransport = {request(op, args) { window.profileRequests.push({op, args}); return Promise.resolve({outcome, result:data}); }};
  }, {data, outcome});
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.waitForFunction(() => document.getElementById('profile-status').textContent !== 'Loading profiles…');
  return {page, errors};
}

for (const engine of ['chromium', 'webkit']) {
  test(`Profiles shows current selection and recovery without mutations · ${engine}`, async t => {
    const data = {
      active: {display_name: '<Active panel>', ref:{id:'active.panel', revision:'a'.repeat(64)}},
      selection:{mode:'pinned',ref:{id:'next.panel',revision:'b'.repeat(64)}},
      rollback_ref:{id:'recovery.panel',revision:'c'.repeat(64)},
      activation:{state:'pending',message:'Restart pending <safe>'},
      issues:[{path:'profile.cache',message:'Recovery warning <safe>'}],
    };
    const {page, errors} = await rig(t, engine, data);
    assert.deepEqual(await page.locator('#profile-runtime dd').allTextContents(), [
      '<Active panel> · active.panel · ' + 'a'.repeat(64),
      'next.panel · ' + 'b'.repeat(64),
      'recovery.panel · ' + 'c'.repeat(64),
    ]);
    assert.equal(await page.locator('#profile-status').textContent(), 'Restart pending <safe>');
    assert.equal(await page.locator('#profile-catalog-issues').textContent(), 'profile.cache: Recovery warning <safe>');
    assert.equal(await page.locator('#profile-runtime dd *').count(), 0);
    assert.equal(await page.locator('button,input,textarea,select').count(), 0);
    assert.deepEqual(await page.evaluate(() => window.profileRequests), [{op:'profiles',args:undefined}]);
    assert.deepEqual(errors, []);
  });

  test(`Profiles shows automatic recovery and load failure honestly · ${engine}`, async t => {
    const {page, errors} = await rig(t, engine, {selection:{mode:'auto'},rollback_auto:true,activation:{state:'applying'}});
    assert.deepEqual(await page.locator('#profile-runtime dd').allTextContents(), ['—','Use automatic','Use automatic']);
    assert.equal(await page.locator('#profile-status').textContent(), 'applying');
    await page.route('**/assets/profiles.js', async route => route.fulfill({contentType:'application/javascript',body:await readFile(asset,'utf8')}));
    await page.addInitScript(() => { window.PaneldTransport = {request() { return Promise.resolve({outcome:'unavailable',result:{message:'Panel unavailable'}}); }}; });
    await page.reload();
    await page.waitForFunction(() => document.getElementById('profile-status').textContent.includes('Panel unavailable'));
    assert.equal(await page.locator('#profile-status').textContent(), 'Could not load profiles: Panel unavailable');
    assert.equal(await page.locator('#profile-runtime dd').count(), 0);
    assert.deepEqual(errors, []);
  });
}

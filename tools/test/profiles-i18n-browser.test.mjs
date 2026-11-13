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
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.addInitScript(({data, outcome}) => {
    window.profileRequests = [];
    window.profileReplies = {};
    window.PaneldTransport = {request(op, args) {
      window.profileRequests.push({op, args});
      const replies = window.profileReplies[op];
      return Promise.resolve(replies?.length ? replies.shift() : {outcome, result:data});
    }};
  }, {data, outcome});
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.waitForFunction(() => document.getElementById('profile-status').textContent !== 'Loading profiles…');
  return {page, errors};
}

for (const engine of ['chromium', 'webkit']) {
  test(`Profiles shows current selection and recovery without incidental mutations · ${engine}`, async t => {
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
    assert.equal(await page.locator('input,textarea,select,#profile-new,#profile-edit,#profile-fork,#savebtn').count(), 0);
    assert.equal(await page.locator('button:visible').count(), 3);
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

  test(`Profiles confirms local recovery, handles approval and follows restart · ${engine}`, async t => {
    const recovery = {id:'recovery.panel',revision:'c'.repeat(64)};
    const data = {catalog_revision:43,active:{ref:{id:'active.panel',revision:'a'.repeat(64)}},selection:{mode:'pinned'},rollback_ref:recovery};
    const {page, errors} = await rig(t, engine, data);
    await page.clock.install();
    await page.locator('#profile-auto').click();
    assert.equal(await page.locator('#profile-modal').evaluate(node => node.open), true);
    assert.match(await page.locator('#profile-modal-detail').textContent(), /The panel service will restart/);
    assert.equal(await page.evaluate(() => window.profileRequests.length), 1);
    await page.locator('#profile-modal-cancel').click();
    assert.equal(await page.evaluate(() => window.profileRequests.length), 1);
    await page.evaluate(() => { window.profileReplies['profiles.select'] = [{outcome:'refused',code:202,result:{error:'approval-required',message:'Physical approval required'}}]; });
    await page.locator('#profile-auto').click();
    await page.locator('#profile-modal-confirm').click();
    await page.waitForFunction(() => document.querySelector('#profile-status').textContent === 'Physical approval required');
    assert.deepEqual(await page.evaluate(() => window.profileRequests.at(-1)), {op:'profiles.select',args:{expected_catalog_revision:43,confirm:true,auto:true}});
    assert.equal(await page.evaluate(() => window.profileRequests.some(request => request.op === 'health')), false);
    await page.evaluate(data => {
      window.profileReplies['profiles.select'] = [{outcome:'applied',code:202,result:{restart_required:true}}];
      window.profileReplies.health = [{outcome:'applied',result:{}}];
      window.profileReplies.profiles = [{outcome:'applied',result:{...data,catalog_revision:44,selection:{mode:'auto'},activation:{state:'active'}}}];
    }, data);
    await page.locator('#profile-auto').click();
    await page.locator('#profile-modal-confirm').click();
    await page.waitForFunction(() => document.querySelector('#profile-auto').disabled);
    await page.clock.runFor(1100);
    await page.waitForFunction(() => document.querySelector('#profile-status').textContent === 'Profile is active and healthy.');
    assert.equal(await page.evaluate(() => window.profileRequests.filter(request => request.op === 'health').length), 1);
    await page.evaluate(() => { window.profileReplies['profiles.rollback'] = [{outcome:'not_commandable',code:409,result:{error:'catalog-changed',presentation_code:'catalog-stale',presentation_params:{}}}]; });
    await page.locator('#profile-rollback').click();
    assert.match(await page.locator('#profile-modal-detail').textContent(), /recovery.panel/);
    await page.locator('#profile-modal-confirm').click();
    await page.waitForFunction(() => document.querySelector('#profile-rollback').disabled);
    assert.equal(await page.locator('#profile-status').textContent(), 'Catalogue changed; reload and retry with the current revision.');
    assert.deepEqual(await page.evaluate(() => window.profileRequests.at(-1)), {op:'profiles.rollback',args:{expected_catalog_revision:44,confirm:true,id:recovery.id,revision:recovery.revision}});
    assert.equal(await page.locator('#profile-rollback').isDisabled(), true);
    assert.deepEqual(errors, []);
  });

  test(`Profiles exports exact active source and rolls back to automatic locally · ${engine}`, async t => {
    const active = {id:'local.panel',revision:'f'.repeat(64)};
    const {page, errors} = await rig(t, engine, {catalog_revision:7,active:{ref:active},selection:{mode:'auto'},rollback_auto:true});
    const yaml = '# preserved comment\r\nid: local.panel\r\nname: Büro\r\n';
    await page.evaluate(yaml => { window.profileReplies['profiles.revision'] = [{outcome:'applied',result:yaml}]; }, yaml);
    const downloaded = page.waitForEvent('download');
    await page.locator('#profile-export').click();
    const download = await downloaded;
    const chunks = [];
    for await (const chunk of await download.createReadStream()) chunks.push(chunk);
    assert.equal(Buffer.concat(chunks).toString('utf8'), yaml);
    assert.equal(download.suggestedFilename(), 'local.panel.yaml');
    assert.deepEqual(await page.evaluate(() => window.profileRequests.at(-1)), {op:'profiles.revision',args:active});
    await page.evaluate(() => { window.profileReplies['profiles.rollback'] = [{outcome:'refused',code:202,result:{error:'approval-required'}}]; });
    await page.locator('#profile-rollback').click();
    await page.locator('#profile-modal-confirm').click();
    await page.waitForFunction(() => document.querySelector('#profile-status').textContent.includes('Approve this request'));
    assert.deepEqual(await page.evaluate(() => window.profileRequests.at(-1)), {op:'profiles.rollback',args:{expected_catalog_revision:7,confirm:true,auto:true}});
    assert.equal(await page.locator('#profile-auto').isDisabled(), true);
    assert.deepEqual(errors, []);
  });

}

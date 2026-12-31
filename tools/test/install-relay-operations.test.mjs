// Exercise the real Install page and transport for ordinary operations relayed through Panel Assistant.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const asset = fileURLToPath(new URL('../../app/src/main/assets/install.js', import.meta.url));
const chrome = process.env.CHROME || '/usr/bin/chromium';
const browserTest = existsSync(chrome) ? test : test.skip;

// The sidebar: relays frames from its frame, answers blob.upload with a PUT target and the restore preview at
// once, and holds the real restore until the test answers it, to simulate an in-flight request.
const SIDEBAR = `<!doctype html><html><body><iframe id="frame" src="/panel"></iframe><script>
window.held = null; window.frames_seen = []; window.fetches = [];
var frame = document.getElementById('frame');
function reply(answer) { frame.contentWindow.postMessage({ type: 'panel-assistant-ui', frame: answer }, location.origin); }
window.answerHeld = function (answer) { var id = window.held.command_id; window.held = null; answer.command_id = id; reply(answer); };
window.answerFetch = function (index, answer) { answer.command_id = window.fetches[index].command_id; reply(answer); };
window.addEventListener('message', function (event) {
  var f = event.data && event.data.frame;
  if (event.source !== frame.contentWindow || !f) return;
  if (f.op === 'install.apk.from_url') { window.fetches.push(f); window.held = f; return; }
  if (f.op === 'blob.upload' || f.op === 'restore' || f.op === 'backup') window.frames_seen.push(f.op);
  if (f.op === 'blob.upload') return reply({ command_id: f.command_id, outcome: 'applied', result: { url: location.origin + '/blob/t' } });
  if (f.op === 'restore' && f.args.dry_run) return reply({ command_id: f.command_id, outcome: 'applied', result: { ok: true, dry_run: true, panel_id: 'office', config_keys: 89, companion_files: 0 } });
  if (f.op === 'restore' || f.op === 'backup') { window.held = f; return; }
  reply({ command_id: f.command_id, outcome: 'refused', code: 'unknown_command' });
});
</script></body></html>`;

async function rig(t, engine, action = 'restore') {
  const source = await readFile(asset, 'utf8');
  const server = createServer((request, response) => {
    const path = new URL(request.url, 'http://ha.test').pathname;
    if (path === '/install.js') { response.writeHead(200, { 'content-type': 'application/javascript' }); response.end(source); return; }
    if (path === '/blob/t') { request.resume(); request.on('end', () => { response.writeHead(200); response.end(); }); return; }
    response.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
    if (path === '/panel') {
      response.end(`<!doctype html><html lang="en"><head>${i18nBridge({})}</head><body data-ui-relay data-embedded>` +
        '<input id="apk-url" value="https://example.invalid/app.apk"><button id="apk-fetch" onclick="apkFetchUrl()">Fetch</button><p id="apk-msg"></p><div id="apk-preview"></div>' +
        '<input id="bk-pw" value="secret"><button id="bk-download" onclick="doBackup(this)">Download</button><input type="file" id="rs-file" onchange="restorePick(this)"><input id="rs-pw" value="secret"><div id="rs-preview"></div><p id="bk-msg"></p>' +
        '<script>window.CardColumnAlignment={attach:()=>()=>{}};</script><script src="/install.js"></script></body></html>');
      return;
    }
    response.end(SIDEBAR);
  });
  await new Promise((done) => server.listen(0, '127.0.0.1', done));
  let browser;
  t.after(async () => {
    try { await browser?.close(); }
    finally { server.closeAllConnections?.(); await new Promise((done) => server.close(done)); }
  });
  browser = await (engine === 'WebKit' ? webkit.launch({ headless: true }) : chromium.launch({ executablePath: chrome, headless: true }));
  const sidebar = await browser.newPage();
  sidebar.on('dialog', (dialog) => dialog.accept());
  await sidebar.goto(`http://127.0.0.1:${server.address().port}/`, { waitUntil: 'load' });
  const panel = sidebar.frameLocator('#frame');
  if (action === 'fetch') await panel.locator('#apk-fetch').click();
  else if (action === 'backup') await panel.locator('#bk-download').click();
  else {
    await panel.locator('#rs-file').setInputFiles({ name: 'panel.hpb', mimeType: 'application/octet-stream', buffer: Buffer.from('sealed backup') });
    await panel.locator('#rs-preview button').click();
  }
  await sidebar.waitForFunction(() => window.held !== null);
  return { sidebar, panel };
}

for (const engine of ['Chromium', 'WebKit']) {
  browserTest(`An in-flight sidebar restore shows progress and settles a refusal in ${engine}`, async (t) => {
    const { sidebar, panel } = await rig(t, engine);
    const message = panel.locator('#bk-msg');
    assert.equal(await message.textContent(), 'Restoring…');
    assert.equal(await panel.locator('#rs-preview button').isDisabled(), true);
    await sidebar.evaluate(() => window.answerHeld({ outcome: 'refused', code: 'forbidden' }));
    await message.filter({ hasText: 'could not confirm that the restore started' }).waitFor({ timeout: 5000 });
    assert.equal(await panel.locator('#rs-preview button').isEnabled(), true, 'the restore can be tried again');
    assert.deepEqual(await sidebar.evaluate(() => window.frames_seen), ['blob.upload', 'restore', 'blob.upload', 'restore']);
  });

  browserTest(`An in-flight sidebar backup shows progress and settles a refusal in ${engine}`, async (t) => {
    const { sidebar, panel } = await rig(t, engine, 'backup');
    const message = panel.locator('#bk-msg');
    assert.equal(await message.textContent(), 'Building encrypted backup…');
    assert.equal(await panel.locator('#bk-download').isDisabled(), true);
    await sidebar.evaluate(() => window.answerHeld({ outcome: 'refused', code: 'forbidden', result: { error: 'rest_api_off' } }));
    await message.filter({ hasText: 'switched off on this panel' }).waitFor({ timeout: 5000 });
    assert.equal(await panel.locator('#bk-download').isEnabled(), true, 'the backup can be tried again');
  });
}

const inspectedApk = { outcome: 'applied', result: { ok: true, package: 'io.example.fetched', version: '1.2.3', signer: 'abcd', token: 'preview-token' } };
const fetchResults = [
  ['success', inspectedApk, 'io.example.fetched'],
  ['refusal', { outcome: 'refused', code: 'forbidden', result: { ok: false, error: 'rest_api_off' } }, 'Changes from this page are switched off'],
  ['a lost panel', { outcome: 'failed', code: 'failed' }, 'did not confirm this download'],
  ['download failure', { outcome: 'failed', result: { ok: false, error: 'fetch-failed' } }, 'The panel could not download this link'],
];
for (const engine of ['Chromium', 'WebKit']) {
  for (const [name, answer, finalText] of fetchResults) {
    browserTest(`APK URL fetch settles after ${name} in ${engine}`, async (t) => {
      const { sidebar, panel } = await rig(t, engine, 'fetch');
      const message = panel.locator('#apk-msg');
      assert.equal(await message.textContent(), '');
      assert.equal(await panel.locator('#apk-preview').textContent(), 'Downloading + inspecting…Cancel');
      assert.deepEqual(await sidebar.evaluate(() => window.fetches.map(f => [f.op, f.args.url])),
        [['install.apk.from_url', 'https://example.invalid/app.apk']]);
      await sidebar.evaluate(answer => window.answerFetch(0, answer), answer);
      await panel.locator('#apk-preview').filter({ hasText: finalText }).waitFor({ timeout: 5000 });
      if (name === 'success') {
        assert.equal(await panel.locator('#apk-preview button[data-token="preview-token"]').count(), 2);
      }
      assert.equal(await message.textContent(), '');
    });
  }
  for (const [name, answer] of fetchResults) {
    browserTest(`An older APK URL fetch ${name} preserves the newer pending fetch in ${engine}`, async (t) => {
      const { sidebar, panel } = await rig(t, engine, 'fetch');
      await panel.locator('#apk-url').fill('https://example.invalid/newer.apk');
      await panel.locator('#apk-fetch').click();
      await sidebar.waitForFunction(() => window.fetches.length === 2);
      const before = await panel.locator('#apk-preview').innerHTML();
      assert.match(await panel.locator('#apk-preview').textContent(), /Downloading \+ inspecting/);
      assert.equal(await sidebar.evaluate(() => window.fetches[1].args.url), 'https://example.invalid/newer.apk');
      // Post a second message after the reply as a delivery barrier. Promise reactions from the real
      // transport finish before this next message task, so stale completion has actually been processed.
      await sidebar.evaluate(async answer => {
        const frame = document.getElementById('frame').contentWindow;
        await new Promise(resolve => {
          frame.addEventListener('message', function barrier(event) {
            if (event.data !== 'fetch-settled') return;
            frame.removeEventListener('message', barrier); resolve();
          });
          window.answerFetch(0, answer);
          frame.postMessage('fetch-settled', location.origin);
        });
      }, answer);
      assert.equal(await panel.locator('#apk-preview').innerHTML(), before);
      // The current reply still owns the preview, rather than all replies being ignored.
      await sidebar.evaluate(answer => window.answerFetch(1, answer), inspectedApk);
      await panel.locator('#apk-preview').filter({ hasText: 'io.example.fetched' }).waitFor({ timeout: 5000 });
    });
  }
}

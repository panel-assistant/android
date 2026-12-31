// On-panel /wifi scan and join page behavior in Chromium:
// scans networks, joins with WPA2/WPA3, clears and remasks passwords on submit/scan/SSID edit/unload,
// keeps [hidden] rows visually hidden despite flex styles, warns (never claims success or forgets A)
// when joining B times out while still connected to A, clears "Scanning" on scan failure,
// and hides the form on unsupported Android 11+. The body carries the shell's data-ui-socket, as every page
// the panel serves does, and this server has no such door: the Wi-Fi calls must go straight over HTTP.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';

function wifiPageHtml() {
  return `<!doctype html><html><head><base href="/"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="info.css">${i18nBridge()}
    <style>
      .wifi-wrap{max-width:560px;margin:0 auto}
      .wifi-wrap [hidden]{display:none!important}
      .wifi-row{display:flex;flex-direction:column;gap:6px;margin-bottom:14px}
      .wifi-check{display:flex;align-items:center;gap:8px;margin-bottom:14px}
    </style></head><body data-ui-socket="ui">
    <div class="wifi-wrap"><div class="card">
      <h2>Wi-Fi</h2>
      <p id="wifi-status" class="muted wifi-status" role="status" aria-live="polite">Checking Wi-Fi…</p>
      <div id="wifi-notice" class="notice" hidden></div>
      <form id="wifi-form" autocomplete="off">
        <div class="wifi-row"><label for="wifi-network">Network</label>
          <div class="wifi-inline"><select id="wifi-network"></select><button id="wifi-scan" type="button" class="pbtn">Scan</button></div></div>
        <div id="wifi-manual-wrap" hidden>
          <div class="wifi-row"><label for="wifi-ssid">Network name (SSID)</label><input id="wifi-ssid" type="text" autocomplete="off"></div>
          <div class="wifi-row"><label for="wifi-security">Security</label><select id="wifi-security"></select></div>
          <label id="wifi-hidden-wrap" class="wifi-check" hidden><input id="wifi-hidden" type="checkbox"><span>Hidden network</span></label>
        </div>
        <div id="wifi-pw-wrap" class="wifi-row" hidden>
          <label for="wifi-password">Password</label>
          <div class="wifi-inline"><input id="wifi-password" type="password" autocomplete="off"><button id="wifi-toggle-pw" type="button" class="pbtn">Show</button></div>
        </div>
        <div class="wifi-actions"><button id="wifi-join" type="submit" class="pbtn primary">Join</button></div>
      </form>
    </div></div>
    <script src="assets/configure-wifi.js"></script>
  </body></html>`;
}

async function withServer(handler, fn) {
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const send = (body, type = 'application/json', status = 200) => {
      res.statusCode = status;
      res.setHeader('content-type', type);
      res.end(typeof body === 'string' ? body : JSON.stringify(body));
    };
    if (url.pathname === '/wifi') return send(wifiPageHtml(), 'text/html');
    if (url.pathname === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (url.pathname === '/assets/configure-wifi.js') return send(await readFile(join(root, 'configure-wifi.js'), 'utf8'), 'application/javascript');
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const body = raw ? JSON.parse(raw) : null;
    return handler(req.method, url.pathname + url.search, body, send);
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  try {
    await fn(`http://127.0.0.1:${port}`);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

test('on-panel /wifi scans, joins, protects passwords across scan/SSID edits, respects [hidden], handles timeout while still on A, and handles scan failure + unsupported SDKs', {
  skip: !existsSync(chrome) && 'Chromium binary not found',
}, async () => {
  const browser = await chromium.launch({ executablePath: chrome, args: ['--no-sandbox'] });
  try {
    // 1. Scan A -> B remasks/clears shown password, manual SSID edit remasks/clears password,
    //    open network hides password row visually, wrong password forgets, right password joins.
    const secretA = 'SecretForNetA!11';
    const secretB = 'SecretForNetB!22';
    const wrongSecret = 'WrongPanelPass!99';
    const consoleLogs = [];
    const joins = [];
    const forgots = [];
    let scanCount = 0;
    let statusState = {
      supported: true, sdk: 28, securities: ['open', 'wpa2'], hidden_supported: true,
      wifi_enabled: true, connected: false, connected_ssid: null, connected_net_id: null,
      supplicant_state: 'DISCONNECTED', wrong_password: false,
    };

    await withServer((method, path, body, send) => {
      if (method === 'GET' && path.startsWith('/api/v1/wifi/status')) return send(statusState);
      if (method === 'POST' && path === '/api/v1/wifi/scan') {
        scanCount++;
        if (scanCount === 1) {
          return send({
            ok: true, scan_restricted: false,
            networks: [
              { ssid: 'Net_A', rssi: -52, security: 'wpa2' },
              { ssid: 'OpenGuest', rssi: -68, security: 'open' },
            ],
          });
        }
        if (scanCount === 2) {
          return send({
            ok: true, scan_restricted: false,
            networks: [{ ssid: 'Net_B', rssi: -50, security: 'wpa2' }],
          });
        }
        return send({ error: 'scan_failed' }, 'application/json', 502);
      }
      if (method === 'POST' && path === '/api/v1/wifi/join') {
        joins.push(body);
        if (body.password === wrongSecret) {
          statusState = { ...statusState, connected: false, supplicant_state: 'DISCONNECTED', wrong_password: true };
          return send({ ok: true, status: 'initiated', mode: 'legacy', net_id: 5, added: true });
        }
        statusState = { ...statusState, connected: true, connected_ssid: body.ssid, connected_net_id: 6, supplicant_state: 'COMPLETED', wrong_password: false };
        return send({ ok: true, status: 'initiated', mode: 'legacy', net_id: 6, added: true });
      }
      if (method === 'POST' && path === '/api/v1/wifi/forget') {
        forgots.push(body);
        return send({ ok: true, removed: true });
      }
      return send({ error: 'not_found' }, 'application/json', 404);
    }, async (baseUrl) => {
      const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
      page.on('console', (msg) => consoleLogs.push(msg.text()));
      await page.goto(`${baseUrl}/wifi`);
      await page.waitForFunction(() => document.querySelectorAll('#wifi-network option').length === 3);

      // Empty notice is visually hidden (flex/base CSS does not override [hidden]).
      assert.equal(await page.evaluate(() => getComputedStyle(document.getElementById('wifi-notice')).display), 'none');

      // Selecting open network hides #wifi-pw-wrap visually.
      await page.selectOption('#wifi-network', 'net:1');
      assert.equal(await page.evaluate(() => getComputedStyle(document.getElementById('wifi-pw-wrap')).display), 'none');
      await page.selectOption('#wifi-network', 'net:0');

      // Shown password for Net_A must be cleared AND remasked when Scan switches to Net_B.
      await page.fill('#wifi-password', secretA);
      await page.click('#wifi-toggle-pw');
      assert.equal(await page.evaluate(() => document.getElementById('wifi-password').type), 'text');
      await page.click('#wifi-scan');
      await page.waitForFunction(() => (document.querySelector('#wifi-network option')?.textContent || '').includes('Net_B'));
      assert.equal(await page.inputValue('#wifi-password'), '', 'Scan A->B must clear password');
      assert.equal(await page.evaluate(() => document.getElementById('wifi-password').type), 'password', 'Scan A->B must remask password');

      // Manual SSID edit must also clear AND remask a shown password.
      await page.selectOption('#wifi-network', '__other__');
      await page.fill('#wifi-ssid', 'ManualA');
      await page.fill('#wifi-password', secretA);
      await page.click('#wifi-toggle-pw');
      await page.fill('#wifi-ssid', 'ManualB');
      assert.equal(await page.inputValue('#wifi-password'), '', 'SSID edit must clear password');
      assert.equal(await page.evaluate(() => document.getElementById('wifi-password').type), 'password', 'SSID edit must remask password');

      // Back to Net_B: submit wrong password -> cleared, /forget called, wrong-password notice shown.
      await page.selectOption('#wifi-network', 'net:0');
      await page.fill('#wifi-password', wrongSecret);
      await page.click('#wifi-join');
      await page.waitForFunction(() => !document.getElementById('wifi-notice').hidden);
      assert.equal(await page.inputValue('#wifi-password'), '');
      assert.deepEqual(forgots, [{ net_id: 5 }]);
      assert.match(await page.textContent('#wifi-notice'), /Incorrect Wi-Fi password/);

      // Submit right password -> cleared, connected notice shown, zero storage/logs.
      await page.fill('#wifi-password', secretB);
      await page.click('#wifi-join');
      await page.waitForFunction(() => (document.getElementById('wifi-notice').textContent || '').includes('Net_B'));
      assert.equal(await page.inputValue('#wifi-password'), '');
      assert.equal(await page.evaluate(() => localStorage.length + sessionStorage.length), 0);
      assert.equal(consoleLogs.some((line) => line.includes(secretA) || line.includes(secretB) || line.includes(wrongSecret)), false);

      // Scan failure (3rd scan) must NOT leave #wifi-status stuck on "Scanning for Wi-Fi networks…".
      await page.click('#wifi-scan');
      await page.waitForFunction(() => (document.getElementById('wifi-notice').textContent || '').includes('Could not scan'));
      const statusAfterFail = await page.textContent('#wifi-status');
      assert.doesNotMatch(statusAfterFail, /Scanning/);
      assert.match(statusAfterFail, /Connected to Net_B/);
      await page.close();
    });

    // 2. Timeout while still connected to an older network (even with the SAME SSID 'Home'
    //    but a different net_id=1 while joining net_id=7) must warn (NOT claim success)
    //    and preserve the live connection without calling /forget.
    const timeoutForgots = [];
    await withServer((method, path, body, send) => {
      if (method === 'GET' && path.startsWith('/api/v1/wifi/status')) {
        return send({
          supported: true, sdk: 28, securities: ['open', 'wpa2'], hidden_supported: true,
          wifi_enabled: true, connected: true, connected_ssid: 'Home', connected_net_id: 1,
          supplicant_state: 'COMPLETED', wrong_password: false,
        });
      }
      if (method === 'POST' && path === '/api/v1/wifi/scan') {
        return send({ ok: true, scan_restricted: false, networks: [{ ssid: 'Home', rssi: -55, security: 'wpa2' }] });
      }
      if (method === 'POST' && path === '/api/v1/wifi/join') {
        return send({ ok: true, status: 'initiated', mode: 'legacy', net_id: 7, added: true });
      }
      if (method === 'POST' && path === '/api/v1/wifi/forget') {
        timeoutForgots.push(body);
        return send({ ok: true, removed: true });
      }
      return send({ error: 'not_found' }, 'application/json', 404);
    }, async (baseUrl) => {
      const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
      await page.addInitScript(() => {
        let now = 1_000_000;
        Date.now = () => { now += 31_000; return now; };
      });
      await page.goto(`${baseUrl}/wifi`);
      await page.waitForFunction(() => document.querySelectorAll('#wifi-network option').length === 2);
      await page.fill('#wifi-password', 'SomePassword123');
      await page.click('#wifi-join');
      await page.waitForFunction(() => !document.getElementById('wifi-notice').hidden);
      const noticeText = await page.textContent('#wifi-notice');
      assert.match(noticeText, /Timed out/, 'Old same-SSID net_id=1 must warn on timeout, not claim success for net_id=7');
      assert.doesNotMatch(noticeText, /joined Home/);
      assert.deepEqual(timeoutForgots, [], 'Must preserve live connection without calling /forget');
      await page.close();
    });

    // A refused legacy update and a pending Android 10 suggestion need different owner actions.
    for (const mode of ['saved', 'saved-open', 'suggestion', 'suggestion-removed', 'suggestion-retained']) {
      const suggestion = mode.startsWith('suggestion');
      const disconnected = mode === 'suggestion-removed' || mode === 'suggestion-retained';
      const security = mode === 'saved-open' ? 'open' : 'wpa2';
      const forgotten = [];
      await withServer((method, path, body, send) => {
        if (path.startsWith('/api/v1/wifi/status')) return send({
          supported: true, sdk: suggestion ? 29 : 28, securities: ['open', 'wpa2'], wifi_enabled: true,
          connected: !disconnected, connected_ssid: disconnected ? null : 'Old', connected_net_id: disconnected ? null : 1,
          supplicant_state: disconnected ? 'DISCONNECTED' : 'COMPLETED',
        });
        if (path.endsWith('/scan')) return send({ ok: true, networks: [{ ssid: 'Home', security, rssi: -55 }] });
        if (path.endsWith('/join')) return suggestion
          ? send({ ok: true, mode: 'suggestion', added: true })
          : send({ ok: false, error: 'saved_in_android' }, 'application/json', 502);
        if (path.endsWith('/forget')) {
          forgotten.push(body);
          return mode === 'suggestion-removed'
            ? send({ ok: true, removed: true })
            : send({ error: 'forget_failed' }, 'application/json', 502);
        }
        return send({}, 'application/json', 404);
      }, async (url) => {
        const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
        await page.addInitScript(() => {
          let now = 0;
          Date.now = () => (now += 31_000);
        });
        await page.goto(url + '/wifi');
        await page.waitForFunction(() => document.querySelectorAll('#wifi-network option').length === 2);
        if (security === 'wpa2') await page.fill('#wifi-password', secretA);
        await page.click('#wifi-join');
        await page.waitForFunction(() => !document.querySelector('#wifi-join').disabled && !document.querySelector('#wifi-notice').hidden);
        const notice = await page.textContent('#wifi-notice');
        if (mode === 'suggestion-removed') {
          assert.match(notice, /Timed out/);
          assert.doesNotMatch(notice, /notification/);
        } else if (suggestion) {
          assert.match(notice, /Wi-Fi settings/);
          assert.match(notice, /notification/);
          assert.match(notice, /current network/);
        } else {
          assert.match(notice, /saved in Android/);
          assert.match(notice, /Wi-Fi settings/);
          assert.equal(notice.includes('password changed'), security === 'wpa2');
        }
        assert.equal(await page.inputValue('#wifi-password'), '');
        assert.deepEqual(forgotten, disconnected ? [{}] : []);
        await page.close();
      });
    }

    // 3. Android 11+ unsupported SDK hides the form visually and shows guidance.
    await withServer((method, path, _body, send) => {
      if (method === 'GET' && path.startsWith('/api/v1/wifi/status')) {
        return send({ supported: false, sdk: 34, securities: [], hidden_supported: false, wifi_enabled: true, connected: true, connected_ssid: 'Home', connected_net_id: 1, supplicant_state: 'COMPLETED', wrong_password: false });
      }
      return send({ error: 'unsupported' }, 'application/json', 501);
    }, async (baseUrl) => {
      const page = await browser.newPage({ viewport: { width: 480, height: 480 } });
      await page.goto(`${baseUrl}/wifi`);
      await page.waitForFunction(() => !document.getElementById('wifi-notice').hidden);
      assert.equal(await page.evaluate(() => getComputedStyle(document.getElementById('wifi-form')).display), 'none');
      assert.match(await page.textContent('#wifi-notice'), /Android's own Wi-Fi settings/);
      await page.close();
    });
  } finally {
    await browser.close();
  }
});

// The Dashboard's Screenshot card shows the panel's screen, or says in one sentence why it does not. The pages and
// the hydration answer are the ones the real server draws. Run PicklesPageFixtureTest first: it writes them
// (app/build/test-fixtures).
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { freshScreenshot, initialScreenshot } from './fixtures/screenshot-images.mjs';
import { attachUiSocket, loopbackAnswer } from './fixtures/ui-socket.mjs';

const assets = new URL('../../app/src/main/assets/', import.meta.url);
const rendered = (name) => readFile(new URL(`../../app/build/test-fixtures/screen-picture/${name}`, import.meta.url), 'utf8');
const types = { css: 'text/css', svg: 'image/svg+xml', js: 'application/javascript', json: 'application/json' };
const lastId = 'e'.repeat(64);
const png = (body) => ({ status: 200, type: 'image/png', body });
const refused = (body) => ({ status: 503, type: 'text/plain; charset=UTF-8', body });
const screenOff = () => refused('screenshot-screen-off\n');
const captureFailed = () => refused('screenshot-unavailable\n');
const viewOnly = () => ({ status: 403, type: 'application/json', body: '{"error":"rest_api_off"}' });
const unanswered = () => null;
const handOverFailed = () => ({ status: 500, type: 'text/plain', body: '' });

const SAYS = {
  cannot: 'This panel cannot take pictures of its screen.',
  off: "The panel's screen is off, so it cannot send a new picture.",
  failed: 'The panel could not take a picture of its screen.',
  lost: "The panel's picture did not reach this browser.",
  waiting: 'The panel has not sent a new picture yet.',
  viewOnly: "To see the panel's screen, open the panel from Panel Assistant in Home Assistant.",
};

/** A panel serving the page [state]; [picture] answers a live capture, [last] says it has an earlier picture, and
 * [started] says it answers yet: an app or Home Assistant that has just started does not. [facts] holds back the
 * hydration answer until it resolves.
 * With [sidebar], the page runs framed as in Panel Assistant, and [collect] answers the browser's fetch of the picture. */
async function panel(t, { state, picture, last = false, sidebar = false, collect, started = () => true, facts }) {
  const hydration = JSON.parse(await rendered(`${state.split('-')[0]}-warm-info.json`));
  if (last) hydration.shotCached = `api/v1/screenshot.png?cached=${lastId}`;
  const shot = (cached) => (cached ? png(initialScreenshot) : picture ? picture() : captureFailed());
  const server = createServer(async (request, response) => {
    const { pathname, searchParams } = new URL(request.url, 'http://panel.test');
    const send = (body, type, status = 200) => { response.writeHead(status, { 'content-type': type }); response.end(body); };
    if (pathname === '/' && sidebar) return send(`<!doctype html><body style="margin:0"><iframe id="frame" src="/page" style="border:0;width:100vw;height:100vh"></iframe><script>
      const frame=document.getElementById('frame');
      addEventListener('message',async event=>{
        if(event.source!==frame.contentWindow||event.data?.type!=='panel-assistant-ui'||!event.data.frame)return;
        const reply=await fetch('/peer',{method:'POST',body:JSON.stringify(event.data.frame)}).then(r=>r.json());
        if(reply)frame.contentWindow.postMessage({type:'panel-assistant-ui',frame:reply},'*');
      });</script></body>`, 'text/html');
    if (pathname === '/' || pathname === '/page') {
      // A stale page is the warm one that also asks for the panel's newer facts.
      const html = (await rendered(`${state.replace('stale', 'warm')}.html`)).replace(/data-hydrate="0"/, (as) => (state.endsWith('stale') ? 'data-hydrate="1"' : as));
      return send(sidebar ? html.replace('<body', '<body data-embedded data-ui-relay').replace(/ data-ui-socket="[^"]*"/, '') : html, 'text/html');
    }
    if (pathname === '/peer') {
      let body = ''; for await (const chunk of request) body += chunk;
      const message = JSON.parse(body), answer = (rest) => send(JSON.stringify({ command_id: message.command_id, ...rest }), types.json);
      if (!started()) return answer({ outcome: 'failed', code: 'failed' });
      if (message.op === 'info') return answer({ outcome: 'applied', result: hydration });
      if (message.op !== 'screenshot') return answer({ outcome: 'failed', code: 'failed' });
      const reply = await shot(message.args.cached);
      if (!reply) return answer({ outcome: 'failed', code: 'failed' });
      return reply.status === 200
        ? answer({ outcome: 'applied', result: { blob: { url: message.args.cached ? 'blob/last' : 'blob/live', type: 'image/png' } } })
        : answer({ outcome: 'failed', code: reply.status === 503 ? 'hardware_unavailable' : 'failed', status: reply.status, result: reply.body || undefined });
    }
    if (pathname === '/blob/last') return send(initialScreenshot, 'image/png');
    if (pathname === '/blob/live') { const { status, type, body } = collect(); return send(body, type, status); }
    if (pathname === '/api/v1/info') await facts?.();
    if (pathname === '/api/v1/info') return send(JSON.stringify(hydration), types.json);
    if (pathname === '/api/v1/screenshot.png') {
      const reply = await shot(searchParams.get('cached'));
      return send(reply.body, reply.type, reply.status);
    }
    if (pathname.startsWith('/api/')) return send(JSON.stringify({ apps: [], items: [], present: false, hist: { cpu: [], ram: [], gpu: [] } }), types.json);
    try {
      const name = pathname.replace(/^\/(assets\/)?/, '');
      send(await readFile(new URL(name, assets)), types[name.split('.').pop()] || 'application/octet-stream');
    } catch { send('', 'text/plain', 404); }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  if (!sidebar) await attachUiSocket(server, loopbackAnswer(server), { record: null });
  t.after(() => { server.closeAllConnections(); return new Promise((resolve) => server.close(resolve)); });
  return `http://127.0.0.1:${server.address().port}`;
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: process.env.CHROME || '/usr/bin/chromium', args: ['--no-sandbox'] }, available: existsSync(process.env.CHROME || '/usr/bin/chromium') },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
const viewports = [{ name: 'laptop', width: 1440, height: 900 }, { name: 'phone', width: 390, height: 844 }];

/** What a person sees of the card: its words, whether a picture is drawn, and whether it still pretends to load. */
const seen = (root) => root.evaluate(() => {
  const card = document.getElementById('shotcard'); if (!card) return { card: false };
  const drawn = (node) => !!node && node.checkVisibility({ opacityProperty: true }) && node.getBoundingClientRect().height > 0;
  const shot = card.querySelector('.shot'), image = shot?.querySelector('img'), note = card.querySelector('[role="status"]');
  return { card: drawn(card), says: drawn(note) ? note.textContent.trim() : '', picture: drawn(image) && image.naturalWidth > 0,
    loading: drawn(shot) && getComputedStyle(shot, '::after').display !== 'none' };
});

/** Wait up to [ms] for the card to read as [expected]; the last thing seen is the failure message. */
async function reads(root, expected, ms = 4_000) {
  const end = Date.now() + ms;
  let now;
  do {
    now = await seen(root);
    if (Object.entries(expected).every(([key, value]) => now[key] === value)) return;
    await new Promise((resolve) => setTimeout(resolve, 50));
  } while (Date.now() < end);
  assert.deepEqual(now, { ...now, ...expected });
}

for (const engine of engines) for (const viewport of viewports) {
  const browserTest = (name, body) => (engine.available ? test : test.skip)(`${engine.name}, ${viewport.name}: ${name}`, body);
  async function open(t, options) {
    const url = await panel(t, options);
    const browser = await engine.type.launch(engine.launch);
    t.after(() => browser.close());
    const page = await browser.newPage({ viewport });
    await page.goto(url);
    if (!options.sidebar) return page;
    return page.frames().find((frame) => frame.url().endsWith('/page')) ?? page.waitForEvent('frameattached');
  }

  for (const state of ['unable-warm', 'unable-cold']) browserTest(`a panel that cannot take pictures says so (${state})`, async (t) => {
    await reads(await open(t, { state }), { card: true, says: SAYS.cannot, picture: false, loading: false });
  });

  browserTest('a panel whose screen is off says so, with its last picture if it has one', async (t) => {
    await reads(await open(t, { state: 'able-cold', picture: screenOff }), { card: true, says: SAYS.off, picture: false, loading: false });
    await reads(await open(t, { state: 'able-cold', picture: screenOff, last: true }), { card: true, says: SAYS.off, picture: true, loading: false });
  });

  browserTest('a capture that fails is said, and the picture that follows takes the words away', async (t) => {
    let answer = captureFailed;
    const page = await open(t, { state: 'able-warm', picture: () => answer() });
    await reads(page, { card: true, says: SAYS.failed, picture: false, loading: false });
    answer = async () => png(await freshScreenshot);
    await page.locator('#shotcard .card-title-action').click();
    await reads(page, { card: true, says: '', picture: true, loading: false });
  });

  browserTest('a picture this browser cannot read is said', async (t) => {
    await reads(await open(t, { state: 'able-warm', picture: () => png('not a picture') }), { card: true, says: SAYS.lost, picture: false, loading: false });
  });

  browserTest('in the sidebar, a picture that cannot be collected is said', async (t) => {
    await reads(await open(t, { state: 'able-cold', sidebar: true, picture: () => png(''), collect: () => ({ status: 404, type: 'text/plain', body: '' }) }),
      { card: true, says: SAYS.lost, picture: false, loading: false });
  });

  browserTest('in the sidebar, a request the panel never answered is not called a failed capture', async (t) => {
    await reads(await open(t, { state: 'able-cold', sidebar: true, picture: unanswered }), { card: true, says: SAYS.lost, picture: false, loading: false });
  });

  browserTest('in the sidebar, a picture the panel took but could not hand over is not called a failed capture', async (t) => {
    await reads(await open(t, { state: 'able-cold', sidebar: true, picture: handOverFailed }), { card: true, says: SAYS.lost, picture: false, loading: false });
  });

  browserTest("a reason stays when the panel's facts arrive after it, and the picture is not asked for twice", async (t) => {
    let asked = 0, facts;
    const arrived = new Promise((resolve) => { facts = resolve; });
    const page = await open(t, { state: 'able-stale', picture: () => { asked += 1; return captureFailed(); }, facts: () => arrived });
    await reads(page, { card: true, says: SAYS.failed, picture: false, loading: false });
    facts();
    const end = Date.now() + 1_500;
    while (Date.now() < end) {
      const now = await seen(page);
      assert.deepEqual([now.says, now.loading], [SAYS.failed, false]);
      await new Promise((resolve) => setTimeout(resolve, 20));
    }
    assert.equal(asked, 1);
  });

  browserTest('a page that may only view the panel says in one sentence where its screen can be seen', async (t) => {
    await reads(await open(t, { state: 'able-warm', picture: viewOnly }), { card: true, says: SAYS.viewOnly, picture: false, loading: false });
  });

  for (const late of [4_000, 5_600]) browserTest(`the panel's facts arriving after ${late} ms do not start the wait for words again`, async (t) => {
    const opened = Date.now();
    const page = await open(t, { state: 'able-cold', picture: () => new Promise(() => {}),
      facts: () => new Promise((resolve) => setTimeout(resolve, late)) });
    await reads(page, { card: true, says: SAYS.waiting, picture: false, loading: false }, opened + 7_000 - Date.now());
    while (Date.now() < opened + 8_000) {
      assert.equal((await seen(page)).says, SAYS.waiting);
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
  });

  browserTest('in the sidebar, a panel whose screen is off says so with its last picture', async (t) => {
    await reads(await open(t, { state: 'able-cold', sidebar: true, last: true, picture: screenOff }), { card: true, says: SAYS.off, picture: true, loading: false });
  });

  browserTest('a slow panel gets words within a few seconds and its picture when it comes', async (t) => {
    let arrive; const slow = new Promise((resolve) => { arrive = resolve; });
    const page = await open(t, { state: 'able-warm', picture: () => slow });
    await reads(page, { card: true, says: SAYS.waiting, picture: false, loading: false }, 7_000);
    arrive(png(await freshScreenshot));
    await reads(page, { card: true, says: '', picture: true, loading: false });
  });

  browserTest('in the sidebar, a panel that does not answer yet gets words, then its picture once it does', async (t) => {
    let started = false;
    const fresh = await freshScreenshot;
    const page = await open(t, { state: 'able-cold', sidebar: true, started: () => started, picture: () => png(fresh), collect: () => png(fresh) });
    await reads(page, { card: true, says: SAYS.waiting, picture: false, loading: false }, 7_000);
    started = true;
    await reads(page, { card: true, says: '', picture: true, loading: false }, 6_000);
  });

  browserTest('the picture is in view when the page opens, directly under Controls', async (t) => {
    const page = await open(t, { state: 'able-warm', picture: async () => png(await freshScreenshot) });
    await reads(page, { card: true, says: '', picture: true, loading: false });
    const place = await page.evaluate(() => {
      const keys = [...document.querySelectorAll('#dashboard-cards .card')].map((card) => card.dataset.layoutKey);
      const box = document.querySelector('#shotcard .shot').getBoundingClientRect();
      return { keys: keys.slice(0, 2), visible: (Math.min(box.bottom, innerHeight) - box.top) / box.height, scrolled: scrollY };
    });
    assert.deepEqual(place.keys, ['controls', 'screenshot']);
    assert.equal(place.scrolled, 0);
    assert.ok(place.visible >= 0.5, `at least half of the picture is in view: ${JSON.stringify(place)}`);
  });
}

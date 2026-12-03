// Keep wake clips on the panel's own Configure page: a menu of end times, the status lines at the top of the
// Voice card while clips are kept (and why saving is paused), the queue on this panel and no clip list.
import assert from 'node:assert/strict';
import { chromium } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';
import { browserTest, chrome, json, startHarness as startHarnessWith } from './fixtures/browser-harness.mjs';

function fixture() {
  const stored = `<script>try{localStorage.setItem('ha-paneld.configure.view.v1',${JSON.stringify(JSON.stringify({ advanced: true }))})}catch(e){}</script>`;
  return () => `<!doctype html><html><head><meta charset="utf-8"><link rel="stylesheet" href="/info.css">${i18nBridge({ locale: 'en', strings: {} })}</head><body>
    <button id="tab-basic"></button><button id="tab-adv"></button>
    <p id="cfg-msg"></p><p id="cfg-status"></p><div id="cfg-groups"></div>
    <div id="proximity-learning-mount"></div><div id="savebar" hidden><button id="savebtn"></button></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${stored}<script src="/configure-state.js"></script><script src="/configure-view.js"></script><script src="/configure-help.js"></script><script src="/configure-controls.js"></script><script src="/configure-brightness.js"></script><script src="/configure-auto-sleep.js"></script><script src="/configure-cards.js"></script><script src="/configure-render.js"></script><script src="/configure.js"></script><script src="/proximity-learning.js"></script>
  </body></html>`;
}

const SCHEMA = [
  { key: 'voice_enabled', type: 'BOOL', group: 'Voice', tier: 'BASIC', available: true, label: 'Voice assistant', summary: 'Listen.' },
  { key: 'voice_wake_clips_until', type: 'LONG', group: 'Voice', tier: 'ADVANCED', available: true, picker: 'voice_wake_clips',
    label: 'Keep wake clips', summary: 'Saves the 3 seconds before each wake in Home Assistant, to hear what set it off.' },
];

async function body(request) {
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

async function open(t, { until, clips }) {
  const posts = [];
  const relayed = [];
  const harness = await startHarnessWith(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(SCHEMA);
    if (path === '/api/v1/config') {
      if (request.method === 'POST') {
        const text = await body(request);
        posts.push(text.trim().startsWith('{') ? JSON.parse(text) : Object.fromEntries(new URLSearchParams(text)));
        return json({});
      }
      return json({ settings: { voice_enabled: 'true', voice_wake_clips_until: String(until) }, ha_expose: {}, ha_auth: {} });
    }
    if (path === '/api/v1/voice/microphone') return json({ presence: 'proven', check: 'not_run', detail: null, muted: false, wake_clips: clips });
    if (path.startsWith('/api/v1/voice/wake_clips')) { relayed.push(path); return json({ error: 'unknown' }, 404); }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
    if (path === '/health') return { body: 'ok cfg=test' };
  }, fixture());
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 1280, height: 900 } });
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('#cfg-voice_wake_clips_until').waitFor();
  return { page, posts, relayed };
}

const voice = (page) => page.locator('[data-config-group="Voice"]');
const options = (page) => page.locator('#cfg-voice_wake_clips_until select option').allTextContents();

browserTest('while off the menu offers the three windows and the card says nothing', async (t) => {
  const { page, posts } = await open(t, { until: 0, clips: { available: true, until: 0, collecting: false, queued: 0, max: 25, paused: null, last_handover: null } });
  assert.deepEqual(await options(page), ['Off', 'For 1 hour', 'For 1 day', 'For 7 days']);
  assert.equal(await voice(page).getByText(/Keeping the sound/).count(), 0);
  const before = Date.now();
  await page.locator('#cfg-voice_wake_clips_until select').selectOption('1d');
  await page.waitForFunction(() => true);
  const until = await (async () => {
    for (let i = 0; i < 30 && !posts.length; i++) await page.waitForTimeout(100);
    return Number(posts.at(-1)?.voice_wake_clips_until);
  })();
  assert.ok(until >= before + 86_400_000 && until <= Date.now() + 86_400_000, `one day from now, got ${until}`);
});

browserTest('while on the card says until when, why saving is paused, and leaves the clips to Panel Assistant', async (t) => {
  const until = Date.now() + 3_600_000;
  const { page, posts, relayed } = await open(t, { until, clips: { available: true, until, collecting: false, queued: 25, max: 25, paused: 'queue_full', last_handover: null } });
  assert.deepEqual(await options(page), ['On', 'Stop now', 'For 1 hour from now', 'For 1 day from now', 'For 7 days from now']);
  await voice(page).getByText(/Keeping the sound of each wake until/).waitFor();
  await voice(page).getByText('25 clips are waiting on this panel, the most it holds, so saving is paused until Home Assistant collects them.').waitFor();
  await page.locator('#cfg-voice_wake_clips_until').getByText(/^On until /).waitFor();
  await voice(page).getByText(/25 waiting on this panel\. Play, download or delete clips on this panel's Configure page in Panel Assistant\./).waitFor();
  assert.equal(await voice(page).getByRole('button', { name: 'Play' }).count(), 0, 'the panel plays no household audio');
  assert.deepEqual(relayed, [], 'the panel never asks for clips');
  await voice(page).getByRole('button', { name: 'Stop', exact: true }).click();
  for (let i = 0; i < 30 && !posts.length; i++) await page.waitForTimeout(100);
  assert.equal(posts.at(-1)?.voice_wake_clips_until, '0');
});

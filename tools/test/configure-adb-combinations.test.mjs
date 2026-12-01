// Every combination the Configure page can show for the Network ADB and Keep ADB off rows, rendered by the
// real Configure scripts from the projection the panel sends (ConfigValueProjection.applyStateJson) and the
// two settings' real English label, summary and help from the source catalogue. Each case states what the
// owner reads: which rows show, whether each switch is on and can be pressed, and the one state note under
// it. Set ADB_MATRIX_OUT to a directory to also save one screenshot of the two rows per case.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { mkdirSync, readFileSync, existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { i18nBridge } from './fixtures/i18n-bridge.mjs';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';
const out = process.env.ADB_MATRIX_OUT;
const SCRIPTS = ['configure-state.js', 'configure-view.js', 'configure-help.js', 'configure-controls.js', 'configure-brightness.js',
  'configure-auto-sleep.js', 'configure-cards.js', 'configure-render.js', 'configure.js'];
const en = JSON.parse(readFileSync(join(root, 'i18n', 'en.json'), 'utf8')).strings;
const text = (key) => en[key].text;

function field(key, available) {
  return { key, group: 'System', type: 'BOOL', tier: 'ADVANCED', available, label: text(`settings.${key}.label`),
    summary: text(`settings.${key}.summary`), help: text(`settings.${key}.help`) };
}

const NOTE = {
  keptOff: text('configure.network_adb.kept_off'),
  networkHardened: text('configure.network_adb.hardened'),
  networkHardenedOpen: text('configure.network_adb.hardened_open'),
  external: text('configure.network_adb.external'),
  externalClosing: text('configure.network_adb.external_closing'),
  waiting: text('configure.adb_keep_off.waiting'),
  keepHardened: text('configure.adb_keep_off.hardened'),
};
const ALL_NOTES = Object.values(NOTE);

const WIRE = JSON.parse(readFileSync(join(process.cwd(), 'fixtures', 'adb-transition-wire.json'), 'utf8')).states;
function wireCase(id, network, keep) {
  const w = WIRE[id];
  return { id: `wire-${id}`, says: w.says, network, keep, projection: {
    settings: w.settings, applyPending: w.apply_pending, managed: w.network_adb_managed, external: w.network_adb_external,
    ownerSwitch: w.network_adb_owner_switch, hardened: w.hardened_mode } };
}

// on: the switch reads on; locked: it cannot be pressed here; note: the one state note under it (null: none).
const CASES = [
  { id: 'both-off', says: 'nothing open, nothing chosen',
    projection: {}, network: { on: false, locked: false, note: null }, keep: { on: false, locked: false, note: null } },
  { id: 'network-on', says: 'the reported case: Network ADB open, the optional lock-down not chosen',
    projection: { settings: { network_adb: true } },
    network: { on: true, locked: false, note: null }, keep: { on: false, locked: false, note: null } },
  { id: 'keep-off-waiting', says: 'Keep ADB off chosen, the panel has not connected yet',
    projection: { settings: { adb_keep_off: true } },
    network: { on: false, locked: false, note: null }, keep: { on: true, locked: false, note: NOTE.waiting } },
  { id: 'keep-off-holding', says: 'Keep ADB off chosen and holding ADB closed',
    projection: { settings: { adb_keep_off: true }, managed: true, ownerSwitch: 'available' },
    network: { on: false, locked: false, note: NOTE.keptOff }, keep: { on: true, locked: false, note: null } },
  { id: 'firmware-open', says: 'something other than Panel Assistant opened ADB, nothing chosen',
    projection: { external: true },
    network: { on: false, locked: false, note: NOTE.external }, keep: { on: false, locked: false, note: null } },
  { id: 'firmware-open-keep-off-waiting', says: 'the panel\'s system opened ADB, Keep ADB off will close it on connect',
    projection: { external: true, settings: { adb_keep_off: true } },
    network: { on: false, locked: false, note: NOTE.externalClosing }, keep: { on: true, locked: false, note: NOTE.waiting } },
  { id: 'old-lease', says: 'a lease an earlier version left, Keep ADB off not chosen',
    projection: { managed: true, ownerSwitch: 'available' },
    network: { on: false, locked: false, note: null }, keep: { on: false, locked: false, note: null } },
  { id: 'network-on-pending', says: 'Network ADB saved on, not applied yet',
    projection: { settings: { network_adb: true }, applyPending: { network_adb: 'true' } },
    network: { on: true, locked: false, note: null, pending: true }, keep: { on: false, locked: false, note: null } },
  { id: 'queued-on-firmware-open', says: 'a Network ADB ON still queued while the panel\'s system has ADB open: the observed state wins, one state line',
    projection: { external: true, applyPending: { network_adb: 'true' } },
    network: { on: true, locked: false, note: NOTE.external }, keep: { on: false, locked: false, note: null } },
  { id: 'queued-keep-off-on', says: 'a Keep ADB off ON still queued: one state line, not a waiting note and a pending line',
    projection: { applyPending: { adb_keep_off: 'true' } },
    network: { on: false, locked: false, note: null }, keep: { on: true, locked: false, note: NOTE.waiting } },
  { id: 'hardened-queued-on-firmware-open', says: 'Hardened mode, a Network ADB ON still queued, the panel\'s system has ADB open',
    projection: { hardened: true, external: true, applyPending: { network_adb: 'true' } },
    network: { on: false, locked: true, note: NOTE.networkHardenedOpen }, keep: { on: true, locked: true, note: null } },
  { id: 'both-on-restore', says: 'a restore or import carried both on; Keep ADB off wins when the panel connects',
    projection: { settings: { network_adb: true, adb_keep_off: true } },
    network: { on: true, locked: false, note: null }, keep: { on: true, locked: false, note: NOTE.waiting } },
  { id: 'hardened-holding', says: 'Hardened mode holding ADB closed',
    projection: { hardened: true, managed: true, ownerSwitch: null },
    network: { on: false, locked: true, note: NOTE.networkHardened }, keep: { on: true, locked: true, note: NOTE.keepHardened } },
  { id: 'hardened-before-lease', says: 'Hardened mode, the panel has not connected yet, ADB the panel\'s system opened still open',
    projection: { hardened: true, external: true },
    network: { on: false, locked: true, note: NOTE.networkHardenedOpen }, keep: { on: true, locked: true, note: null } },
  { id: 'hardened-before-lease-closed', says: 'Hardened mode, the panel has not connected yet, ADB not open',
    projection: { hardened: true },
    network: { on: false, locked: true, note: NOTE.networkHardened }, keep: { on: true, locked: true, note: NOTE.keepHardened } },
  // The moments of an ownership change, as the panel's reads report them (NetworkAdbProjectionTransitionTest
  // asserts the server produces exactly these wire states, before and after its snapshot refreshes).
  wireCase('held-at-arm', { on: false, locked: false, note: NOTE.keptOff }, { on: true, locked: false, note: null }),
  wireCase('owner-on-over-open', { on: true, locked: false, note: null }, { on: false, locked: false, note: null }),
  // Reads on like the case above but says ADB is open without Panel Assistant: a queued ON is not a held listener.
  wireCase('queued-on-over-open', { on: true, locked: false, note: NOTE.external }, { on: false, locked: false, note: null }),
  wireCase('off-over-open-unattributed', { on: false, locked: false, note: null }, { on: false, locked: false, note: null }),
  wireCase('off-over-open', { on: false, locked: false, note: NOTE.external }, { on: false, locked: false, note: null }),
  wireCase('port-requested-only', { on: false, locked: false, note: NOTE.external }, { on: false, locked: false, note: null }),
  { id: 'no-capability', says: 'no way to manage ADB on this panel: both rows hidden',
    projection: {}, available: false, hidden: true },
  { id: 'basic-view', says: 'the Basic view: both rows are advanced and hidden',
    projection: {}, advanced: false, hidden: true },
];

function page() {
  return `<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <link rel="stylesheet" href="/info.css">${i18nBridge()}</head><body>
    <span id="hardened-approval-conditional-description"></span>
    <div id="cfg-status" class="muted"></div><div id="cfg-msg" class="sr-only" role="status" aria-live="polite" aria-atomic="true"></div>
    <div id="cfg-all-cards"><div id="cfg-groups" class="cards"></div></div>
    <div id="cfg-help" class="cfg-help" popover="manual"><div class="cfg-help-head"><b id="cfg-help-title"></b><button id="cfg-help-close" type="button">x</button></div><div id="cfg-help-body" class="cfg-help-body"></div><div class="cfg-help-foot"><a id="cfg-help-more"></a></div></div>
    <script>window.CardColumnAlignment={attach:()=>()=>{}};</script>
    ${SCRIPTS.map((name) => `<script src="/${name}"></script>`).join('')}
  </body></html>`;
}

async function harness(c) {
  const p = c.projection;
  const schema = [field('network_adb', c.available !== false), field('adb_keep_off', c.available !== false)];
  const state = {
    settings: { network_adb: false, adb_keep_off: false, ...(p.settings || {}) },
    ha_expose: {}, ha_auth: { configured: false }, renderer_pending: [],
    apply_pending: p.applyPending || {}, apply_stalled: [],
    network_adb_managed: p.managed === true,
    network_adb_owner_switch: p.ownerSwitch ?? null,
    network_adb_external: p.managed !== true && p.external === true,
    hardened_mode: p.hardened === true,
  };
  const server = createServer(async (request, response) => {
    const path = new URL(request.url, 'http://panel.test').pathname;
    const send = (body, type = 'application/json') => { response.setHeader('content-type', type); response.end(typeof body === 'string' ? body : JSON.stringify(body)); };
    if (path === '/') return send(page(), 'text/html');
    if (SCRIPTS.includes(path.slice(1))) return send(await readFile(join(root, path.slice(1)), 'utf8'), 'application/javascript');
    if (path === '/info.css') return send(await readFile(join(root, 'info.css'), 'utf8'), 'text/css');
    if (path === '/api/v1/config/schema') return send(schema);
    if (path === '/api/v1/config' || path === '/api/v1/config/values') return send(state);
    if (path === '/api/v1/apps') return send({ apps: [] });
    if (path === '/api/v1/config/home-dashboards') return send({ queried: true, items: [], default: { explicit: false, path: '' } });
    if (path === '/api/v1/radio') return send({ present: false });
    if (path === '/api/v1/config/discovery') return send({});
    response.statusCode = 404; response.end('not found');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, url: `http://127.0.0.1:${server.address().port}` };
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];

async function rowReads(p, key) {
  const row = p.locator(`#cfg-${key}`);
  const toggle = row.locator('[role=switch]');
  const notes = await row.locator('.managed-status').allInnerTexts();
  return {
    on: (await toggle.getAttribute('aria-checked')) === 'true',
    locked: (await toggle.getAttribute('aria-disabled')) === 'true',
    notes,
    text: await row.innerText(),
    // A long note must wrap inside the row at phone width, never push it sideways.
    overflow: await row.evaluate((element) => element.scrollWidth - element.clientWidth),
  };
}

function expectRow(reads, expected, summary, label) {
  assert.equal(reads.on, expected.on, `${label} reads ${expected.on ? 'on' : 'off'}`);
  assert.equal(reads.locked, expected.locked, `${label} ${expected.locked ? 'cannot' : 'can'} be pressed`);
  assert.deepEqual(reads.notes, expected.note ? [expected.note] : [], `${label} state note`);
  ALL_NOTES.filter((note) => note !== expected.note).forEach((note) => assert.ok(!reads.text.includes(note), `${label} shows no other note: ${note}`));
  assert.ok(reads.text.includes(summary), `${label} shows its summary`);
  assert.ok(reads.overflow <= 1, `${label} fits the phone width (overflow ${reads.overflow}px)`);
}

// The help behind each row's info button, as the owner opens it: every bold lead-in, and the paragraph that
// names the other row, inside the phone width.
const HELP = [
  { key: 'network_adb', leads: ['What it does:', 'Security risk:', 'Turning it off:', 'With Keep ADB off:'],
    names: 'turning this on also turns off the Keep ADB off option.' },
  { key: 'adb_keep_off', leads: ['Optional:', 'What it does:', 'Why turn it on:', 'With Network ADB:', 'Turning it off:'],
    names: 'turning on Network ADB turns this off; turning this on turns Network ADB off.' },
];

for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;
  engineTest(`${engine.name}: each row's help says what it does and how it pairs with the other row`, async (t) => {
    const h = await harness({ projection: {} });
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
    await context.addInitScript(() => {
      try { localStorage.setItem('ha-paneld.configure.view.v1', JSON.stringify({ advanced: true, descriptions: true })); } catch (_) {}
    });
    const p = await context.newPage();
    await p.goto(h.url);
    await p.locator('#cfg-adb_keep_off [role=switch]').waitFor();
    await p.waitForTimeout(800);
    for (const help of HELP) {
      await p.locator(`#cfg-${help.key} .info-btn`).click();
      const body = p.locator('#cfg-help-body');
      await body.waitFor({ state: 'visible' });
      const bold = await body.locator('strong, b').allInnerTexts();
      assert.deepEqual(bold.map((lead) => lead.trim()), help.leads, `${help.key} help keeps its lead-ins`);
      assert.ok((await body.innerText()).includes(help.names), `${help.key} help names the other row`);
      const box = await p.locator('#cfg-help').boundingBox();
      assert.ok(box.x >= 0 && box.x + box.width <= 391, `${help.key} help fits the phone width (${box.x}+${box.width})`);
      await p.locator('#cfg-help-close').click();
    }
  });
  for (const c of CASES) {
    engineTest(`${engine.name}: ${c.id}: ${c.says}`, async (t) => {
      const h = await harness(c);
      const browser = await engine.type.launch(engine.launch);
      t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
      const context = await browser.newContext({ viewport: { width: 390, height: 844 } });
      await context.addInitScript((view) => {
        try { localStorage.setItem('ha-paneld.configure.view.v1', JSON.stringify(view)); } catch (_) {}
      }, { advanced: c.advanced !== false, descriptions: true });
      const p = await context.newPage();
      await p.goto(h.url);
      if (c.hidden) {
        await p.locator('#cfg-groups .card').first().waitFor({ timeout: 5000 }).catch(() => {});
        await p.waitForTimeout(800);
        assert.equal(await p.locator('#cfg-network_adb').count(), 0, 'Network ADB is hidden');
        assert.equal(await p.locator('#cfg-adb_keep_off').count(), 0, 'Keep ADB off is hidden');
        return;
      }
      await p.locator('#cfg-adb_keep_off [role=switch]').waitFor();
      // Let the half-second values follow-up arrive, so a later render cannot change what is read.
      await p.waitForTimeout(800);
      const network = await rowReads(p, 'network_adb');
      const keep = await rowReads(p, 'adb_keep_off');
      expectRow(network, c.network, text('settings.network_adb.summary'), 'Network ADB');
      expectRow(keep, c.keep, text('settings.adb_keep_off.summary'), 'Keep ADB off');
      assert.equal(/hardware application is pending/.test(network.text), c.network.pending === true, 'Network ADB pending line');
      assert.equal(/hardware application is pending/.test(keep.text), c.keep.pending === true, 'Keep ADB off pending line');
      if (out && engine.name === 'chromium') {
        mkdirSync(out, { recursive: true });
        const top = await p.locator('#cfg-network_adb').boundingBox();
        const bottom = await p.locator('#cfg-adb_keep_off').boundingBox();
        await p.screenshot({ path: join(out, `${String(CASES.indexOf(c) + 1).padStart(2, '0')}-${c.id}.png`),
          clip: { x: 0, y: Math.max(0, top.y - 8), width: 390, height: bottom.y + bottom.height - top.y + 16 } });
      }
    });
  }
}

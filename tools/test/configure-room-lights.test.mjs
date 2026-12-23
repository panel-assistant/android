import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { browserTest, chrome, json } from './fixtures/browser-harness.mjs';
import { requestBody } from './fixtures/dashboard-screenshot.mjs';
import { startHarness } from './fixtures/configure-page.mjs';

// The Counted lights list under Auto-sleep's "Room lights count as presence" on the Configure page.

browserTest('Room lights list the Area’s counted lights with their state and send a Count toggle', async (t) => {
  const includes = [];
  let loads = 0;
  let inFlight = 0;
  let maxInFlight = 0;
  const schema = [
    { key: 'auto_sleep', label: 'Auto-sleep', summary: 'Turn the screen off when nobody is around or after inactivity.', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'room_lights_presence', label: 'Room lights count as presence', summary: 'Keep the screen on while a light in this room is on.', group: 'Behaviour', type: 'BOOL', available: true },
  ];
  const lights = (lampIncluded) => ({
    phase: 'counting', mode: 'area', area_name: 'Kitchen', chosen: [], missing: [], candidates_available: true, stream_live: !lampIncluded || loads > 2,
    lights: [
      { entity_id: 'light.kitchen_ceiling', name: 'Ceiling', area_name: 'Kitchen', included: true, state: 'on' },
      { entity_id: 'light.kitchen_lamp', name: 'Lamp', area_name: 'Kitchen', included: lampIncluded, state: loads > 2 ? 'off' : 'unavailable' },
    ],
    candidates: [{ entity_id: 'light.hall', name: 'Hall', area_name: 'Hall' }],
  });
  const harness = await startHarness(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true', room_lights_presence: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Kitchen' });
    if (path === '/api/v1/auto-sleep/light-sources') {
      loads++;
      maxInFlight = Math.max(maxInFlight, ++inFlight);
      await new Promise((resolve) => setTimeout(resolve, 50));
      inFlight--;
      return json(lights(includes.length > 0));
    }
    if (path === '/api/v1/auto-sleep/light-sources/include' && request.method === 'POST') {
      includes.push(JSON.parse(await requestBody(request)));
      return json({ updated: true });
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });

  const box = page.locator('#auto-sleep-lights');
  await box.getByText('Ceiling · On').waitFor();
  await box.getByText('Lamp · Not counted').waitFor();
  assert.match(await box.innerText(), /Counted lights/);
  assert.equal(await box.getByRole('button', { name: 'Count Ceiling' }).getAttribute('aria-pressed'), 'true');

  await box.getByRole('button', { name: 'Count Lamp' }).click();
  await box.getByText('Lamp · Unavailable').waitFor();
  assert.deepEqual(includes, [{ entity_id: 'light.kitchen_lamp', included: true }]);
  assert.equal(loads, 2, 'a choice reloads the list exactly once');
  // The light just counted is not on the stream yet, so the list is read again until its state arrives.
  await box.getByText('Lamp · Off').waitFor({ timeout: 5_000 });
  assert.equal(maxInFlight, 1, 'one read at a time');
});

function roomLightsHarness(lightSources, onInclude = () => {}) {
  const schema = [
    { key: 'auto_sleep', label: 'Auto-sleep', summary: 'Turn the screen off when nobody is around or after inactivity.', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'room_lights_presence', label: 'Room lights count as presence', summary: 'Keep the screen on while a light in this room is on.', group: 'Behaviour', type: 'BOOL', available: true },
  ];
  return startHarness(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true', room_lights_presence: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Kitchen' });
    if (path === '/api/v1/auto-sleep/light-sources') return json(lightSources());
    if (path === '/api/v1/auto-sleep/light-sources/include') { onInclude(JSON.parse(await requestBody(request))); return json({ updated: true }); }
  });
}

async function openRoomLights(t, harness, engine = 'Chromium') {
  const browser = await (engine === 'WebKit' ? webkit.launch({ headless: true }) : chromium.launch({ executablePath: chrome, headless: true }));
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  return page.locator('#auto-sleep-lights');
}

browserTest('Room lights follow Panel Assistant and the stream past a pending or unavailable list', async (t) => {
  let reads = 0;
  const harness = await roomLightsHarness(() => {
    reads++;
    const base = { mode: 'area', area_name: 'Kitchen', chosen: [], missing: [], candidates_available: false, candidates: [] };
    if (reads === 1) return { ...base, phase: 'pending', lights: [] };
    const state = reads === 2 ? 'unavailable' : 'on';
    return { ...base, phase: 'counting', stream_live: reads > 2, lights: [{ entity_id: 'light.kitchen_ceiling', name: 'Ceiling', area_name: 'Kitchen', included: true, state }] };
  });
  const box = await openRoomLights(t, harness);
  await box.getByText('Waiting for Panel Assistant to list this panel’s lights…').waitFor();
  await box.getByText('Every counted light is unavailable, so lights add nothing now.').waitFor({ timeout: 5_000 });
  await box.getByText('Ceiling · On').waitFor({ timeout: 5_000 });
  const settled = reads;
  await new Promise((resolve) => setTimeout(resolve, 2_500));
  assert.equal(reads, settled, 'a settled list owns no timer');
});

// The owner's place in the list: the pop-up menu node they may have open, and keyboard focus on it.
async function holdRoomLightMenu(box) {
  const select = box.locator('select');
  await select.waitFor();
  await select.focus();
  await select.evaluate((node) => { window.roomLightMenu = node; });
  return () => select.page().evaluate(() => ({
    kept: document.querySelector('#auto-sleep-lights select') === window.roomLightMenu,
    focused: document.activeElement === window.roomLightMenu,
  }));
}

for (const engine of ['Chromium', 'WebKit']) {
  const list = (lamp, streamLive, ceiling = streamLive ? 'on' : 'unavailable') => ({
    phase: 'counting', mode: 'area', area_name: 'Kitchen', chosen: [], missing: [], candidates_available: true, stream_live: streamLive,
    lights: [
      { entity_id: 'light.kitchen_ceiling', name: 'Ceiling', area_name: 'Kitchen', included: true, state: ceiling },
      { entity_id: 'light.kitchen_lamp', name: 'Lamp', area_name: 'Kitchen', included: true, state: lamp },
    ],
    candidates: [{ entity_id: 'light.hall', name: 'Hall', area_name: 'Hall' }],
  });

  for (const release of ['on the button', 'elsewhere']) browserTest(`Room lights keep a pressed Count button until a release ${release} in ${engine}`, async (t) => {
    let live = false;
    let liveReads = 0;
    const includes = [];
    const box = await openRoomLights(t, await roomLightsHarness(() => {
      if (live) liveReads++;
      return list(live ? 'off' : 'unavailable', live);
    }, (body) => includes.push(body)), engine);
    await box.getByText('Lamp · Unavailable').waitFor();
    const page = box.page();
    await box.getByRole('button', { name: 'Count Lamp' }).hover();
    await page.mouse.down();
    live = true;
    // The live answer is the last one: the list is settled and is not read again.
    await page.waitForFunction(() => window.ConfigurePage.autoSleepRoomLights.stream_live, null, { timeout: 8_000 });
    assert.equal(liveReads, 1);
    if (release === 'elsewhere') await page.mouse.move(1, 1);
    const sent = release === 'on the button' && page.waitForResponse('**/auto-sleep/light-sources/include');
    await page.mouse.up();
    await sent;
    await box.getByText('Lamp · Off').waitFor();
    assert.deepEqual(includes, release === 'elsewhere' ? [] : [{ entity_id: 'light.kitchen_lamp', included: false }]);
  });

  browserTest(`Room lights leave a light Home Assistant reports unavailable alone in ${engine}`, async (t) => {
    let reads = 0;
    const box = await openRoomLights(t, await roomLightsHarness(() => { reads++; return list('unavailable', true); }), engine);
    await box.getByText('Lamp · Unavailable').waitFor();
    const menu = await holdRoomLightMenu(box);
    // Longer than the first two waits of the readiness backoff (1 s, then 1.5 s).
    await new Promise((resolve) => setTimeout(resolve, 3_000));
    assert.equal(reads, 1, 'a live stream with an unavailable light is settled and is not read again');
    assert.deepEqual(await menu(), { kept: true, focused: true });
  });

  browserTest(`Room lights keep the menu and focus when the stream goes live with nothing new to show in ${engine}`, async (t) => {
    let reads = 0;
    let live = false;
    let liveReads = 0;
    const box = await openRoomLights(t, await roomLightsHarness(() => {
      reads++;
      if (live) liveReads++;
      return list('unavailable', live, 'unavailable');
    }), engine);
    await box.getByText('Lamp · Unavailable').waitFor();
    const menu = await holdRoomLightMenu(box);
    live = true;
    const deadline = performance.now() + 5_000;
    while (!liveReads && performance.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 100));
    assert.equal(liveReads, 1, 'the list was read once more after the stream went live');
    // Longer than the wait the backoff had reached (at most 2 s here), so a further read would have come.
    await new Promise((resolve) => setTimeout(resolve, 2_500));
    assert.equal(liveReads, 1, 'a live list is settled');
    assert.deepEqual(await menu(), { kept: true, focused: true });
  });

  browserTest(`Room lights keep the menu and focus across unchanged reads, then draw the change in ${engine}`, async (t) => {
    let reads = 0;
    let live = false;
    const box = await openRoomLights(t, await roomLightsHarness(() => { reads++; return list(live ? 'off' : 'unavailable', live); }), engine);
    await box.getByText('Lamp · Unavailable').waitFor();
    const menu = await holdRoomLightMenu(box);
    const held = reads;
    const deadline = performance.now() + 8_000;
    while (reads < held + 2 && performance.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 100));
    assert.ok(reads >= held + 2, 'the list kept being read while the stream was not live');
    assert.deepEqual(await menu(), { kept: true, focused: true }, 'reads that change nothing draw nothing');
    live = true;
    await box.getByText('Lamp · Off').waitFor({ timeout: 5_000 });
    await box.getByText('Ceiling · On').waitFor();
  });
}

browserTest('Room-light picker groups Areas named like object properties', async (t) => {
  const harness = await roomLightsHarness(() => ({
    phase: 'no_lights', mode: 'area', area_name: 'Kitchen', chosen: [], missing: [], lights: [], candidates_available: true,
    candidates: [
      { entity_id: 'light.a', name: 'A', area_name: 'constructor' },
      { entity_id: 'light.b', name: 'B', area_name: 'toString' },
      { entity_id: 'light.c', name: 'C', area_name: '__proto__' },
    ],
  }));
  const box = await openRoomLights(t, harness);
  await box.locator('select').waitFor();
  assert.deepEqual(await box.locator('optgroup').evaluateAll((groups) => groups.map((group) => group.label)), ['constructor', 'toString', '__proto__']);
  assert.equal(await box.locator('option[value="light.c"]').count(), 1);
});

import assert from 'node:assert/strict';
import { chromium, webkit } from 'playwright-core';
import { browserTest, chrome, deferred, json, root } from './fixtures/browser-harness.mjs';
import { requestBody } from './fixtures/dashboard-screenshot.mjs';
import { autoSleepHistory, configureVisualFixture, fixture, settled, startHarness } from './fixtures/configure-page.mjs';

// Auto-sleep on the Configure page: its prerequisites, its chart and how the card holds still.

browserTest('Auto-sleep requires an assigned Area before OFF can be switched ON', async (t) => {
  let prerequisiteCalls = 0;
  let prerequisiteAssigned = false;
  const firstPrerequisite = deferred();
  const schema = [{
    key: 'auto_sleep', label: 'Auto sleep',
    help: 'Automatically wake the panel when activity is detected and switch the screen off after the learned delay. Manual screen control remains separate.',
    summary: 'Turn the screen off when nobody is around or after inactivity.',
    group: 'Behaviour',
    type: 'BOOL', available: true,
  }];
  // The panel stores each write, and its reply and later reads carry the stored values.
  const settings = { auto_sleep: 'false' };
  const harness = await startHarness(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') {
      if (request.method === 'POST') for (const [key, value] of new URLSearchParams(await requestBody(request))) settings[key] = value;
      return json({ settings, ha_expose: {}, ha_auth: { configured: true } });
    }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') {
      prerequisiteCalls++;
      return prerequisiteAssigned ? json({ eligible: true, phase: 'assigned', area_name: 'Studio' }) : firstPrerequisite.promise;
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });

  const toggle = page.locator('#cfg-auto_sleep [role=switch]');
  const prerequisiteStatus = page.locator('#auto-sleep-prerequisite-status');
  await prerequisiteStatus.waitFor();
  assert.equal(await prerequisiteStatus.textContent(), 'Checking this panel’s Home Assistant Area…');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'true');
  assert.equal(await toggle.getAttribute('tabindex'), '0');
  assert.equal(await toggle.getAttribute('aria-describedby'), 'auto-sleep-prerequisite-status');
  await toggle.press('Enter');
  assert.equal(await toggle.getAttribute('aria-checked'), 'false');
  await toggle.click({ force: true });
  assert.equal(await toggle.getAttribute('aria-checked'), 'false');

  firstPrerequisite.resolve(json({ eligible: false, phase: 'unassigned', area_name: null }));
  await page.getByText('Assign this panel to a Home Assistant Area before enabling Auto-sleep.').waitFor();
  assert.equal(await toggle.getAttribute('aria-disabled'), 'true');
  assert.match(await page.locator('#cfg-auto_sleep').innerText(), /Turn the screen off when nobody is around/);
  assert.doesNotMatch(await page.locator('[data-config-group="Auto-sleep"] h2').innerText(), /Android\/app behaviour/);

  prerequisiteAssigned = true;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.getByText('Home Assistant Area: Studio').waitFor();
  assert.equal(await toggle.getAttribute('aria-disabled'), 'false');
  assert.equal(await page.locator('#cfg-auto_sleep').evaluate((row) => getComputedStyle(row).opacity), '1', 'an eligible setting no longer looks disabled');
  await toggle.click();
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  assert.ok(prerequisiteCalls >= 2);
});

browserTest('Touch inactivity can enable Auto-sleep without an Area and sends a fixed seconds delay', async (t) => {
  const calls = [];
  const posts = [];
  const settings = { presence_mode: 'automatic', auto_sleep_touch_delay_seconds: '30', auto_sleep: 'false' };
  const schema = [
    { key: 'presence_mode', label: 'Auto-sleep activity source', group: 'Behaviour', type: 'ENUM',
      available: true, options: ['automatic', 'home_assistant', 'manual', 'hybrid', 'off'] },
    { key: 'auto_sleep_touch_delay_seconds', label: 'Touch inactivity delay (seconds)', group: 'Behaviour',
      type: 'INT', available: true, min: 5, max: 86400 },
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
  ];
  const harness = await startHarness(async (path, request) => {
    calls.push(path);
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') {
      if (request.method === 'POST') {
        const posted = Object.fromEntries(new URLSearchParams(await requestBody(request)));
        posts.push(posted);
        Object.assign(settings, posted);
        return json({ status: 'saved' });
      }
      return json({ settings, ha_expose: {}, ha_auth: {} });
    }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });

  const toggle = page.locator('#cfg-auto_sleep [role=switch]');
  await toggle.waitFor();
  await page.locator('#cfg-presence_mode select').selectOption('off');
  assert.equal(await page.locator('#cfg-presence_mode select').inputValue(), 'off');
  assert.equal(await page.locator('#cfg-auto_sleep_touch_delay_seconds input').inputValue(), '30');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'false');
  await page.getByText('Home Assistant and presence sensors are not required.', { exact: false }).waitFor();
  const toggleSaved = page.waitForResponse((response) => response.request().method() === 'POST'
    && (response.request().postData() || '').includes('auto_sleep=true'));
  await toggle.click();
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  // The save's answer re-renders the card; a fill begun before that render ends in the replaced field.
  await toggleSaved;
  await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => setTimeout(resolve, 0))));
  const delay = page.locator('#cfg-auto_sleep_touch_delay_seconds input');
  await delay.fill('45');
  await delay.press('Tab');
  for (const end = performance.now() + 10_000; posts.length < 3 && performance.now() < end;) await page.waitForTimeout(25);
  assert.equal(await page.locator('#auto-sleep-chart').count(), 0);
  // Each finished gesture sends its own setting, in the order the person made them.
  assert.deepEqual(posts, [{ presence_mode: 'off' }, { auto_sleep: 'true' }, { auto_sleep_touch_delay_seconds: '45' }]);
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  // The card describes the new delay at once, without a reload: the touch source has no status to wait for.
  await page.waitForFunction(() => document.querySelector('#auto-sleep-summary-announcement')?.textContent.includes('45 seconds without touch'));
  // What the panel now holds is what the card describes.
  await page.reload({ waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => document.querySelector('#auto-sleep-summary-announcement')?.textContent.includes('45 seconds without touch'));
  assert.equal(await page.locator('#cfg-auto_sleep [role=switch]').getAttribute('aria-checked'), 'true');
  assert.equal(calls.includes('/api/v1/auto-sleep/prerequisite'), false);
  assert.equal(calls.includes('/api/v1/auto-sleep'), false);
  assert.equal(calls.includes('/api/v1/auto-sleep/history'), false);
});

browserTest('Auto-sleep Area focus refresh supersedes a slow prerequisite request', async (t) => {
  const firstPrerequisite = deferred();
  let prerequisiteCalls = 0;
  const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'false' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') {
      prerequisiteCalls++;
      return prerequisiteCalls === 1
        ? firstPrerequisite.promise
        : json({ eligible: true, phase: 'assigned', area_name: 'Studio' });
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.waitForFunction(() => document.querySelector('#auto-sleep-prerequisite-status')?.textContent.includes('Checking'));
  await page.waitForFunction(() => window.fetch && document.querySelector('#cfg-auto_sleep'));
  for (let attempt = 0; attempt < 20 && prerequisiteCalls < 1; attempt++) await page.waitForTimeout(25);
  assert.equal(prerequisiteCalls, 1);

  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Studio', { exact: true }).waitFor();
  assert.equal(prerequisiteCalls, 2);
  firstPrerequisite.resolve(json({ eligible: false, phase: 'unassigned', area_name: null }));
  await page.waitForTimeout(100);
  assert.equal(await page.locator('#auto-sleep-prerequisite-status').textContent(), 'Home Assistant Area: Studio');
  assert.equal(await page.locator('#cfg-auto_sleep [role=switch]').getAttribute('aria-disabled'), 'false');
});

browserTest('Auto-sleep card stays continuously painted across unrelated startup results', async (t) => {
  const homeDashboards = deferred();
  const brightnessStatus = deferred();
  const brightnessHistory = deferred();
  const sleepStatus = deferred();
  const source = 'sensor.office_illuminance';
  const revision = 'office-source';
  const schema = autoSleepHydrationSchema();
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({
      settings: autoSleepHydrationSettings(source),
      ha_expose: {}, ha_auth: { configured: true, oauth: true },
    });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/discovery') return json({});
    if (path === '/api/v1/config/home-dashboards') return homeDashboards.promise;
    if (path === '/api/v1/ha/oauth/status') return json({ phase: 'connected', display_name: 'Panel User' });
    if (path === '/api/v1/auto-brightness') return brightnessStatus.promise;
    if (path === '/api/v1/auto-brightness/history') return brightnessHistory.promise;
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') return sleepStatus.promise;
    if (path === '/api/v1/auto-sleep/history') return json(autoSleepHistory({ hours: 24 }));
  }, configureVisualFixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 900 } });
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.addStyleTag({ content: ':root{font-size:24px!important}html,body,#cfg-groups{overflow-anchor:none!important}' });
  await page.locator('#auto-sleep-summary-announcement').waitFor();
  assert.equal(await page.locator('#auto-sleep-summary-announcement').textContent(), 'Loading…');
  await page.evaluate(() => {
    const panel = document.querySelector('#auto-sleep-status');
    const summary = document.querySelector('#auto-sleep-summary');
    const chart = document.querySelector('#auto-sleep-chart');
    const first = {
      summaryHeight: summary.getBoundingClientRect().height,
      chartRelativeY: chart.getBoundingClientRect().y - panel.getBoundingClientRect().y,
    };
    window.__autoSleepColdSummaryGeometry = { active: true, frames: 0, min: { ...first }, max: { ...first } };
    const sample = () => {
      const audit = window.__autoSleepColdSummaryGeometry;
      if (!audit.active) return;
      const values = {
        summaryHeight: summary.getBoundingClientRect().height,
        chartRelativeY: chart.getBoundingClientRect().y - panel.getBoundingClientRect().y,
      };
      audit.frames++;
      Object.keys(values).forEach((key) => {
        audit.min[key] = Math.min(audit.min[key], values[key]);
        audit.max[key] = Math.max(audit.max[key], values[key]);
      });
      requestAnimationFrame(sample);
    };
    requestAnimationFrame(sample);
  });
  sleepStatus.resolve(json({
    enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1,
  }));
  await page.locator('.auto-sleep-lane.source').waitFor();
  await page.waitForTimeout(100);
  const coldSummaryGeometry = await page.evaluate(() => {
    window.__autoSleepColdSummaryGeometry.active = false;
    return window.__autoSleepColdSummaryGeometry;
  });
  assert.ok(coldSummaryGeometry.frames >= 4, `expected cold summary frame samples, got ${coldSummaryGeometry.frames}`);
  Object.keys(coldSummaryGeometry.min).forEach((key) => {
    assert.ok(coldSummaryGeometry.max[key] - coldSummaryGeometry.min[key] <= 0.5,
      `${key} moved during first status load by ${coldSummaryGeometry.max[key] - coldSummaryGeometry.min[key]}px`);
  });
  await page.locator('#cfg-ha-oauth').getByText('Connected as Panel User').waitFor();
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();

  const autoSleepCard = await page.locator('[data-config-group="Auto-sleep"]').elementHandle();
  const panel = await page.locator('#auto-sleep-status').elementHandle();
  const chart = await page.locator('#auto-sleep-chart').elementHandle();
  const content = await page.locator('.auto-sleep-chart-content').elementHandle();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const settledSummary = await page.locator('#auto-sleep-summary').textContent();
  const settledArea = await page.locator('#auto-sleep-prerequisite-status').textContent();
  const originalDashboardCard = await page.locator('[data-config-group="Dashboard"]').elementHandle();
  const originalDisplayCard = await page.locator('[data-config-group="Display"]').elementHandle();
  assert.deepEqual(await page.locator('#cfg-groups > [data-config-group]').evaluateAll((cards) =>
    cards.map((card) => card.getAttribute('data-config-group'))), [
    'Identity', 'Home Assistant connection', 'Dashboard', 'Built-in renderer', 'Behaviour', 'Auto-sleep', 'Display',
    'System', 'Sensors', 'Diagnostics',
  ]);
  await page.locator('#auto-sleep-status').evaluate((panelNode) => panelNode.scrollIntoView({ block: 'center' }));
  await page.waitForTimeout(100);
  assert.equal(await page.locator('#auto-sleep-status').evaluate((panelNode) => {
    const rect = panelNode.getBoundingClientRect();
    return rect.bottom > 0 && rect.top < window.innerHeight;
  }), true);
  assert.equal(await page.locator('#auto-sleep-chart').evaluate((chartNode) => {
    const rect = chartNode.getBoundingClientRect();
    return rect.bottom > 0 && rect.top < window.innerHeight;
  }), true);
  await page.evaluate(() => {
    const card = document.querySelector('[data-config-group="Auto-sleep"]');
    const panelNode = document.querySelector('#auto-sleep-status');
    const chartNode = document.querySelector('#auto-sleep-chart');
    const overlay = document.querySelector('.auto-sleep-loading-overlay');
    const initialRect = panelNode.getBoundingClientRect();
    const initialCardRect = card.getBoundingClientRect();
    const initialChartRect = chartNode.getBoundingClientRect();
    const initialScrollY = window.scrollY;
    window.__autoSleepPaintAudit = {
      cardRemoved: 0, panelParkedHidden: 0, overlayShown: 0, frames: 0,
      replacedFrames: 0, disconnectedFrames: 0, hiddenFrames: 0, invisibleFrames: 0,
      cardViewportMissFrames: 0, panelViewportMissFrames: 0, chartViewportMissFrames: 0,
      maxXDelta: 0, maxYDelta: 0, maxWidthDelta: 0, maxHeightDelta: 0,
      maxCardYDelta: 0, maxChartYDelta: 0, maxChartRelativeYDelta: 0,
      minScrollY: initialScrollY, maxScrollY: initialScrollY,
      minDocumentY: initialRect.y + initialScrollY, maxDocumentY: initialRect.y + initialScrollY,
      scrollCorrectionCalls: 0,
    };
    const nativeScrollTo = window.scrollTo.bind(window);
    window.scrollTo = (...args) => {
      window.__autoSleepPaintAudit.scrollCorrectionCalls++;
      return nativeScrollTo(...args);
    };
    window.__autoSleepPaintSampling = true;
    const sample = () => {
      if (!window.__autoSleepPaintSampling) return;
      const audit = window.__autoSleepPaintAudit;
      const current = document.querySelector('#auto-sleep-status');
      audit.frames++;
      if (current !== panelNode) audit.replacedFrames++;
      if (!panelNode.isConnected) audit.disconnectedFrames++;
      if (panelNode.closest('[hidden]')) audit.hiddenFrames++;
      const style = getComputedStyle(panelNode);
      if (style.display === 'none' || style.visibility === 'hidden' || Number(style.opacity) === 0) audit.invisibleFrames++;
      const rect = panelNode.getBoundingClientRect();
      const cardRect = card.getBoundingClientRect();
      const chartRect = chartNode.getBoundingClientRect();
      if (cardRect.bottom <= 0 || cardRect.top >= window.innerHeight) audit.cardViewportMissFrames++;
      if (rect.bottom <= 0 || rect.top >= window.innerHeight) audit.panelViewportMissFrames++;
      if (chartRect.bottom <= 0 || chartRect.top >= window.innerHeight) audit.chartViewportMissFrames++;
      audit.maxXDelta = Math.max(audit.maxXDelta, Math.abs(rect.x - initialRect.x));
      audit.maxYDelta = Math.max(audit.maxYDelta, Math.abs(rect.y - initialRect.y));
      audit.maxWidthDelta = Math.max(audit.maxWidthDelta, Math.abs(rect.width - initialRect.width));
      audit.maxHeightDelta = Math.max(audit.maxHeightDelta, Math.abs(rect.height - initialRect.height));
      audit.maxCardYDelta = Math.max(audit.maxCardYDelta, Math.abs(cardRect.y - initialCardRect.y));
      audit.maxChartYDelta = Math.max(audit.maxChartYDelta, Math.abs(chartRect.y - initialChartRect.y));
      audit.maxChartRelativeYDelta = Math.max(audit.maxChartRelativeYDelta,
        Math.abs((chartRect.y - rect.y) - (initialChartRect.y - initialRect.y)));
      audit.minScrollY = Math.min(audit.minScrollY, window.scrollY);
      audit.maxScrollY = Math.max(audit.maxScrollY, window.scrollY);
      audit.minDocumentY = Math.min(audit.minDocumentY, rect.y + window.scrollY);
      audit.maxDocumentY = Math.max(audit.maxDocumentY, rect.y + window.scrollY);
      requestAnimationFrame(sample);
    };
    requestAnimationFrame(sample);
    new MutationObserver((records) => {
      records.forEach((record) => {
        Array.from(record.removedNodes).forEach((node) => {
          if (node === card || node.nodeType === 1 && node.contains(card)) window.__autoSleepPaintAudit.cardRemoved++;
        });
        Array.from(record.addedNodes).forEach((node) => {
          if (node === panelNode && record.target.nodeType === 1 && record.target.closest('[hidden]')) {
            window.__autoSleepPaintAudit.panelParkedHidden++;
          }
        });
        if (record.type === 'attributes' && record.target === overlay && record.oldValue !== null) {
          window.__autoSleepPaintAudit.overlayShown++;
        }
      });
    }).observe(document.body, {
      childList: true, subtree: true, attributes: true, attributeFilter: ['hidden'], attributeOldValue: true,
    });
  });

  // A failed list adds its note above Auto-sleep, so the page has to correct the scroll position.
  homeDashboards.resolve(json({}, 503));
  await page.getByText('The list of dashboards could not be read from Home Assistant.').waitFor();
  await page.waitForTimeout(150);
  brightnessStatus.resolve(json({
    available: true, state: 'enabled', sourceAvailable: true, entityId: source, latestLux: 42, sourceRevision: revision,
  }));
  brightnessHistory.resolve(json({ points: [], sourceRevision: revision, latestEpochMinute: Math.floor(Date.now() / 60000) }));
  await page.locator('#auto-brightness-learning').getByText(`enabled · Source: ${source}`).waitFor();
  await page.waitForFunction(() => document.querySelector('#cfg-groups').classList.contains('config-viewport-anchored'));
  await page.evaluate(() => document.dispatchEvent(new WheelEvent('wheel', { bubbles: true })));
  await page.waitForTimeout(1600);
  await page.evaluate(() => { window.__autoSleepPaintSampling = false; });

  assert.equal(await autoSleepCard.evaluate((node) => node.isConnected && node === document.querySelector('[data-config-group="Auto-sleep"]')), true);
  assert.equal(await panel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await chart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await content.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-content')), true);
  assert.equal(await snapshot.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-snapshot')), true);
  assert.equal(await originalDashboardCard.evaluate((node) => node.isConnected), false,
    'delayed Home Dashboard result did not exercise an upstream card render');
  assert.equal(await originalDisplayCard.evaluate((node) => node.isConnected), false,
    'delayed adaptive-brightness result did not exercise an upstream card render');
  assert.equal(await page.locator('#cfg-groups').evaluate((root) => root.classList.contains('config-viewport-anchored')), false);
  assert.equal(await page.locator('[data-config-group="Dashboard"]').evaluate((card) => getComputedStyle(card).contentVisibility), 'auto');
  assert.equal(await page.locator('#auto-sleep-summary').textContent(), settledSummary);
  assert.equal(await page.locator('#auto-sleep-prerequisite-status').textContent(), settledArea);
  assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
  const paintAudit = await page.evaluate(() => window.__autoSleepPaintAudit);
  assert.ok(paintAudit.frames >= 10, `expected continuous frame samples, got ${paintAudit.frames}`);
  assert.deepEqual({
    cardRemoved: paintAudit.cardRemoved,
    panelParkedHidden: paintAudit.panelParkedHidden,
    overlayShown: paintAudit.overlayShown,
    replacedFrames: paintAudit.replacedFrames,
    disconnectedFrames: paintAudit.disconnectedFrames,
    hiddenFrames: paintAudit.hiddenFrames,
    invisibleFrames: paintAudit.invisibleFrames,
    cardViewportMissFrames: paintAudit.cardViewportMissFrames,
    panelViewportMissFrames: paintAudit.panelViewportMissFrames,
    chartViewportMissFrames: paintAudit.chartViewportMissFrames,
  }, {
    cardRemoved: 0,
    panelParkedHidden: 0,
    overlayShown: 0,
    replacedFrames: 0,
    disconnectedFrames: 0,
    hiddenFrames: 0,
    invisibleFrames: 0,
    cardViewportMissFrames: 0,
    panelViewportMissFrames: 0,
    chartViewportMissFrames: 0,
  });
  assert.ok(paintAudit.maxXDelta <= 0.5, `panel x moved by ${paintAudit.maxXDelta}px`);
  assert.ok(paintAudit.maxYDelta <= 0.5,
    `panel y moved by ${paintAudit.maxYDelta}px: ${JSON.stringify(paintAudit)}`);
  assert.ok(paintAudit.maxWidthDelta <= 0.5, `panel width changed by ${paintAudit.maxWidthDelta}px`);
  assert.ok(paintAudit.maxHeightDelta <= 0.5, `panel height changed by ${paintAudit.maxHeightDelta}px`);
  assert.ok(paintAudit.maxCardYDelta <= 0.5, `Auto-sleep card y moved by ${paintAudit.maxCardYDelta}px`);
  assert.ok(paintAudit.maxChartYDelta <= 0.5, `chart y moved by ${paintAudit.maxChartYDelta}px`);
  assert.ok(paintAudit.maxChartRelativeYDelta <= 0.5,
    `chart moved within the panel by ${paintAudit.maxChartRelativeYDelta}px`);
  assert.ok(paintAudit.scrollCorrectionCalls >= 1,
    `expected an app-owned viewport correction, got ${paintAudit.scrollCorrectionCalls}`);
  assert.ok(paintAudit.scrollCorrectionCalls <= 4,
    `viewport correction did not converge promptly (${paintAudit.scrollCorrectionCalls} scroll calls)`);
  assert.ok(paintAudit.maxDocumentY - paintAudit.minDocumentY >= 10,
    `fixture did not exercise upstream layout movement (${paintAudit.maxDocumentY - paintAudit.minDocumentY}px)`);
  assert.ok(paintAudit.maxScrollY - paintAudit.minScrollY >= 10,
    `viewport was not compensated for upstream movement (${paintAudit.maxScrollY - paintAudit.minScrollY}px)`);
});

browserTest('Auto-sleep hydration does not scroll toward an off-screen Auto-sleep card', async (t) => {
  const homeDashboards = deferred();
  const source = 'sensor.office_illuminance';
  const revision = 'office-source';
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(autoSleepHydrationSchema());
    if (path === '/api/v1/config') return json({
      settings: autoSleepHydrationSettings(source), ha_expose: {}, ha_auth: { configured: true, oauth: true },
    });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/discovery') return json({});
    if (path === '/api/v1/config/home-dashboards') return homeDashboards.promise;
    if (path === '/api/v1/ha/oauth/status') return json({ phase: 'connected', display_name: 'Panel User' });
    if (path === '/api/v1/auto-brightness') return json({
      available: true, state: 'enabled', sourceAvailable: true, entityId: source, latestLux: 42, sourceRevision: revision,
    });
    if (path === '/api/v1/auto-brightness/history') {
      return json({ points: [], sourceRevision: revision, latestEpochMinute: Math.floor(Date.now() / 60000) });
    }
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') return json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 });
    if (path === '/api/v1/auto-sleep/history') return json(autoSleepHistory({ hours: 24 }));
  }, configureVisualFixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 900 } });
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('.auto-sleep-lane.source').waitFor();
  await page.locator('#auto-brightness-learning').getByText(`enabled · Source: ${source}`).waitFor();
  assert.equal(await page.evaluate(() => window.scrollY), 0);
  assert.equal(await page.locator('#auto-sleep-status').evaluate((panelNode) =>
    panelNode.getBoundingClientRect().top >= window.innerHeight), true);

  const beforeScrollY = await page.evaluate(() => window.scrollY);
  await page.evaluate(() => {
    const panel = document.querySelector('#auto-sleep-status');
    window.__offscreenAutoSleepAudit = {
      active: true, frames: 0, minScrollY: window.scrollY, maxScrollY: window.scrollY,
      onscreenFrames: 0, exactLayoutFrames: 0, originalPanel: panel,
    };
    const sample = () => {
      const audit = window.__offscreenAutoSleepAudit;
      if (!audit.active) return;
      const rect = panel.getBoundingClientRect();
      audit.frames++;
      audit.minScrollY = Math.min(audit.minScrollY, window.scrollY);
      audit.maxScrollY = Math.max(audit.maxScrollY, window.scrollY);
      if (rect.bottom > 0 && rect.top < window.innerHeight) audit.onscreenFrames++;
      if (document.querySelector('#cfg-groups').classList.contains('config-viewport-anchored')) audit.exactLayoutFrames++;
      requestAnimationFrame(sample);
    };
    requestAnimationFrame(sample);
  });
  homeDashboards.resolve(json({
    queried: true, items: [{ path: 'overview', title: 'Overview', group: 'dashboard' }],
    default: { explicit: true, path: 'overview' },
  }));
  await page.waitForFunction(() => Array.from(document.querySelectorAll('#cfg-home_dashboard option'))
    .some((option) => option.textContent.includes('Overview')));
  await page.waitForTimeout(1600);
  const offscreenAudit = await page.evaluate(() => {
    window.__offscreenAutoSleepAudit.active = false;
    const audit = window.__offscreenAutoSleepAudit;
    return { ...audit, samePanel: audit.originalPanel === document.querySelector('#auto-sleep-status') };
  });
  assert.ok(offscreenAudit.frames >= 10);
  assert.equal(offscreenAudit.samePanel, true);
  assert.equal(offscreenAudit.onscreenFrames, 0);
  assert.equal(offscreenAudit.exactLayoutFrames, 0);
  assert.equal(offscreenAudit.minScrollY, beforeScrollY);
  assert.equal(offscreenAudit.maxScrollY, beforeScrollY);
  assert.equal(await page.evaluate(() => window.scrollY), beforeScrollY);
  assert.equal(await page.locator('#cfg-groups').evaluate((root) => root.classList.contains('config-viewport-anchored')), false);
  assert.equal(await page.locator('#auto-sleep-status').evaluate((panelNode) =>
    panelNode.getBoundingClientRect().top >= window.innerHeight), true);
});

for (const [detail, message] of [
  // The panel sends the cause inside a sentence while the touch delay stands in.
  ['No usable Home Assistant presence device (no_device_source); using the touch delay.', 'Auto-sleep found no motion, occupancy or presence sensor it can use in this Area, so it uses the touch inactivity delay. Add one to the Area in Home Assistant, or choose a sensor under Activity sensors.'],
  ['No usable Home Assistant presence device (insufficient_history); using the touch delay.', 'The activity sensors in this Area are unavailable or have recorded too little, so Auto-sleep uses the touch inactivity delay. Check them in Home Assistant, or choose sensors under Activity sensors.'],
  ['No usable Home Assistant presence device (chosen_sources_missing); using the touch delay.', 'Home Assistant does not list any of the sensors you chose, so Auto-sleep uses the touch inactivity delay. Choose another sensor, or select Back to automatic.'],
  ['unknown_source_reason', 'Auto-sleep found no activity sensor it can use, so it uses the touch inactivity delay. Choose a sensor under Activity sensors.'],
]) {
  browserTest(`Auto-sleep explains ${detail} in the inline history warning`, async (t) => {
    let historyCalls = 0;
    const harness = await startHarness((path) => {
      if (path === '/api/v1/config/schema') return json([
        { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
      ]);
      if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio' || path === '/api/v1/proximity') return json({ present: false });
      if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
      if (path === '/api/v1/auto-sleep') return json({
        enabled: true, available: false, phase: 'no_credible_sources', reason: 'no_credible_sources',
        detail, area_name: 'Office', source_count: 0, discovered_source_count: 0,
      });
      if (path === '/api/v1/auto-sleep/history') { historyCalls++; return json({ available: false }); }
      return json({});
    });
    const browser = await chromium.launch({ executablePath: chrome, headless: true });
    const page = await browser.newPage({ viewport: { width: 480, height: 800 } });
    page.setDefaultTimeout(2_000);
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
    const line = page.locator('#auto-sleep-history-message');
    await line.locator('.notice-pill').waitFor();
    assert.equal(await line.locator('.notice-pill').textContent(), 'Warning');
    assert.equal(await line.locator('.notice-detail').textContent(), message);
    assert.equal(await line.getAttribute('role'), 'status');
    assert.equal(await line.getAttribute('aria-live'), 'polite');
    assert.equal(await page.locator('#auto-sleep-status').count(), 1);
    assert.equal(await page.locator('#auto-sleep-chart').count(), 1);
    assert.equal(await page.locator('.auto-sleep-lane.source').count(), 0);
    assert.equal(historyCalls, 0);
  });
}

browserTest('Auto-sleep blank-Area discovery failure is terminal without cold-chart reflow', async (t) => {
  let statusCalls = 0;
  let historyCalls = 0;
  const terminal = {
    enabled: true, available: false, phase: 'discovery_failed', reason: 'discovery_failed',
    detail: 'registry_projection', area_name: '', source_count: 0, discovered_source_count: 0,
  };
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness(async (path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({
      settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true },
    });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/home-dashboards') return json({ items: [], default: {} });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      // If a faulty readiness loop starts, retain its Loading state long enough for a frame sample.
      if (statusCalls > 2) await new Promise((resolve) => setTimeout(resolve, 300));
      return json(terminal);
    }
    if (path === '/api/v1/auto-sleep/history') { historyCalls++; return json({ available: false, detail: 'runtime_unavailable' }); }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 800 } });
  page.setDefaultTimeout(3_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  await page.getByText('This panel could not work out which activity sensors to use, so Auto-sleep is paused. Turn Auto-sleep off and on again.').waitFor();
  assert.equal(statusCalls, 2);

  const panel = await page.locator('#auto-sleep-status').elementHandle();
  const chart = await page.locator('#auto-sleep-chart').elementHandle();
  const content = await page.locator('.auto-sleep-chart-content').elementHandle();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  await page.evaluate(() => {
    window.__autoSleepColdSamples = [];
    window.__autoSleepSummaryMutations = 0;
    new MutationObserver(() => { window.__autoSleepSummaryMutations++; })
      .observe(document.querySelector('#auto-sleep-summary'), { childList: true, characterData: true, subtree: true });
    function sample() {
      const activity = document.querySelector('#auto-sleep-status').getBoundingClientRect();
      const chartBox = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
      const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
      window.__autoSleepColdSamples.push({ panelHeight: activity.height, chartHeight: chartBox.height, systemY: system.y });
      window.__autoSleepColdFrame = requestAnimationFrame(sample);
    }
    window.__autoSleepColdFrame = requestAnimationFrame(sample);
  });
  await page.waitForTimeout(1_600);
  const observed = await page.evaluate(() => {
    cancelAnimationFrame(window.__autoSleepColdFrame);
    const ranges = {};
    for (const key of ['panelHeight', 'chartHeight', 'systemY']) {
      const values = window.__autoSleepColdSamples.map((sample) => sample[key]);
      ranges[key] = Math.max(...values) - Math.min(...values);
    }
    return { ranges, summaryMutations: window.__autoSleepSummaryMutations };
  });

  assert.equal(statusCalls, 2);
  assert.equal(historyCalls, 0);
  assert.equal(observed.summaryMutations, 0);
  assert.ok(Object.values(observed.ranges).every((range) => range <= 0.5), JSON.stringify(observed.ranges));
  assert.equal(await panel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await chart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await content.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-content')), true);
  assert.equal(await snapshot.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-snapshot')), true);
  assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
  assert.equal(await page.locator('.auto-sleep-empty').textContent(), 'No replay data');
});

browserTest('Auto-sleep blank-Area transport failure recovers without retry reflow', async (t) => {
  let statusCalls = 0;
  let historyCalls = 0;
  const recoveredStatus = deferred();
  const transportFailure = {
    enabled: true, available: false, phase: 'discovery_failed', reason: 'discovery_failed',
    detail: 'registry_transport', area_name: '', source_count: 0, discovered_source_count: 0,
  };
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({
      settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true },
    });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/home-dashboards') return json({ items: [], default: {} });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      return statusCalls <= 2 ? json(transportFailure) : recoveredStatus.promise;
    }
    if (path === '/api/v1/auto-sleep/history') { historyCalls++; return json(autoSleepHistory({ hours: 24 })); }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 800 } });
  page.setDefaultTimeout(7_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  for (let attempt = 0; attempt < 40 && statusCalls < 2; attempt++) await page.waitForTimeout(25);
  assert.equal(statusCalls, 2);
  const settledSummary = await page.locator('#auto-sleep-summary').textContent();

  await page.evaluate(() => {
    window.__autoSleepTransportSamples = [];
    window.__autoSleepTransportSummaryMutations = 0;
    new MutationObserver(() => { window.__autoSleepTransportSummaryMutations++; })
      .observe(document.querySelector('#auto-sleep-summary'), { childList: true, characterData: true, subtree: true });
    function sample() {
      const activity = document.querySelector('#auto-sleep-status').getBoundingClientRect();
      const chartBox = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
      const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
      window.__autoSleepTransportSamples.push({ panelHeight: activity.height, chartHeight: chartBox.height, systemY: system.y });
      window.__autoSleepTransportFrame = requestAnimationFrame(sample);
    }
    window.__autoSleepTransportFrame = requestAnimationFrame(sample);
  });
  for (let attempt = 0; attempt < 120 && statusCalls < 3; attempt++) await page.waitForTimeout(50);
  assert.equal(statusCalls, 3);
  const observed = await page.evaluate(() => {
    cancelAnimationFrame(window.__autoSleepTransportFrame);
    const ranges = {};
    for (const key of ['panelHeight', 'chartHeight', 'systemY']) {
      const values = window.__autoSleepTransportSamples.map((sample) => sample[key]);
      ranges[key] = Math.max(...values) - Math.min(...values);
    }
    return { ranges, summaryMutations: window.__autoSleepTransportSummaryMutations };
  });
  assert.equal(await page.locator('#auto-sleep-summary').textContent(), settledSummary);
  assert.equal(observed.summaryMutations, 0);
  assert.ok(Object.values(observed.ranges).every((range) => range <= 0.5), JSON.stringify(observed.ranges));
  assert.equal(historyCalls, 0);

  recoveredStatus.resolve(json({
    enabled: true, available: true, phase: 'live', reason: 'clear', area_name: 'Office', source_count: 1,
  }));
  await page.locator('.auto-sleep-lane.source').waitFor();
  assert.equal(statusCalls, 3);
  assert.equal(historyCalls, 1);
  assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
});

browserTest('Auto-sleep case-equivalent Area settles despite a late stale retry', async (t) => {
  let statusCalls = 0;
  let historyCalls = 0;
  let assignedArea = 'Office';
  const staleRetry = deferred();
  const transportFailure = {
    enabled: true, available: false, phase: 'discovery_failed', reason: 'discovery_failed',
    detail: 'registry_transport', area_name: '', source_count: 0, discovered_source_count: 0,
  };
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({
      settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true },
    });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/home-dashboards') return json({ items: [], default: {} });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: assignedArea });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      if (statusCalls <= 2) return json(transportFailure);
      if (statusCalls === 3) return staleRetry.promise;
      return json({ enabled: true, available: true, phase: 'live', area_name: ' studio ', source_count: 1 });
    }
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      return json(autoSleepHistory({ hours: 24, areaName: 'STUDIO' }));
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 480, height: 800 } });
  page.setDefaultTimeout(7_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  for (let attempt = 0; attempt < 140 && statusCalls < 3; attempt++) await page.waitForTimeout(50);
  assert.equal(statusCalls, 3);

  assignedArea = 'Studio';
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Studio', { exact: true }).waitFor();
  await page.locator('.auto-sleep-lane.source').waitFor();
  assert.equal(statusCalls, 4);
  assert.equal(historyCalls, 1);
  const settledSummary = await page.locator('#auto-sleep-summary').textContent();

  staleRetry.resolve(json({
    enabled: true, available: false, phase: 'discovery_failed', reason: 'discovery_failed',
    detail: 'registry_projection', area_name: 'Garage', source_count: 0,
  }));
  await page.waitForTimeout(300);
  assert.equal(statusCalls, 4);
  assert.equal(historyCalls, 1);
  assert.equal(await page.locator('#auto-sleep-summary').textContent(), settledSummary);
  assert.equal(await page.locator('.auto-sleep-lane.source').count(), 1);
  assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
});

browserTest('Auto-sleep retains chart geometry and swaps a refreshed source snapshot atomically', async (t) => {
  const sourcePost = deferred();
  const refreshedHistory = deferred();
  const homeDashboards = deferred();
  let historyCalls = 0;
  const requestedHistoryHours = [];
  let sourcePosts = 0;
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness((path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/home-dashboards') return homeDashboards.promise;
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') return json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 });
    if (path === '/api/v1/auto-sleep/source' && request.method === 'POST') { sourcePosts++; return sourcePost.promise; }
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      requestedHistoryHours.push(new URL(request.url, 'http://panel.test').searchParams.get('hours'));
      if (historyCalls === 1) return json(autoSleepHistory({ hours: 24, laneCount: 20 }));
      if (historyCalls === 2) return refreshedHistory.promise;
      return json({ detail: 'terminal' }, 409);
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 1000, height: 800 } });
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  const sourceRow = page.locator('.auto-sleep-lane.source').first();
  await sourceRow.waitFor();
  assert.equal(requestedHistoryHours[0], '24');
  assert.equal(await page.getByRole('button', { name: '24h' }).getAttribute('aria-pressed'), 'true');

  const label = sourceRow.locator('.auto-sleep-label');
  const track = sourceRow.locator('.auto-sleep-track');
  assert.equal(await label.getAttribute('title'), 'Office ceiling motion');
  assert.equal(await track.getAttribute('title'), 'Click to suppress this source');
  assert.equal(await sourceRow.getAttribute('title'), null);
  assert.equal(await sourceRow.locator('.auto-sleep-interval').getAttribute('title'), null);
  const oldPanel = await page.locator('#auto-sleep-status').elementHandle();
  const oldAutoSleepCard = await page.locator('[data-config-group="Auto-sleep"]').elementHandle();
  const oldChart = await page.locator('#auto-sleep-chart').elementHandle();
  const oldContent = await page.locator('.auto-sleep-chart-content').elementHandle();
  const oldSnapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const oldScroll = await page.locator('.auto-sleep-source-scroll').elementHandle();
  await sourceRow.focus();
  await oldScroll.evaluate((node) => { node.scrollTop = 75; });
  const beforePageY = await page.evaluate(() => {
    document.body.style.minHeight = '2000px';
    window.scrollTo(0, 400);
    return window.pageYOffset;
  });
  const before = await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  });
  await page.evaluate(() => {
    const card = document.querySelector('[data-config-group="Auto-sleep"]');
    const panel = document.querySelector('#auto-sleep-status');
    const overlay = document.querySelector('.auto-sleep-loading-overlay');
    window.__autoSleepVisualMutations = { cardRemoved: 0, hiddenAncestor: 0, overlayShown: 0 };
    new MutationObserver((records) => {
      records.forEach((record) => {
        Array.from(record.removedNodes).forEach((node) => {
          if (node === card || node.nodeType === 1 && node.contains(card)) window.__autoSleepVisualMutations.cardRemoved++;
        });
        Array.from(record.addedNodes).forEach((node) => {
          if (node === panel && record.target.nodeType === 1 && record.target.closest('[hidden]')) {
            window.__autoSleepVisualMutations.hiddenAncestor++;
          }
        });
        if (record.type === 'attributes' && record.target === overlay && record.oldValue !== null) {
          window.__autoSleepVisualMutations.overlayShown++;
        }
      });
    }).observe(document.body, {
      childList: true, subtree: true, attributes: true, attributeFilter: ['hidden'], attributeOldValue: true,
    });
  });

  await sourceRow.press('Enter');
  const overlay = page.locator('.auto-sleep-loading-overlay');
  await overlay.waitFor({ state: 'hidden' });
  assert.equal(await page.locator('.auto-sleep-lane.source').count(), 20);
  assert.equal(await sourceRow.getAttribute('aria-disabled'), 'true');
  assert.equal(await page.locator('#auto-sleep-history-message').textContent(), 'Refreshing activity history…');
  assert.equal(await page.getByRole('button', { name: '24h' }).getAttribute('aria-disabled'), 'true');
  assert.equal(await page.getByRole('button', { name: '24h' }).evaluate((button) => button.disabled), false);
  assert.equal(await oldSnapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await oldScroll.evaluate((node) => node.isConnected && node.scrollTop), 75);
  assert.equal(await sourceRow.evaluate((node) => document.activeElement === node), true);
  assert.equal(await page.evaluate(() => window.pageYOffset), beforePageY);
  const duringPost = await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  });
  assert.deepEqual(duringPost, before);

  // An unrelated asynchronous Configure probe may rebuild other cards while the source update is
  // pending. The settled Auto-sleep card must stay rendered and unchanged throughout that work.
  homeDashboards.resolve(json({ queried: true, items: [{ path: 'overview', title: 'Overview', group: 'dashboard' }], default: {} }));
  await page.waitForTimeout(50);
  assert.equal(await oldAutoSleepCard.evaluate((node) => node.isConnected && node === document.querySelector('[data-config-group="Auto-sleep"]')), true);
  assert.equal(await oldPanel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await oldChart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await oldContent.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-content')), true);
  assert.equal(await oldSnapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await oldScroll.evaluate((node) => node.isConnected && node.scrollTop), 75);
  assert.equal(await sourceRow.evaluate((node) => document.activeElement === node), true);
  assert.equal(await page.evaluate(() => window.pageYOffset), beforePageY);
  assert.deepEqual(await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  }), before);
  assert.deepEqual(await page.evaluate(() => window.__autoSleepVisualMutations), {
    cardRemoved: 0,
    hiddenAncestor: 0,
    overlayShown: 0,
  });

  sourcePost.resolve(json({ updated: true }));
  for (let attempt = 0; attempt < 20 && historyCalls < 2; attempt++) await page.waitForTimeout(25);
  assert.equal(historyCalls, 2);
  await sourceRow.press('Enter');
  await page.waitForTimeout(50);
  assert.equal(sourcePosts, 1);
  assert.equal(await sourceRow.getAttribute('aria-disabled'), 'true');
  assert.equal(await page.locator('.auto-sleep-lane.source').count(), 20);
  assert.equal(await oldSnapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await oldScroll.evaluate((node) => node.isConnected && node.scrollTop), 75);
  assert.equal(await sourceRow.evaluate((node) => document.activeElement === node), true);
  assert.deepEqual(await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  }), before);

  refreshedHistory.resolve(json(autoSleepHistory({ included: false, hours: 24, laneCount: 20 })));
  await overlay.waitFor({ state: 'hidden' });
  await page.getByText('Office ceiling motion · Suppressed').waitFor();
  assert.equal(await page.locator('#auto-sleep-history-message').textContent(), '');
  assert.deepEqual(await page.evaluate(() => window.__autoSleepVisualMutations), {
    cardRemoved: 0,
    hiddenAncestor: 0,
    overlayShown: 0,
  });
  assert.equal(await oldSnapshot.evaluate((node) => node.isConnected), false);
  assert.equal(await page.locator('.auto-sleep-lane.source').first().getAttribute('aria-disabled'), 'false');
  assert.equal(await page.locator('.auto-sleep-track').nth(1).getAttribute('title'), 'Click to include this source');

  await page.getByRole('button', { name: '6h' }).click();
  await page.getByText('The panel refused to show this activity history. Auto-sleep is not affected. Reload this page to try again. Code: not_commandable').waitFor();
  assert.equal(await page.locator('.auto-sleep-lane.source').count(), 20);
  assert.equal(requestedHistoryHours.at(-1), '6');
  assert.equal(await page.getByRole('button', { name: '24h' }).getAttribute('aria-pressed'), 'true');
});

browserTest('Auto-sleep status changes cannot move a settled chart', async (t) => {
  let statusCalls = 0;
  let historyCalls = 0;
  const replacementHistory = deferred();
  const replacementRequested = deferred();
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness((path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/config/discovery') return json({});
    if (path === '/api/v1/config/home-dashboards') return json({ queried: true, items: [], default: {} });
    if (path === '/api/v1/ha/oauth/status') return json({ phase: 'connected', display_name: 'Panel User' });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      return json({
        enabled: true, available: true, phase: 'live', area_name: 'Office', learned_lease_ms: 1_080_000,
        reason: statusCalls === 1 ? 'source_active' : 'all_sources_unavailable',
        source_count: statusCalls === 1 ? 1 : 64,
        manual_suppression: statusCalls === 1,
      });
    }
    if (path === '/api/v1/auto-sleep/source' && request.method === 'POST') return json({ updated: true });
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      if (historyCalls === 1) return json(autoSleepHistory({ hours: 24 }));
      replacementRequested.resolve();
      return replacementHistory.promise;
    }
  }, configureVisualFixture);
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 1280, height: 800 } });
  page.setDefaultTimeout(5_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  const sourceRow = page.locator('.auto-sleep-lane.source').first();
  await sourceRow.waitFor();
  await page.addStyleTag({ content: ':root{font-size:24px!important}' });
  // The area check above the chart resolves independently. Its two-line placeholder
  // shrinks to one line at this text size, even when the chart already has sources.
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  await page.getByText('Reason: Source active', { exact: true }).waitFor();
  await page.evaluate(() => document.fonts.ready.then(() => undefined));

  const panel = await page.locator('#auto-sleep-status').elementHandle();
  const chart = await page.locator('#auto-sleep-chart').elementHandle();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  assert.equal(await page.locator('#auto-sleep-summary-announcement').textContent(),
    'Home Assistant Area: Office · Phase: Live · Reason: Source active · Learned delay: 18 min · Sources: 1 · Manual screen override: active');
  assert.deepEqual(await page.locator('.auto-sleep-summary-line').allTextContents(), [
    'Home Assistant Area: Office',
    'Phase: Live',
    'Reason: Source active',
    'Delay: 18 min · Sources: 1',
    'Manual override: active',
  ]);
  for (const index of [0, 1, 2, 3, 4]) {
    assert.equal(await page.locator('.auto-sleep-summary-line').nth(index).evaluate((line) => line.scrollWidth <= line.clientWidth + 1), true);
  }
  await page.evaluate(() => {
    const panelNode = document.querySelector('#auto-sleep-status');
    const summary = document.querySelector('#auto-sleep-summary');
    const chartNode = document.querySelector('#auto-sleep-chart');
    const system = document.querySelector('[data-config-group="System"]');
    const first = {
      summaryHeight: summary.getBoundingClientRect().height,
      chartY: chartNode.getBoundingClientRect().y,
      chartRelativeY: chartNode.getBoundingClientRect().y - panelNode.getBoundingClientRect().y,
      panelHeight: panelNode.getBoundingClientRect().height,
      systemY: system.getBoundingClientRect().y,
    };
    window.__autoSleepSummaryGeometry = { frames: 0, min: { ...first }, max: { ...first }, active: true };
    const sample = () => {
      const audit = window.__autoSleepSummaryGeometry;
      if (!audit.active) return;
      const panelBox = panelNode.getBoundingClientRect();
      const chartBox = chartNode.getBoundingClientRect();
      const values = {
        summaryHeight: summary.getBoundingClientRect().height,
        chartY: chartBox.y,
        chartRelativeY: chartBox.y - panelBox.y,
        panelHeight: panelBox.height,
        systemY: system.getBoundingClientRect().y,
      };
      audit.frames++;
      Object.keys(values).forEach((key) => {
        audit.min[key] = Math.min(audit.min[key], values[key]);
        audit.max[key] = Math.max(audit.max[key], values[key]);
      });
      requestAnimationFrame(sample);
    };
    requestAnimationFrame(sample);
  });

  await page.waitForFunction(() => window.__autoSleepSummaryGeometry.frames >= 2);
  await Promise.all([
    page.waitForRequest((req) => new URL(req.url()).pathname === '/api/v1/auto-sleep/history'),
    sourceRow.press('Enter'),
  ]);
  // The browser reports a request once it is sent, which can be before the server has counted it.
  await replacementRequested.promise;
  await page.waitForFunction(() => document.querySelector('#auto-sleep-summary').textContent.includes('All sources unavailable'));
  assert.equal(historyCalls, 2);
  // Keep sampling through two paints of the changed status, even on a slow compositor.
  const changed = await page.evaluate(() => window.__autoSleepSummaryGeometry.frames);
  await page.waitForFunction((start) => window.__autoSleepSummaryGeometry.frames >= start + 2, changed);
  await page.evaluate(() => { window.__autoSleepSummaryGeometry.active = false; });

  assert.equal(await page.locator('#auto-sleep-summary-announcement').textContent(),
    'Home Assistant Area: Office · Phase: Live · Reason: All sources unavailable · Learned delay: 18 min · Sources: 64 · Manual screen override: inactive');
  assert.deepEqual(await page.locator('.auto-sleep-summary-line').allTextContents(), [
    'Home Assistant Area: Office',
    'Phase: Live',
    'Reason: All sources unavailable',
    'Delay: 18 min · Sources: 64',
    'Manual override: inactive',
  ]);
  for (const index of [0, 1, 2, 3, 4]) {
    assert.equal(await page.locator('.auto-sleep-summary-line').nth(index).evaluate((line) => line.scrollWidth <= line.clientWidth + 1), true);
  }
  assert.equal(await panel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await chart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await snapshot.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-snapshot')), true);
  assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
  const geometry = await page.evaluate(() => window.__autoSleepSummaryGeometry);
  assert.ok(geometry.frames >= 4, `expected continuous frame samples, got ${geometry.frames}`);
  Object.keys(geometry.min).forEach((key) => {
    assert.ok(geometry.max[key] - geometry.min[key] <= 0.5,
      `${key} moved by ${geometry.max[key] - geometry.min[key]}px`);
  });
  await page.setViewportSize({ width: 320, height: 800 });
  await page.waitForFunction(() => window.innerWidth === 320);
  for (const index of [0, 1, 2, 3, 4]) {
    assert.equal(await page.locator('.auto-sleep-summary-line').nth(index).evaluate((line) => line.scrollWidth <= line.clientWidth + 1), true);
  }
});

browserTest('Auto-sleep restores its cached chart synchronously when disabled and re-enabled', async (t) => {
  let enabled = true;
  let statusCalls = 0;
  const reenabledStatus = deferred();
  const reenabledHistory = deferred();
  let historyCalls = 0;
  const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
  const harness = await startHarness((path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') {
      if (request.method === 'POST') { enabled = !enabled; return json({}); }
      return json({ settings: { auto_sleep: String(enabled) }, ha_expose: {}, ha_auth: { configured: true } });
    }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      return statusCalls === 1 ? json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 }) : reenabledStatus.promise;
    }
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      return historyCalls === 1 ? json(autoSleepHistory()) : reenabledHistory.promise;
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 1000, height: 800 } });
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.locator('.auto-sleep-lane.source').waitFor();

  await page.locator('#cfg-auto_sleep [role=switch]').click();
  await page.locator('#auto-sleep-status').waitFor({ state: 'detached' });
  await page.getByText('Home Assistant Area: Office').waitFor();

  await page.evaluate(() => {
    window.__autoSleepInsertionBusy = [];
    new MutationObserver(() => {
      const chart = document.querySelector('#auto-sleep-chart');
      if (chart && !window.__autoSleepInsertionBusy.length) {
        window.__autoSleepInsertionBusy.push({
          busy: chart.getAttribute('aria-busy'),
          overlayHidden: chart.querySelector('.auto-sleep-loading-overlay').hidden,
        });
      }
    }).observe(document.querySelector('#cfg-groups'), { childList: true, subtree: true });
  });
  await page.locator('#cfg-auto_sleep [role=switch]').click();
  const chart = page.locator('#auto-sleep-chart');
  await chart.waitFor();
  await chart.locator('.auto-sleep-lane.source').waitFor();
  await chart.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  assert.deepEqual(await page.evaluate(() => window.__autoSleepInsertionBusy[0]), { busy: 'false', overlayHidden: true });
  await page.waitForFunction(() => document.querySelector('#auto-sleep-chart')?.getAttribute('aria-busy') === 'true');
  assert.equal(await chart.locator('.auto-sleep-loading-overlay').isVisible(), false);
  const stableGeometry = await page.evaluate(() => {
    const panelBox = document.querySelector('#auto-sleep-status').getBoundingClientRect();
    const summaryBox = document.querySelector('#auto-sleep-summary').getBoundingClientRect();
    const chartBox = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    return {
      summaryHeight: summaryBox.height, chartRelativeY: chartBox.y - panelBox.y,
      panelHeight: panelBox.height, chartHeight: chartBox.height, legendY: legend.y,
    };
  });
  await page.waitForTimeout(250);
  assert.deepEqual(await page.evaluate(() => {
    const panelBox = document.querySelector('#auto-sleep-status').getBoundingClientRect();
    const summaryBox = document.querySelector('#auto-sleep-summary').getBoundingClientRect();
    const chartBox = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    return {
      summaryHeight: summaryBox.height, chartRelativeY: chartBox.y - panelBox.y,
      panelHeight: panelBox.height, chartHeight: chartBox.height, legendY: legend.y,
    };
  }), stableGeometry);
  assert.equal(await chart.locator('.auto-sleep-loading-overlay').count(), 1);

  reenabledStatus.resolve(json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 }));
  for (let attempt = 0; attempt < 20 && historyCalls < 2; attempt++) await page.waitForTimeout(25);
  assert.equal(historyCalls, 2);
  assert.deepEqual(await page.evaluate(() => {
    const panelBox = document.querySelector('#auto-sleep-status').getBoundingClientRect();
    const summaryBox = document.querySelector('#auto-sleep-summary').getBoundingClientRect();
    const chartBox = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    return {
      summaryHeight: summaryBox.height, chartRelativeY: chartBox.y - panelBox.y,
      panelHeight: panelBox.height, chartHeight: chartBox.height, legendY: legend.y,
    };
  }), stableGeometry);
  reenabledHistory.resolve(json(autoSleepHistory({ label: 'Office ceiling motion refreshed' })));
  await chart.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  await page.getByText('Office ceiling motion refreshed').waitFor();
});

browserTest('Auto-sleep source failure keeps the exact focused and scrolled chart snapshot', async (t) => {
  const failedSourcePost = deferred();
  const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
  const harness = await startHarness((path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
    if (path === '/api/v1/auto-sleep') return json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 20 });
    if (path === '/api/v1/auto-sleep/history') return json(autoSleepHistory({ laneCount: 20 }));
    if (path === '/api/v1/auto-sleep/source' && request.method === 'POST') return failedSourcePost.promise;
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage({ viewport: { width: 1000, height: 800 } });
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  const row = page.locator('.auto-sleep-lane.source').first();
  await row.waitFor();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const scroll = await page.locator('.auto-sleep-source-scroll').elementHandle();
  await row.focus();
  await scroll.evaluate((node) => { node.scrollTop = 61; });
  await row.press('Enter');
  await page.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  assert.equal(await page.locator('#auto-sleep-chart').getAttribute('aria-busy'), 'true');
  failedSourcePost.resolve(json({ error: 'failed' }, 500));
  await page.getByText('The panel did not confirm this change, so it may not be saved. Check that the panel is on and connected, then check this setting and change it again if needed.').waitFor();
  await page.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  assert.equal(await snapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await scroll.evaluate((node) => node.isConnected && node.scrollTop), 61);
  assert.equal(await row.evaluate((node) => document.activeElement === node), true);
});

for (const engine of ['Chromium', 'WebKit']) {
  browserTest(`Auto-sleep keeps a pressed activity source while refreshed history arrives in ${engine}`, async (t) => {
    let historyCalls = 0;
    const refreshed = deferred();
    const posts = [];
    const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
    const harness = await startHarness(async (path, request) => {
      if (path === '/api/v1/config/schema') return json(schema);
      if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio') return json({ present: false });
      if (path === '/api/v1/proximity') return json({ present: false });
      if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: 'Office' });
      if (path === '/api/v1/auto-sleep') return json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 });
      if (path === '/api/v1/auto-sleep/history') return ++historyCalls === 1 ? json(autoSleepHistory()) : refreshed.promise;
      if (path === '/api/v1/auto-sleep/source' && request.method === 'POST') { posts.push(await requestBody(request)); return json({ updated: true }); }
    });
    const browser = await (engine === 'WebKit' ? webkit.launch({ headless: true }) : chromium.launch({ executablePath: chrome, headless: true }));
    const page = await browser.newPage();
    page.setDefaultTimeout(2_000);
    t.after(async () => { refreshed.resolve(json({})); await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
    await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
    const row = page.locator('.auto-sleep-lane.source').first();
    await row.waitFor();
    await page.waitForFunction(() => !window.ConfigurePage.autoSleepHistoryLoading && !window.ConfigurePage.autoSleepLoading);
    await page.evaluate(() => window.ConfigurePage.loadAutoSleepData());
    for (let attempt = 0; attempt < 40 && historyCalls < 2; attempt++) await page.waitForTimeout(25);
    assert.equal(historyCalls, 2);
    await row.hover();
    await page.mouse.down();
    refreshed.resolve(json(autoSleepHistory({ label: 'Office motion refreshed' })));
    await page.waitForFunction(() => !window.ConfigurePage.autoSleepHistoryLoading);
    const sent = page.waitForResponse('**/auto-sleep/source');
    await page.mouse.up();
    await sent;
    await page.getByText('Office motion refreshed').first().waitFor();
    assert.equal(posts.length, 1);
  });
}

for (const staleSourceOutcome of ['success', 'failure']) {
  browserTest(`Auto-sleep ignores stale source ${staleSourceOutcome} after an Area transition`, async (t) => {
    let areaName = 'Office';
    let statusCalls = 0;
    let historyCalls = 0;
    const sourcePost = deferred();
    const studioStatus = deferred();
    const studioHistory = deferred();
    const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
    const harness = await startHarness((path, request) => {
      if (path === '/api/v1/config/schema') return json(schema);
      if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
      if (path === '/api/v1/apps') return json({ apps: [] });
      if (path === '/api/v1/radio') return json({ present: false });
      if (path === '/api/v1/proximity') return json({ present: false });
      if (path === '/api/v1/auto-sleep/prerequisite') return json({ eligible: true, phase: 'assigned', area_name: areaName });
      if (path === '/api/v1/auto-sleep') {
        statusCalls++;
        return statusCalls === 1
          ? json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 1 })
          : studioStatus.promise;
      }
      if (path === '/api/v1/auto-sleep/history') {
        historyCalls++;
        return historyCalls === 1 ? json(autoSleepHistory()) : studioHistory.promise;
      }
      if (path === '/api/v1/auto-sleep/source' && request.method === 'POST') return sourcePost.promise;
    });
    const browser = await chromium.launch({ executablePath: chrome, headless: true });
    const page = await browser.newPage();
    page.setDefaultTimeout(2_000);
    t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
    await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
    const row = page.locator('.auto-sleep-lane.source').first();
    await row.waitFor();
    await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
    const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
    await row.press('Enter');
    await page.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
    assert.equal(await page.locator('#auto-sleep-chart').getAttribute('aria-busy'), 'true');

    areaName = 'Studio';
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Studio', { exact: true }).waitFor();
    for (let attempt = 0; attempt < 20 && statusCalls < 2; attempt++) await page.waitForTimeout(25);
    assert.equal(statusCalls, 2);
    sourcePost.resolve(staleSourceOutcome === 'success' ? json({ updated: true }) : json({ error: 'failed' }, 500));
    await page.waitForTimeout(100);
    assert.equal(statusCalls, 2);
    assert.equal(historyCalls, 1);
    assert.equal(await snapshot.evaluate((node) => node.isConnected), true);
    assert.equal(await page.locator('.auto-sleep-loading-overlay').isVisible(), false);
    assert.equal(await page.getByText(/Could not update this activity source/).count(), 0);

    studioStatus.resolve(json({ enabled: true, available: true, phase: 'live', area_name: 'Studio', source_count: 1 }));
    for (let attempt = 0; attempt < 20 && historyCalls < 2; attempt++) await page.waitForTimeout(25);
    studioHistory.resolve(json(autoSleepHistory({ label: 'Studio motion', areaName: 'Studio' })));
    await page.getByText('Studio motion').waitFor();
  });
}

browserTest('Auto-sleep replaces stale startup history when the first Area prerequisite arrives', async (t) => {
  const prerequisite = deferred();
  let statusCalls = 0;
  let historyCalls = 0;
  const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return prerequisite.promise;
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      return json({ enabled: true, available: true, phase: 'live', area_name: statusCalls === 1 ? 'Area A' : 'Area B', source_count: 1 });
    }
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      return json(autoSleepHistory({ label: historyCalls === 1 ? 'Area A motion' : 'Area B motion', areaName: historyCalls === 1 ? 'Area A' : 'Area B' }));
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.getByText('Area A motion').waitFor();
  const staleSnapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();

  prerequisite.resolve(json({ eligible: true, phase: 'assigned', area_name: 'Area B' }));
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area B', { exact: true }).waitFor();
  await page.getByText('Area B motion').waitFor();
  assert.equal(statusCalls, 2);
  assert.equal(historyCalls, 2);
  assert.equal(await staleSnapshot.evaluate((node) => node.isConnected), false);
  assert.equal(await page.getByText('Area A motion').count(), 0);
});

browserTest('Auto-sleep Area refresh retains A until B is complete and stays on without an Area, without losing edits', async (t) => {
  let areaName = 'Area A';
  let statusCalls = 0;
  let historyCalls = 0;
  const areaBHistory = deferred();
  const schema = [
    { key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true },
    { key: 'friendly_name', label: 'Panel name', group: 'System', type: 'STRING', available: true },
  ];
  const harness = await startHarness((path) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config') return json({ settings: { auto_sleep: 'true', friendly_name: 'Panel' }, ha_expose: {}, ha_auth: { configured: true } });
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return areaName
      ? json({ eligible: true, phase: 'assigned', area_name: areaName })
      : json({ eligible: false, phase: 'unassigned', area_name: null });
    if (path === '/api/v1/auto-sleep') {
      statusCalls++;
      if (!areaName) return json(touchFallbackStatus());
      return json({ enabled: true, available: true, phase: 'live', area_name: statusCalls <= 2 ? 'Area A' : 'Area B', source_count: 1 });
    }
    if (path === '/api/v1/auto-sleep/history') {
      historyCalls++;
      if (historyCalls <= 2) return json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' }));
      return areaBHistory.promise;
    }
  });
  const browser = await chromium.launch({ executablePath: chrome, headless: true });
  const page = await browser.newPage();
  page.setDefaultTimeout(2_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  await page.getByText('Area A motion').waitFor();
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area A', { exact: true }).waitFor();
  const areaAPanel = await page.locator('#auto-sleep-status').elementHandle();
  const areaAChart = await page.locator('#auto-sleep-chart').elementHandle();
  const areaAContent = await page.locator('.auto-sleep-chart-content').elementHandle();
  const areaASnapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const beforeAreaChange = await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  });

  areaName = 'Area B';
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area B', { exact: true }).waitFor();
  assert.equal(statusCalls, 2);
  await page.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  assert.equal(await page.locator('#auto-sleep-chart').getAttribute('aria-busy'), 'true');
  assert.equal(await areaAPanel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await areaAChart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await areaAContent.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-content')), true);
  assert.equal(await areaASnapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await page.getByText('Area A motion').count(), 1);
  assert.deepEqual(await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  }), beforeAreaChange);
  assert.equal(historyCalls, 1);
  for (let attempt = 0; attempt < 80 && historyCalls < 2; attempt++) await page.waitForTimeout(25);
  assert.equal(historyCalls, 2);
  assert.equal(await areaASnapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await page.getByText('Area A motion').count(), 1);
  for (let attempt = 0; attempt < 240 && historyCalls < 3; attempt++) await page.waitForTimeout(25);
  assert.equal(historyCalls, 3);
  areaBHistory.resolve(json(autoSleepHistory({ label: 'Area B motion', areaName: 'Area B' })));
  await page.getByText('Area B motion').waitFor();
  await page.locator('.auto-sleep-loading-overlay').waitFor({ state: 'hidden' });
  assert.equal(await areaASnapshot.evaluate((node) => node.isConnected), false);
  assert.equal(await areaAPanel.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-status')), true);
  assert.equal(await areaAChart.evaluate((node) => node.isConnected && node === document.querySelector('#auto-sleep-chart')), true);
  assert.equal(await areaAContent.evaluate((node) => node.isConnected && node === document.querySelector('.auto-sleep-chart-content')), true);
  assert.deepEqual(await page.evaluate(() => {
    const chart = document.querySelector('#auto-sleep-chart').getBoundingClientRect();
    const legend = document.querySelector('.auto-sleep-legend').getBoundingClientRect();
    const system = document.querySelector('[data-config-group="System"]').getBoundingClientRect();
    return { height: chart.height, legendY: legend.y, systemY: system.y };
  }), beforeAreaChange);

  await page.locator('#cfg-friendly_name input').fill('Uncommitted panel name');
  areaName = null;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.getByText('Auto-sleep is using the touch inactivity delay until this panel has a Home Assistant Area.').waitFor();
  const toggle = page.locator('#cfg-auto_sleep [role=switch]');
  await page.getByText('Assign this panel to a Home Assistant Area to calculate activity history.').waitFor();
  assert.equal(await page.getByText('Area B motion').count(), 0, 'the old Area’s activity is not shown as current');
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'false', 'the owner can still turn it off');
  assert.equal(await page.locator('#cfg-friendly_name input').inputValue(), 'Uncommitted panel name', 'the typed text stays in its field');
  assert.equal(await page.locator('#cfg-friendly_name input').evaluate((node) => node === document.activeElement), true);
});

// Without an Area the panel keeps Auto-sleep on and sleeps after the touch delay, its own touch the one source
// (AutoSleepController.installTouchInactivity).
function touchFallbackStatus() {
  return { enabled: true, available: true, phase: 'no_area', reason: 'no_presence_device', area_name: '', source_count: 1 };
}

// Each test supplies the panel’s Area check, status and history.
async function openAreaPage(t, answers, engine = 'Chromium') {
  const calls = { prerequisite: 0, status: 0, history: 0 };
  const settings = answers.settings ?? { auto_sleep: 'true' };
  const schema = [{ key: 'auto_sleep', label: 'Auto sleep', group: 'Behaviour', type: 'BOOL', available: true }];
  if ('ha_area' in settings) schema.push({ key: 'ha_area', label: 'Area in Home Assistant', group: 'Identity', type: 'STRING', picker: 'ha_area', available: true });
  const harness = await startHarness(async (path, request) => {
    if (path === '/api/v1/config/schema') return json(schema);
    if (path === '/api/v1/config/ha-area') return json({ editable: true, queried: true, areas: [{ name: 'Kitchen' }, { name: 'Studio' }] });
    if (path === '/api/v1/config') {
      if (request.method === 'POST' && answers.save) return answers.save(request);
      if (request.method === 'POST') for (const [key, value] of new URLSearchParams(await requestBody(request))) settings[key] = value;
      return json({ settings, ha_expose: {}, ha_auth: { configured: true } });
    }
    if (path === '/api/v1/apps') return json({ apps: [] });
    if (path === '/api/v1/radio') return json({ present: false });
    if (path === '/api/v1/proximity') return json({ present: false });
    if (path === '/api/v1/auto-sleep/prerequisite') return answers.prerequisite(++calls.prerequisite);
    if (path === '/api/v1/auto-sleep') return answers.status(++calls.status);
    if (path === '/api/v1/auto-sleep/history') return answers.history(++calls.history);
    return answers.other?.(path, request);
  });
  const browser = await (engine === 'Chromium' ? chromium.launch({ executablePath: chrome, headless: true }) : webkit.launch({ headless: true }));
  const page = await browser.newPage();
  page.setDefaultTimeout(5_000);
  t.after(async () => { await browser.close(); await new Promise((resolve) => harness.server.close(resolve)); });
  await page.goto(harness.url, { waitUntil: 'domcontentloaded', timeout: 5_000 });
  return {
    page, calls, settings,
    toggle: page.locator('#cfg-auto_sleep [role=switch]'),
    checkArea: () => page.evaluate(() => window.dispatchEvent(new Event('focus'))),
  };
}

const assigned = (area_name) => json({ eligible: true, phase: 'assigned', area_name });
const unassigned = () => json({ eligible: false, phase: 'unassigned', area_name: '' });
const live = (area_name) => json({ enabled: true, available: true, phase: 'live', reason: 'clear', area_name, source_count: 1 });
const painted = (page) => page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => setTimeout(resolve, 0))));
const NEEDS_AREA = 'Assign this panel to a Home Assistant Area to calculate activity history.';

browserTest('Auto-sleep drops activity loaded before the first Area check says the panel has no Area', async (t) => {
  const firstCheck = deferred();
  const { page, calls, toggle, checkArea } = await openAreaPage(t, {
    prerequisite: (call) => call === 1 ? firstCheck.promise : unassigned(),
    status: (call) => call === 1 ? live('Area A') : json(touchFallbackStatus()),
    history: () => json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' })),
  });
  await page.getByText('Area A motion').waitFor();

  firstCheck.resolve(unassigned());
  await page.getByText(NEEDS_AREA).waitFor();
  assert.equal(await page.getByText('Area A motion').count(), 0);
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'false');

  // A later check with the same answer has nothing left to clear or read again.
  const checked = page.waitForResponse((response) => response.url().endsWith('/auto-sleep/prerequisite'));
  await checkArea();
  await checked;
  await painted(page);
  assert.equal(calls.status, 2);
});

browserTest('Auto-sleep stops waiting for sensors that are not live, and looks again at the next Area check', async (t) => {
  let sensorsLive = false;
  const { page, calls, checkArea } = await openAreaPage(t, {
    prerequisite: () => assigned('Area A'),
    status: () => sensorsLive ? live('Area A') : json(touchFallbackStatus()),
    history: () => json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' })),
  });
  // The first retry can already be waiting on the real clock when the fake one is installed, so allow it a real second.
  const pass = async (until) => {
    for (let second = 0; second < 80 && !await page.getByText(until).count(); second++) {
      await page.clock.runFor(1_000);
      await page.waitForTimeout(50);
    }
    assert.ok(await page.getByText(until).count() > 0, until);
  };
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area A', { exact: true }).waitFor();
  await page.clock.install();
  await checkArea();
  await pass('Auto-sleep activity cannot be shown right now. Reload this page in a few minutes.');
  assert.equal(await page.getByText(NEEDS_AREA).count(), 0, 'the panel has an Area');
  const settledCalls = calls.status;
  await page.clock.runFor(30_000);
  await page.waitForTimeout(50);
  assert.equal(calls.status, settledCalls, 'nothing is polled once the wait has ended');

  // The next check waits again, so sensors that go live during it need no further check.
  await checkArea();
  for (let second = 0; second < 40 && calls.status < settledCalls + 2; second++) {
    await page.clock.runFor(1_000);
    await page.waitForTimeout(50);
  }
  assert.ok(calls.status >= settledCalls + 2, 'the check waits for the sensors again');
  assert.ok(await page.getByText('Auto-sleep activity cannot be shown right now. Reload this page in a few minutes.').count() > 0);
  sensorsLive = true;
  await pass('Area A motion');
});

browserTest('Auto-sleep keeps a failed source switch and its chart on screen when an Area check lands', async (t) => {
  const { page, calls, checkArea } = await openAreaPage(t, {
    prerequisite: () => assigned('Office'),
    status: () => json({ enabled: true, available: true, phase: 'live', area_name: 'Office', source_count: 20 }),
    history: () => json(autoSleepHistory({ laneCount: 20 })),
    other: (path) => path === '/api/v1/auto-sleep/source' ? json({ error: 'failed' }, 500) : undefined,
  });
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  const row = page.locator('.auto-sleep-lane.source').first();
  await row.waitFor();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const scroll = await page.locator('.auto-sleep-source-scroll').elementHandle();
  await row.focus();
  await scroll.evaluate((node) => { node.scrollTop = 61; });
  await row.press('Enter');
  const failure = page.getByText('The panel did not confirm this change, so it may not be saved. Check that the panel is on and connected, then check this setting and change it again if needed.');
  await failure.waitFor();
  const before = { ...calls };

  const checked = page.waitForResponse((response) => response.url().endsWith('/auto-sleep/prerequisite'));
  await checkArea();
  await checked;
  await page.waitForTimeout(300);
  assert.equal(await failure.count(), 1, 'the owner can still read why the switch failed');
  assert.equal(calls.status, before.status, 'the activity is on screen, so nothing is read again');
  assert.equal(calls.history, before.history);
  assert.equal(await snapshot.evaluate((node) => node.isConnected), true);
  assert.equal(await scroll.evaluate((node) => node.isConnected && node.scrollTop), 61);
  assert.equal(await row.evaluate((node) => document.activeElement === node), true);

  await page.getByRole('button', { name: '48h' }).click();
  await failure.waitFor({ state: 'detached' });
});

browserTest('Auto-sleep keeps a period that could not be read and the chart before it when an Area check lands', async (t) => {
  const { page, calls, checkArea } = await openAreaPage(t, {
    prerequisite: () => assigned('Office'),
    status: () => live('Office'),
    history: (call) => json(call === 1 ? autoSleepHistory() : { available: false, detail: 'history_limit' }),
  });
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
  await page.locator('.auto-sleep-lane.source').first().waitFor();
  await page.getByRole('button', { name: '48h' }).click();
  const reason = page.getByText('There is too much sensor history to draw this chart. Auto-sleep is not affected. Choose a shorter period, or fewer sensors under Activity sensors.');
  await reason.waitFor();
  await page.locator('#auto-sleep-chart[aria-busy=false]').waitFor();
  const snapshot = await page.locator('.auto-sleep-chart-snapshot').elementHandle();
  const before = { ...calls };
  const checked = page.waitForResponse((response) => response.url().endsWith('/auto-sleep/prerequisite'));
  await checkArea();
  await checked;
  await page.waitForTimeout(300);
  assert.equal(await reason.count(), 1);
  assert.deepEqual([calls.status, calls.history], [before.status, before.history]);
  assert.equal(await snapshot.evaluate((node) => node.isConnected), true);
});

const failed = (phase, detail = '') => json({ enabled: true, available: false, phase, detail, area_name: '', source_count: 0 });
for (const [what, status, history] of [
  ['its only sensor was unavailable', () => failed('no_credible_sources', 'insufficient_history')],
  ['finding its sensors failed', () => failed('discovery_failed', 'registry_projection')],
  ['Home Assistant refused the panel', () => failed('auth_failed')],
  ['its history was refused', () => live('Area A'), () => json({ available: false, detail: 'history_limit' })],
]) {
  browserTest(`Auto-sleep shows an Area’s activity at the next Area check after ${what}`, async (t) => {
    let recovered = false;
    let held = null;
    const { page, calls, checkArea } = await openAreaPage(t, {
      prerequisite: () => assigned('Area A'),
      // Hold the read that failed: the history where it was refused, otherwise the status.
      status: async () => { if (!history) await held?.promise; return recovered ? live('Area A') : status(); },
      history: async () => {
        await held?.promise;
        return !recovered && history ? history() : json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' }));
      },
    });
    await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area A', { exact: true }).waitFor();
    await page.locator('#auto-sleep-history-message .notice-detail').waitFor();
    await page.locator('#auto-sleep-chart[aria-busy=false]').waitFor();
    const before = calls.status;
    await checkArea();
    for (let attempt = 0; attempt < 200 && calls.status === before; attempt++) await page.waitForTimeout(25);
    await page.locator('#auto-sleep-history-message .notice-detail').waitFor();
    await page.waitForTimeout(1_500);
    assert.equal(calls.status, before + 1, 'one read for one check');

    // The reason stays readable for as long as the next read takes, and a second check does not start it again.
    const reason = await page.locator('#auto-sleep-history-message .notice-detail').textContent();
    recovered = true;
    held = deferred();
    await checkArea();
    for (let attempt = 0; attempt < 200 && calls.status === before + 1; attempt++) await page.waitForTimeout(25);
    if (history) for (let attempt = 0; attempt < 200 && calls.history < before + 2; attempt++) await page.waitForTimeout(25);
    const checked = page.waitForResponse((response) => response.url().endsWith('/auto-sleep/prerequisite'));
    await checkArea();
    await checked;
    await painted(page);
    assert.deepEqual(await page.locator('#auto-sleep-history-message .notice-detail').allTextContents(), [reason]);
    assert.equal(calls.status, before + 2);
    held.resolve();
    await page.getByText('Area A motion').waitFor();
    assert.equal(await page.locator('#auto-sleep-history-message .notice-detail').count(), 0);
  });
}

browserTest('Auto-sleep looks again for a new Area’s activity while the old Area’s chart is still shown', async (t) => {
  let area = 'Area A';
  let sensorsLive = true;
  const { page, checkArea } = await openAreaPage(t, {
    prerequisite: () => assigned(area),
    status: () => sensorsLive ? live(area) : failed('no_credible_sources', 'insufficient_history'),
    history: () => json(autoSleepHistory({ label: `${area} motion`, areaName: area })),
  });
  await page.getByText('Area A motion').waitFor();
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area A', { exact: true }).waitFor();
  area = 'Area B';
  sensorsLive = false;
  await checkArea();
  await page.locator('#auto-sleep-history-message .notice-detail').waitFor();
  sensorsLive = true;
  await checkArea();
  await page.getByText('Area B motion').waitFor();
});

browserTest('Auto-sleep keeps the reason on screen while the first Area check is answered', async (t) => {
  const firstCheck = deferred();
  const secondStatus = deferred();
  const thirdStatus = deferred();
  const { page, calls } = await openAreaPage(t, {
    prerequisite: () => firstCheck.promise,
    status: (call) => call === 1 ? failed('discovery_failed', 'registry_projection') : call === 2 ? secondStatus.promise : thirdStatus.promise,
    history: () => json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' })),
  });
  const reason = page.locator('#auto-sleep-history-message .notice-detail');
  await reason.waitFor();
  const text = await reason.textContent();
  firstCheck.resolve(assigned('Area A'));
  for (let attempt = 0; attempt < 200 && calls.status < 2; attempt++) await page.waitForTimeout(25);
  await painted(page);
  assert.deepEqual(await reason.allTextContents(), [text]);
  // Sensors that are still connecting are not activity yet.
  secondStatus.resolve(json({ enabled: true, available: false, phase: 'connecting', area_name: 'Area A', source_count: 1 }));
  for (let attempt = 0; attempt < 200 && calls.status < 3; attempt++) await page.waitForTimeout(25);
  assert.equal(calls.status, 3);
  assert.deepEqual(await reason.allTextContents(), [text]);
  thirdStatus.resolve(live('Area A'));
  await page.getByText('Area A motion').waitFor();
  assert.equal(await reason.count(), 0);
});

for (const engine of ['Chromium', 'WebKit']) {
  browserTest(`Auto-sleep follows a saved Area confirmed after the first check in ${engine}`, async (t) => {
    const settings = { auto_sleep: 'false', ha_area: '' };
    let requested;
    const { page, toggle } = await openAreaPage(t, {
      settings,
      save: async (request) => {
        requested = new URLSearchParams(await requestBody(request)).get('ha_area');
        return json({ status: 'saved', settings });
      },
      prerequisite: () => settings.ha_area ? assigned(settings.ha_area) : unassigned(),
    }, engine);
    const help = page.locator('#auto-sleep-prerequisite-status');
    await help.getByText(/^Assign this panel/).waitFor();
    const stale = page.waitForResponse((r) => r.url().endsWith('/auto-sleep/prerequisite'));
    await page.locator('#cfg-ha_area select').selectOption('Kitchen');
    assert.equal((await (await stale).json()).phase, 'unassigned');
    assert.equal(await toggle.getAttribute('aria-disabled'), 'true');
    // Home Assistant states the Area later through config/values. The picker already shows it.
    assert.equal(requested, 'Kitchen');
    settings.ha_area = requested;
    await help.getByText('Home Assistant Area: Kitchen').waitFor();
    assert.equal(await toggle.getAttribute('aria-disabled'), 'false');
  });

  for (const chosen of [false, true]) {
    browserTest(`Auto-sleep follows saved Area changes with ${chosen ? 'chosen' : 'automatic'} sensors in ${engine}`, async (t) => {
      const settings = { auto_sleep: 'false', ha_area: '' };
      const firstSave = deferred();
      const { page, toggle } = await openAreaPage(t, {
        settings,
        save: async (request) => {
          const area = new URLSearchParams(await requestBody(request)).get('ha_area');
          if (area === 'Studio') return json({ ok: false, error: 'ha-area-refused', message: 'Area move refused.' }, 409);
          if (area === 'Kitchen') await firstSave.promise;
          settings.ha_area = area;
          return json({ status: 'saved' });
        },
        prerequisite: () => settings.ha_area || chosen ? assigned(settings.ha_area) : unassigned(),
      }, engine);
      const picker = page.locator('#cfg-ha_area select');
      const help = page.locator('#auto-sleep-prerequisite-status');
      const withoutArea = help.getByText(chosen ? 'Home Assistant Area: Assigned' : /^Assign this panel/);
      await withoutArea.waitFor();
      assert.equal(await toggle.getAttribute('aria-disabled'), String(!chosen));

      // Try the refused move both while the first save is in flight and after it settles.
      await picker.selectOption('Kitchen');
      if (chosen) await picker.selectOption('Studio');
      firstSave.resolve();
      await help.getByText('Home Assistant Area: Kitchen').waitFor();
      assert.equal(await toggle.getAttribute('aria-disabled'), 'false');

      if (!chosen) await picker.selectOption('Studio');
      await page.getByText(/Not saved: Area move refused/).first().waitFor();
      assert.equal(await picker.inputValue(), 'Kitchen');
      assert.equal(await help.textContent(), 'Home Assistant Area: Kitchen');
      assert.equal(await toggle.getAttribute('aria-disabled'), 'false');

      await picker.selectOption('');
      await withoutArea.waitFor();
      assert.equal(settings.ha_area, '');
      assert.equal(await toggle.getAttribute('aria-disabled'), String(!chosen));
    });
  }

  // The panel can still answer for the old choice just after it is dropped, before and after the Area check.
  for (const lateReads of [0, 2]) {
    browserTest(`Auto-sleep follows sensors chosen without an Area, and going back to automatic ${lateReads ? 'after late live results' : 'at once'}, in ${engine}`, async (t) => {
      let chosen = [];
      let sensorsLive = false;
      let lateLive = 0;
      const sensor = { entity_id: 'binary_sensor.desk', name: 'Desk motion', area_name: '' };
      const { page, toggle } = await openAreaPage(t, {
        prerequisite: () => chosen.length ? assigned('') : unassigned(),
        status: () => {
          if (lateLive) { lateLive--; return live(''); }
          if (!chosen.length || !sensorsLive) { sensorsLive = chosen.length > 0; return json(touchFallbackStatus()); }
          return live('');
        },
        history: () => json(autoSleepHistory({ label: 'Desk history', areaName: '' })),
        other: async (path, request) => {
          if (path === '/api/v1/auto-sleep/presence-sources') return json({ chosen, candidates: [sensor] });
          if (path !== '/api/v1/auto-sleep/presence-sources/choose') return undefined;
          chosen = JSON.parse(await requestBody(request)).entity_ids.map(() => sensor);
          lateLive = chosen.length ? 0 : lateReads;
          return json({ ok: true });
        },
      }, engine);
      const help = page.locator('#auto-sleep-prerequisite-status');
      await help.getByText(/^Auto-sleep is using|^Assign this panel/).waitFor();
      await page.locator('#auto-sleep-chosen select').selectOption(sensor.entity_id);
      await page.getByText('Desk history').first().waitFor();
      await help.getByText('Home Assistant Area: Assigned', { exact: true }).waitFor();

      await page.getByRole('button', { name: 'Back to automatic' }).click();
      await help.getByText(/^Auto-sleep is using|^Assign this panel/).waitFor();
      await page.getByText(NEEDS_AREA).first().waitFor();
      assert.equal(await page.getByText('Desk history').count(), 0, 'the dropped sensor’s activity is not shown as current');
      assert.equal(await toggle.getAttribute('aria-checked'), 'true');
    });
  }

  browserTest(`Auto-sleep stops naming a removed Area at the page’s first Area check, in ${engine}`, async (t) => {
    const firstCheck = deferred();
    const { page } = await openAreaPage(t, {
      prerequisite: () => firstCheck.promise,
      status: () => live('Office'),
      history: () => json(autoSleepHistory({ label: 'Desk history', areaName: '' })),
    }, engine);
    await page.getByText('Desk history').first().waitFor();
    assert.match(await page.locator('#auto-sleep-summary').textContent(), /Office/);
    firstCheck.resolve(assigned(''));
    await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Assigned', { exact: true }).waitFor();
    assert.doesNotMatch(await page.locator('#auto-sleep-summary').textContent(), /Office/);
  });

  // The panel's status names its Area as of the sensors' last report, so it can still name the one just removed.
  for (const statusFollows of [true, false]) {
    browserTest(`Auto-sleep stops naming a removed Area while chosen sensors carry on, ${statusFollows ? 'with' : 'before'} the panel’s status, in ${engine}`, async (t) => {
      let area = 'Office';
      let failedCheck = null;
      const { page, calls, toggle, checkArea } = await openAreaPage(t, {
        prerequisite: () => failedCheck ? failedCheck() : assigned(area),
        status: () => live(statusFollows ? area : area || 'Office'),
        history: () => json(autoSleepHistory({ label: `Desk history ${area || 'without an Area'}`, areaName: area })),
      }, engine);
      const summary = page.locator('#auto-sleep-summary');
      await page.getByText('Desk history Office').first().waitFor();
      await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Office', { exact: true }).waitFor();
      assert.match(await summary.textContent(), /Office/);

      area = '';
      await checkArea();
      await page.getByText('Desk history without an Area').first().waitFor();
      assert.doesNotMatch(await summary.textContent(), /Office/);
      assert.equal(await page.getByText('Desk history Office').count(), 0);
      assert.equal(await toggle.getAttribute('aria-checked'), 'true');
      const settledCalls = { ...calls };
      const checked = page.waitForResponse((response) => response.url().endsWith('/auto-sleep/prerequisite'));
      await checkArea();
      await checked;
      await page.waitForTimeout(1_500);
      assert.deepEqual([calls.status, calls.history], [settledCalls.status, settledCalls.history], 'one read, then none');
      assert.doesNotMatch(await summary.textContent(), /Office/);

      // A check that fails, or that the panel answers without having reached Home Assistant, says nothing about the Area.
      for (failedCheck of [() => json({}, 503), () => json({ eligible: false, phase: 'auth_failed', area_name: '' })]) {
        await checkArea();
        await page.locator('#auto-sleep-prerequisite-status').getByText(failedCheck().status === 503 ? /^This page could not get this panel’s Home Assistant Area/ : /^Home Assistant refused this panel’s sign-in/).waitFor();
        await painted(page);
        assert.doesNotMatch(await summary.textContent(), /Office/);
        assert.doesNotMatch(await page.locator('#auto-sleep-summary-announcement').textContent(), /Office/);
      }
      assert.equal(await page.getByText('Desk history without an Area').first().isVisible(), true);
      assert.deepEqual([calls.status, calls.history], [settledCalls.status, settledCalls.history], 'a failed check reads nothing');

      failedCheck = null;
      area = 'Kitchen';
      await checkArea();
      await page.getByText('Desk history Kitchen').first().waitFor();
      assert.match(await summary.textContent(), /Kitchen/);
    });
  }

  browserTest(`Auto-sleep shows sensors chosen without an Area even when the next Area check fails, in ${engine}`, async (t) => {
    const sensor = { entity_id: 'binary_sensor.desk', name: 'Desk motion', area_name: '' };
    let chosen = [];
    let changed = false;
    let starting = 2;
    const { page } = await openAreaPage(t, {
      prerequisite: () => changed ? json({}, 503) : unassigned(),
      status: () => chosen.length && --starting < 0 ? live('') : json(touchFallbackStatus()),
      history: () => json(autoSleepHistory({ label: 'Desk history', areaName: '' })),
      other: async (path, request) => {
        if (path === '/api/v1/auto-sleep/presence-sources') return json({ chosen, candidates: [sensor] });
        if (path !== '/api/v1/auto-sleep/presence-sources/choose') return undefined;
        chosen = JSON.parse(await requestBody(request)).entity_ids.map(() => sensor);
        changed = true;
        return json({ ok: true });
      },
    }, engine);
    const help = page.locator('#auto-sleep-prerequisite-status');
    await help.getByText(/^Auto-sleep is using/).waitFor();
    await page.locator('#auto-sleep-chosen select').selectOption(sensor.entity_id);
    await help.getByText(/^This page could not get this panel’s Home Assistant Area/).waitFor();
    // The panel reports no Area until the chosen sensors are live, and nothing here looks again on its own behalf.
    await page.getByText('Desk history').first().waitFor();

    // Without them the panel has neither, so there is nothing to wait for.
    await page.getByRole('button', { name: 'Back to automatic' }).click();
    await page.getByText(NEEDS_AREA).first().waitFor();
    assert.equal(await page.getByText('Desk history').count(), 0, 'the dropped sensor’s activity is not shown as current');
  });

  browserTest(`Auto-sleep without an Area keeps the removed one hidden when a later check fails, in ${engine}`, async (t) => {
    let answer = () => assigned('Office');
    const { page, checkArea } = await openAreaPage(t, {
      prerequisite: () => answer(),
      status: () => live('Office'),
      history: () => json(autoSleepHistory({ label: 'Office motion', areaName: 'Office' })),
    }, engine);
    const summary = page.locator('#auto-sleep-summary');
    const help = page.locator('#auto-sleep-prerequisite-status');
    await page.getByText('Office motion').first().waitFor();
    await help.getByText('Home Assistant Area: Office', { exact: true }).waitFor();

    answer = unassigned;
    const reread = page.waitForResponse((response) => response.url().endsWith('/api/v1/auto-sleep'));
    await checkArea();
    await reread;
    await painted(page);
    assert.doesNotMatch(await summary.textContent(), /Office/);

    answer = () => json({}, 503);
    await checkArea();
    await help.getByText(/^This page could not get this panel’s Home Assistant Area/).waitFor();
    // Long enough for the status retry already waiting to run.
    await page.waitForTimeout(2_500);
    assert.doesNotMatch(await summary.textContent(), /Office/);
    assert.equal(await page.getByText('Office motion').count(), 0);
  });
}

browserTest('Auto-sleep refuses a late live result for an Area the panel has left, and recovers when it is assigned again', async (t) => {
  let area = 'Area A';
  let panelLive = true;
  const lateStatus = deferred();
  const { page, calls, toggle, checkArea } = await openAreaPage(t, {
    prerequisite: () => area ? assigned(area) : unassigned(),
    status: (call) => {
      if (call === 2) return lateStatus.promise;
      return panelLive ? live('Area A') : json(touchFallbackStatus());
    },
    history: () => json(autoSleepHistory({ label: 'Area A motion', areaName: 'Area A' })),
  });
  await page.getByText('Area A motion').waitFor();
  await page.locator('#auto-sleep-prerequisite-status').getByText('Home Assistant Area: Area A', { exact: true }).waitFor();

  area = '';
  await checkArea();
  await page.waitForFunction(() => document.querySelector('#auto-sleep-chart')?.getAttribute('aria-busy') === 'true');
  assert.equal(await page.getByText('Area A motion').count(), 0);
  panelLive = false;
  const lateArrived = page.waitForResponse((response) => response.url().endsWith('/api/v1/auto-sleep'));
  lateStatus.resolve(live('Area A'));
  await lateArrived;
  await painted(page);
  assert.equal(calls.history, 1, 'the old Area’s history is not read again');
  assert.doesNotMatch(await page.locator('#auto-sleep-summary').textContent(), /Area A/);
  await page.getByText(NEEDS_AREA).waitFor();
  assert.equal(await page.getByText('Area A motion').count(), 0);
  assert.equal(await toggle.getAttribute('aria-checked'), 'true');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'false');

  // The panel still reports no Area when the check already names one: its sensors are not live yet.
  area = 'Area A';
  const stillNoArea = page.waitForResponse((response) => response.url().endsWith('/api/v1/auto-sleep'));
  await checkArea();
  await stillNoArea;
  await painted(page);
  assert.equal(await page.getByText(NEEDS_AREA).count(), 0);
  panelLive = true;
  await page.getByText('Area A motion').waitFor();
});

browserTest('Auto-sleep without an Area says which delay it uses while on, and what it needs once off', async (t) => {
  const { page, settings, toggle } = await openAreaPage(t, {
    prerequisite: unassigned, status: () => json(touchFallbackStatus()), history: () => json(autoSleepHistory()),
  });
  const help = page.locator('#auto-sleep-prerequisite-status');
  await help.getByText('Auto-sleep is using the touch inactivity delay until this panel has a Home Assistant Area.', { exact: true }).waitFor();

  const saved = page.waitForResponse((response) => response.request().method() === 'POST');
  await toggle.click();
  await saved;
  await painted(page);
  assert.equal(settings.auto_sleep, 'false');
  assert.equal(await help.textContent(), 'Assign this panel to a Home Assistant Area before enabling Auto-sleep.');
  assert.equal(await toggle.getAttribute('aria-disabled'), 'true');
});

function autoSleepHydrationSchema() {
  const field = (key, group, type = 'STRING', extra = {}) => ({
    key, group, type, label: key.replaceAll('_', ' '), available: true,
    options: type === 'ENUM' ? ['Off', 'On'] : [],
    ...extra,
  });
  return [
    field('panel_id', 'Identity'), field('friendly_name', 'Identity'), field('manufacturer', 'Identity'),
    field('model', 'Identity'), field('ha_area', 'Identity', 'STRING', { picker: 'ha_area' }),
    field('auto_sleep', 'Behaviour', 'BOOL'), field('navbar_mode', 'Behaviour', 'ENUM'),
    field('wake_on_wave', 'Behaviour', 'BOOL'), field('kiosk_lock', 'Behaviour', 'BOOL'),
    field('watchdog_enabled', 'Behaviour', 'BOOL'), field('touch_sound', 'Behaviour', 'BOOL'),
    field('silence_boot_chime', 'Behaviour', 'BOOL'),
    field('dark_mode', 'Display', 'BOOL'),
    field('auto_brightness_ha_entity', 'Display', 'STRING', { picker: 'ha_illuminance' }),
    field('auto_brightness', 'Display', 'BOOL'), field('auto_brightness_minimum_percent', 'Display', 'INT'),
    field('auto_brightness_response_percent', 'Display', 'INT'),
    field('cpu_governor', 'System', 'ENUM'), field('zigbee_router', 'System', 'BOOL'),
    field('prevent_idle_dim', 'Behaviour', 'BOOL'), field('keep_awake', 'Behaviour', 'BOOL'),
    field('dashboard_package', 'Dashboard', 'STRING', { picker: 'renderer' }),
    field('dashboard_entity_learning', 'Dashboard', 'BOOL'),
    field('home_dashboard', 'Dashboard', 'STRING', { picker: 'ha_dashboard' }),
    field('dashboard_fullscreen', 'Dashboard', 'BOOL'), field('dashboard_native_kiosk', 'Dashboard', 'BOOL'),
    field('dashboard_idle_return_min', 'Dashboard', 'INT'), field('ha_url', 'Dashboard'),
    field('ha_token', 'Dashboard', 'PASSWORD'), field('dashboard_zoom', 'Dashboard', 'INT'),
    field('launcher_package', 'System'),
    field('network_adb', 'System', 'BOOL'),
    field('screen', 'Sensors', 'INT'), field('volume', 'Sensors', 'INT'), field('illuminance', 'Sensors', 'INT'),
    field('proximity', 'Sensors', 'BOOL'), field('proximity_level', 'Sensors', 'INT'),
    field('auto_sleep_activity', 'Sensors', 'BOOL'),
    field('diag_ip', 'Diagnostics'), field('diag_cpu', 'Diagnostics', 'INT'),
    field('diag_memory', 'Diagnostics', 'INT'), field('diag_soc_temp', 'Diagnostics', 'FLOAT'),
    field('diag_boot', 'Diagnostics'), field('diag_wifi_rssi', 'Diagnostics', 'INT'),
    field('diag_wifi_outages_24h', 'Diagnostics', 'INT'),
  ];
}

function autoSleepHydrationSettings(source) {
  return {
    panel_id: 'panel-example', friendly_name: 'Example panel', manufacturer: 'Panel maker', model: 'Panel model',
    ha_area: 'Office',
    ha_url: 'https://ha.example', ha_token: '', home_dashboard: '',
    dashboard_package: 'builtin', dashboard_zoom: '100', auto_sleep: 'true', touch_sound: 'false',
    auto_brightness: 'true', auto_brightness_ha_entity: source, auto_brightness_minimum_percent: '10',
    auto_brightness_response_percent: '50',
  };
}

import assert from 'node:assert/strict';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { chrome, startHarness } from './fixtures/browser-harness.mjs';
import { ADVANCED_VIEW, fixture } from './fixtures/configure-page.mjs';

// Stand in for the sidebar parent. The child runs the real transport, including the
// postMessage channel, so a settings write cannot pass for a volume command.
function sidebar() {
  const basic = { available: true, group: 'Behaviour', tier: 'BASIC' };
  const schema = [
    { ...basic, key: 'volume', label: 'Panel volume', type: 'INT', readOnly: true, picker: 'media_volume' },
    { ...basic, key: 'touch_sound', label: 'Touch sound', type: 'BOOL' },
  ];
  const subs = {};
  const send = frame => frames[0].postMessage({ type: 'panel-assistant-ui', frame }, location.origin);
  window.commands = [];
  window.reads = window.watches = 0;
  window.push = (family, value) => send({ subscription: subs[family], observations: [{ state: 'known', value }] });
  window.answer = (percent, code) => {
    window.level = { volume_pct: percent, volume_steps: 15 };
    send({ command_id: commands.at(-1).command_id, outcome: code ? 'refused' : 'applied', code });
  };
  addEventListener('message', ({ data }) => {
    if (data?.type !== 'panel-assistant-ui' || !data.frame) return;
    const { command_id, kind, op, args } = data.frame;
    if (kind === 'command' || op === 'settings') return commands.push(data.frame);
    let result = {};
    if (op === 'config.schema') result = schema;
    if (op === 'config') result = { settings: { touch_sound: false } };
    if (op === 'subscribe') {
      if (args.family === 'sensors') watches++;
      subs[args.family] = command_id;
      result = { subscription: command_id };
    }
    if (op === 'unsubscribe' && args.subscription === subs.sensors) window.closedSensors = true;
    if (op === 'sensors') { reads++; result = level; }
    send({ command_id, outcome: 'applied', result });
  });
}

for (const engine of [chromium, webkit]) {
  test(engine.name() + ': Basic volume follows the media stream through the sidebar', async t => {
    const browser = await engine.launch(engine === chromium ? { executablePath: chrome, args: ['--no-sandbox'] } : {});
    const h = await startHarness(() => null, () => fixture().replace(ADVANCED_VIEW, '').replace('<body>', '<body data-ui-relay><input id="cfg-filter">'));
    t.after(async () => { await browser.close(); h.server.close(); });
    const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
    page.setDefaultTimeout(5000);
    await page.route('**/sidebar', route => route.fulfill({ contentType: 'text/html',
      body: `<style>*{margin:0;border:0}</style><script>(${sidebar})()</script><iframe src="/" width="390" height="820"></iframe>` }));
    await page.goto(h.url + '/sidebar');
    const frame = page.frames()[1];
    const slider = frame.getByRole('slider', { name: 'Panel volume' });
    await frame.locator('[data-config-group="Behaviour"] #cfg-volume + #cfg-touch_sound').waitFor();
    assert.equal(await slider.count(), 1);
    assert.ok(await slider.isDisabled());
    const push = pct => page.evaluate(volume_pct => push('sensors', { volume_pct, volume_steps: 15 }), pct);
    const step = async n => {
      await frame.waitForFunction(n => document.querySelector('input[type=range]')?.valueAsNumber === n, n);
      assert.equal(await slider.getAttribute('aria-valuetext'), Math.round(n * 100 / 15) + '%');
    };
    await push(20);
    await step(3);
    const box = await slider.boundingBox();
    const move = n => page.mouse.move(box.x + 8 + (box.width - 16) * n / 15, box.y + box.height / 2);
    await move(3);
    await page.mouse.down();
    await move(8);
    await step(8);
    await slider.evaluate(el => { window.dragged = el; });
    await push(40);
    await page.evaluate(() => push('config', { settings: { touch_sound: true } }));
    await frame.waitForFunction(() => ConfigurePage.values.touch_sound === 'true');
    assert.ok(await slider.evaluate(el => el === window.dragged));
    assert.equal(await frame.locator('#cfg-touch_sound [role=switch]').getAttribute('aria-checked'), 'false');
    await step(8);
    assert.equal(await page.evaluate(() => commands.length), 0);
    await page.mouse.up();
    await page.waitForFunction(() => commands.length);
    await push(20);
    await frame.locator('#cfg-touch_sound [aria-checked=true]').waitFor();
    await step(8);
    assert.deepEqual(await page.evaluate(() => commands.map(c => [c.kind, c.channel, c.value])), [['command', 'volume', 53]]);
    await page.evaluate(() => answer(53));
    await page.waitForFunction(() => reads === 1);
    await step(8);
    await push(53);
    await step(8);
    assert.equal(await frame.locator('#cfg-volume .fctl').innerText(), '53%');
    await move(8);
    await page.mouse.down();
    await push(40);
    await push(67);
    await step(8);
    await page.mouse.up();
    await step(10);
    await push(0);
    await step(0);
    await slider.press('ArrowRight');
    await step(1);
    await page.waitForFunction(() => commands.length === 2);
    assert.equal(await page.evaluate(() => commands[1].value), 7);
    await page.evaluate(() => answer(0, 'not_commandable'));
    await frame.locator('#cfg-volume .cfg-row-message').filter({ hasText: 'not_commandable' }).waitFor();
    await step(0);
    assert.ok(await slider.evaluate(el => el === document.activeElement));
    assert.equal(await frame.evaluate(() => 'volume' in ConfigurePage.values), false);
    assert.deepEqual(await page.evaluate(() => [watches, reads, commands.length]), [1, 2, 2]);
    await push(-1);
    await frame.locator('#cfg-volume input:disabled').waitFor();
    await frame.locator('#cfg-filter').fill('touch');
    await page.waitForFunction(() => window.closedSensors);
    assert.equal(await slider.count(), 0);
  });
}

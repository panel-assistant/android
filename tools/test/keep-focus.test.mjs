// A keyboard user keeps their place when a page redraws (keep-focus.js), proved with key presses in both engines:
// a control reached with Tab answers a second Enter after the redraw that its first Enter caused.
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';
import { chrome, root } from './fixtures/browser-harness.mjs';
import { drawn } from './fixtures/keyboard.mjs';

const keeper = await readFile(join(root, 'keep-focus.js'), 'utf8');
const html = `<!doctype html><meta charset="utf-8"><body><button id="top">Top</button><div id="host"></div><button id="end">End</button>
<script>
window.log=[];
const host=document.getElementById('host');
const button=(text,act,data)=>{const b=document.createElement('button');b.textContent=text;if(data)b.dataset.id=data;b.addEventListener('click',()=>{log.push(text+(data||''));act&&act(b);});return b;};
const row=(id,...kids)=>{const r=document.createElement('div');r.className='row';r.dataset.row=id;r.append(...kids);return r;};
let rows=['a','b','c'];
const draw=()=>host.replaceChildren(...rows.map(id=>row(id,button('Copy',draw,id),button('Delete',()=>{rows=rows.filter(r=>r!==id);draw();},id))));
</script>`;
const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome), tab: 'Tab' },
  // Safari's Tab skips buttons unless Option is held; both walk the same order.
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()), tab: 'Alt+Tab' },
];

for (const engine of engines) {
  const scenario = (name, setup, steps) => (engine.available ? test : test.skip)(`${engine.name}: ${name}`, async (t) => {
    const browser = await engine.type.launch(engine.launch);
    t.after(() => browser.close());
    const page = await browser.newPage();
    const errors = []; page.on('pageerror', (error) => errors.push(String(error)));
    await page.setContent(html);
    if (!process.env.WITHOUT_KEEPER) await page.addScriptTag({ content: keeper }); // WITHOUT_KEEPER=1 shows the faults
    await page.evaluate(setup);
    const tab = async (times = 1, back = false) => { for (let i = 0; i < times; i++) await page.keyboard.press(back ? engine.tab.replace('Tab', 'Shift+Tab') : engine.tab); };
    const enter = async () => { await page.keyboard.press('Enter'); await drawn(page); };
    const log = () => page.evaluate(() => log.join(' '));
    await page.locator('#top').focus();
    await steps({ page, tab, enter, log });
    assert.deepEqual(errors, []);
  });

  scenario('a rebuilt row answers a second Enter', () => draw(), async ({ tab, enter, log }) => {
    await tab(3); await enter(); await enter();
    assert.equal(await log(), 'Copyb Copyb');
  });
  scenario('a removed row hands over to the row that took its place, and the last one to the row before', () => draw(), async ({ tab, enter, log }) => {
    await tab(4); await enter(); await enter(); await enter();
    assert.equal(await log(), 'Deleteb Deletec Deletea');
  });
  scenario('a held Enter does not run through the rows', () => draw(), async ({ page, tab, log }) => {
    await tab(2);
    for (let i = 0; i < 4; i++) { await page.keyboard.down('Enter'); await drawn(page); }
    await page.keyboard.up('Enter');
    assert.equal(await log(), 'Deletea');
  });
  scenario('a key held in a text box after focus came back to it repeats as usual', () => {
    const box = document.createElement('textarea');
    window.rebuild = () => { const again = box.cloneNode(); host.replaceChildren(again); };
    host.replaceChildren(box);
  }, async ({ page, tab }) => {
    await tab();
    await page.evaluate(() => rebuild()); await drawn(page);
    for (let i = 0; i < 3; i++) await page.keyboard.down('Space');
    await page.keyboard.up('Space');
    assert.equal(await page.evaluate(() => host.firstChild.value), '   ');
  });
  scenario('a held Enter does not answer the question its first press asked', () => {
    host.replaceChildren(button('Reboot', (b) => { b.textContent = 'Reboot now'; }));
  }, async ({ page, tab, enter, log }) => {
    await tab();
    for (let i = 0; i < 4; i++) { await page.keyboard.down('Enter'); await drawn(page); }
    await page.keyboard.up('Enter');
    assert.equal(await log(), 'Reboot');
    await enter();
    assert.equal(await log(), 'Reboot Reboot', 'a second press answers it');
  });
  scenario('a button that is busy has focus again when it is ready', () => {
    host.replaceChildren(button('Save', (b) => { b.disabled = true; setTimeout(() => { b.disabled = false; }, 80); }));
  }, async ({ page, tab, enter, log }) => {
    await tab(); await enter(); await page.waitForFunction(() => !host.firstChild.disabled); await drawn(page); await enter();
    assert.equal(await log(), 'Save Save');
  });
  scenario('a button that is busy only until focus drops has focus again', () => {
    const save = button('Save', () => { save.disabled = true; });
    window.addEventListener('focusout', () => { save.disabled = false; });
    host.replaceChildren(save);
  }, async ({ page, tab, enter, log }) => {
    await tab(); await enter(); await page.waitForFunction(() => !host.firstChild.disabled); await drawn(page); await enter();
    assert.equal(await log(), 'Save Save');
  });
  scenario('Tab while a rebuilt row is busy carries on from that row', () => {
    const busy = () => host.replaceChildren(...rows.map((id) => { const b = button('Run', busy, id); b.disabled = window.pressed === id; b.addEventListener('mousedown', () => {}); return row(id, b); }));
    document.addEventListener('click', (event) => { window.pressed = event.target.dataset.id; }, true);
    busy();
  }, async ({ tab, enter, log }) => {
    await tab(2); await enter(); await tab(); await enter();
    assert.equal(await log(), 'Runb Runc');
  });
  scenario('Shift+Tab while a rebuilt row is busy goes back from that row', () => {
    const busy = () => host.replaceChildren(...rows.map((id) => { const b = button('Run', busy, id); b.disabled = window.pressed === id; return row(id, b); }));
    document.addEventListener('click', (event) => { window.pressed = event.target.dataset.id; }, true);
    busy();
  }, async ({ tab, enter, log }) => {
    await tab(2); await enter(); await tab(1, true); await enter();
    assert.equal(await log(), 'Runb Runa');
  });
  // First and Last each stay busy once pressed; Under stands before the dialog in the page and Below after it.
  const modal = () => {
    const dialog = document.createElement('dialog'), busy = (b) => { b.disabled = true; };
    dialog.append(button('First', busy), button('Middle'), button('Last', busy));
    host.replaceChildren(button('Under'), dialog, button('Below'));
    dialog.showModal();
  };
  for (const [from, steps, back, to] of [['First', 0, true, 'Last'], ['First', 0, false, 'Middle'], ['Last', 2, true, 'Middle'], ['Last', 2, false, 'First']]) {
    scenario(`${back ? 'Shift+Tab' : 'Tab'} in a modal dialog while ${from} is busy goes to ${to}`, modal, async ({ page, tab, enter, log }) => {
      await page.locator('dialog button').first().focus();
      await tab(steps); await enter(); await tab(1, back); await enter();
      assert.equal(await log(), `${from} ${to}`);
    });
  }
  scenario('a button that hides itself hands over to the one shown instead', () => {
    const stop = button('Stop'), start = button('Start', (b) => { b.hidden = true; stop.hidden = false; }); stop.hidden = true;
    host.replaceChildren(start, stop);
  }, async ({ tab, enter, log }) => {
    await tab(); await enter(); await enter();
    assert.equal(await log(), 'Start Stop');
  });
  scenario('closing a dialog returns to the opener, even one rebuilt meanwhile', () => {
    const dialog = document.createElement('div'); dialog.setAttribute('role', 'dialog'); dialog.hidden = true;
    const close = button('Close', () => { dialog.hidden = true; }); dialog.append(close); document.body.append(dialog);
    window.open2 = () => { host.replaceChildren(...rows.map((id) => row(id, button('Help', () => { dialog.hidden = false; open2(); close.focus(); }, id)))); };
    open2();
  }, async ({ tab, enter, log }) => {
    await tab(2); await enter(); await enter(); await enter();
    assert.equal(await log(), 'Helpb Close Helpb');
  });
  scenario('typing carries on at the caret of a rebuilt field', () => {
    window.field = (value) => { const i = document.createElement('input'); i.id = 'name'; i.value = value; host.replaceChildren(i); };
    field('panel');
  }, async ({ page, tab }) => {
    await tab(); await page.keyboard.press('Home'); await page.keyboard.press('ArrowRight');
    await page.evaluate(() => field('panel')); await drawn(page);
    await page.keyboard.type('X');
    assert.equal(await page.locator('#name').inputValue(), 'pXanel');
  });
  scenario('a person who clicked away is not pulled back', () => { draw(); document.body.style.minHeight = '600px'; }, async ({ page, tab, log }) => {
    await tab(3); await page.mouse.click(400, 500); await page.evaluate(() => draw()); await drawn(page);
    assert.equal(await page.evaluate(() => document.activeElement === document.body), true);
    assert.equal(await log(), '');
  });
  scenario('a page that moves focus itself is left alone', () => {
    host.replaceChildren(button('Next', (b) => { b.remove(); document.getElementById('end').focus(); }), button('Other'));
  }, async ({ page, tab, enter }) => {
    await tab(); await enter();
    assert.equal(await page.evaluate(() => document.activeElement.id), 'end');
  });

  scenario('a page that lets go of the script is left alone', () => {
    const own = host.appendChild(document.createElement('section')).attachShadow({ mode: 'open' });
    const drawOwn = () => own.replaceChildren(...rows.map((id) => row(id, button('Copy', drawOwn, id))));
    drawOwn();
    window.stop = window.KeepFocus ? KeepFocus.attach(own) : () => {};
  }, async ({ page, tab, enter, log }) => {
    await tab(2); await enter(); await enter();
    assert.equal(await log(), 'Copyb Copyb', 'a shadow root keeps its own place');
    await page.evaluate(() => stop());
    await enter(); await enter();
    assert.equal(await log(), 'Copyb Copyb Copyb');
  });
  (engine.available ? test : test.skip)(`${engine.name}: a page that reloads itself gives the chosen control its focus back`, async (t) => {
    const browser = await engine.type.launch(engine.launch);
    t.after(() => browser.close());
    const page = await browser.newPage();
    await page.route('http://panel.test/', (route) => route.fulfill({ contentType: 'text/html', body: `<!doctype html><script>${process.env.WITHOUT_KEEPER ? 'window.KeepFocus={afterReload(){}}' : keeper}</script><body><button>First</button><div id="late"></div>
      <script>setTimeout(()=>{late.innerHTML='<div id="language"><button>Help</button><select><option>English<option>Deutsch</select></div>';},50);</script>` }));
    await page.goto('http://panel.test/');
    await page.locator('#language select').waitFor();
    await Promise.all([page.waitForEvent('load'), page.evaluate(() => { KeepFocus.afterReload('#language select'); location.reload(); })]);
    await page.locator('#language select').waitFor();
    await drawn(page);
    await page.keyboard.type('D');
    assert.equal(await page.locator('#language select').inputValue(), 'Deutsch');
  });
}

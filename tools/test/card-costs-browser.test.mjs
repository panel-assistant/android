import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { test } from 'node:test';
import { chromium } from 'playwright-core';

// The script that times the cards of the shown dashboard view (app/src/main/assets/card-costs.js), on a page
// built as Home Assistant builds one, with cards whose cost is known.
const asset = readFileSync(fileURLToPath(new URL('../../app/src/main/assets/card-costs.js', import.meta.url)), 'utf8');
const chrome = process.env.CHROME || '/usr/bin/chromium';

function build() {
  // The page's clock moves only by what a card costs, so a busy machine cannot change a figure. The cards still work
  // for that long. In two rounds of three something else on the panel takes 50 ms more.
  const real = performance.now.bind(performance);
  let clock = 0;
  performance.now = () => clock;
  // What a script that waits this way would see: the next 16 ms frame, and a timer that runs on while a card works.
  // Only the timing script is given these; the test's own waiting must not move the clock.
  window.frame = (then) => requestAnimationFrame(() => { clock = (Math.floor(clock / 16) + 1) * 16; then(clock); });
  window.timer = (then, ms = 0) => {
    const due = clock + Math.max(ms, 4);
    return setTimeout(() => { clock = Math.max(clock, due); then(); }, ms);
  };
  // Redraws after its own script has returned, as Lit does, and only for a data object it was not given before.
  customElements.define('invented-card', class extends HTMLElement {
    set hass(hass) {
      if (hass === this.seen) return;
      this.seen = hass;
      this.draws = (this.draws || 0) + 1;
      if (this.broken) throw new Error('an invented card that fails');
      for (const child of this.children) child._element.hass = hass;
      queueMicrotask(() => {
        const from = real();
        while (real() - from < this.cost);
        clock += this.cost + (this.draws % 3 ? 50 : 0);
      });
    }
  });
  const root = document.body.appendChild(document.createElement('home-assistant'));
  root.hass = { states: { 'light.a': { state: 'on' } } };
  const view = root.attachShadow({ mode: 'open' }).appendChild(document.createElement('div'));
  const card = (at, config, cost) => {
    const holder = at.appendChild(document.createElement('hui-card'));
    holder.style.display = 'block';
    holder.config = config;
    holder._element = holder.appendChild(document.createElement('invented-card'));
    holder._element.cost = cost;
    return holder;
  };
  const stack = card(view, { type: 'invented-stack' }, 1);
  card(stack._element, { type: 'invented-slow', entity: 'light.a' }, 12);
  card(stack._element, { type: 'invented-quick', name: 'Lamp', entity: 'light.a' }, 0);
  card(view, { type: 'invented-middling', title: 'Weather' }, 6);
  card(view, { type: 'invented-broken' }, 0)._element.broken = true;
  card(view, { type: 'invented-unseen' }, 20).style.display = 'none';
  window.elements = [...root.shadowRoot.querySelectorAll('invented-card')];
  window.answers = [];
  window.haPaneldV2 = { postMessage: (raw) => window.answers.push(JSON.parse(raw)) };
}

async function open(t) {
  const browser = await chromium.launch({ executablePath: chrome, args: ['--no-sandbox'] });
  t.after(() => browser.close());
  const page = await browser.newPage();
  await page.setContent('<!doctype html><body></body>');
  return page;
}
// Started and not waited for, as the app does.
const ask = (page, run) => page.evaluate(`((requestAnimationFrame, setTimeout) => ${asset}(${run}))(window.frame, window.timer); 0`);
const answer = async (page) => {
  await ask(page, 7);
  return answered(page, 1);
};
const answered = async (page, count) => {
  await page.waitForFunction((wanted) => window.answers.length >= wanted, count);
  return page.evaluate(() => window.answers.splice(0));
};
const draws = (page) => page.evaluate(() => window.elements.map((element) => element.draws || 0));
const ownDataBack = (page) => page.evaluate(() => {
  const { hass } = document.querySelector('home-assistant');
  return [1, 2, 3].every((index) => window.elements[index].seen === hass);
});

test('each card is timed on its own, slowest first, and the dashboard is handed its own data back', { skip: !existsSync(chrome) }, async (t) => {
  const page = await open(t);
  await page.evaluate(build);
  const [{ type, payload }, ...more] = await answer(page);
  assert.deepEqual([type, payload.run, more], ['cardCosts', 7, []]);
  assert.ok(payload.cards.some(({ type: card }) => card === 'invented-broken'), 'a card that fails does not stop the others');
  payload.cards = payload.cards.filter(({ type: card }) => card !== 'invented-broken');
  assert.deepEqual(payload.cards.map(({ type: card, name }) => [card, name]),
    [['invented-slow', 'light.a'], ['invented-middling', 'Weather'], ['invented-quick', 'Lamp']],
    'a stack that only holds other cards, and a card nobody can see, are not in the list');
  assert.deepEqual(payload.cards.map(({ ms }) => ms), [12, 6, 0]);
  assert.ok(await ownDataBack(page));
  const drawn = await draws(page);
  await page.waitForTimeout(300);
  assert.deepEqual(await draws(page), drawn, 'nothing runs after the answer');
  assert.equal(await page.evaluate(() => 'haPaneldCardCosts' in window), false);
});

// Home Assistant 2027.1: hass.states is a getter over the live states, and built-in cards draw from their own
// subscriptions, so a new data object no longer makes them, or what they hold, redraw.
test('a card that takes no notice of new data is still timed, and cards get today\'s states back, not live ones', { skip: !existsSync(chrome) }, async (t) => {
  const page = await open(t);
  await page.evaluate(build);
  await page.evaluate(() => {
    const root = document.querySelector('home-assistant'), states = root.hass.states;
    root.hass = Object.defineProperty({}, 'states', { enumerable: true, configurable: true, get: () => states });
    customElements.define('invented-part', class extends HTMLElement {
      requestUpdate() { queueMicrotask(() => { const from = performance.now(); while (performance.now() - from < this.cost); }); }
    });
    const holder = root.shadowRoot.firstChild.appendChild(document.createElement('hui-card'));
    holder.style.display = 'block';
    holder.config = { type: 'invented-tile', primary: 'Hall', entity: 'light.a' };
    holder._element = holder.appendChild(document.createElement('invented-part'));
    holder._element.cost = 4;
    holder._element.attachShadow({ mode: 'open' }).appendChild(document.createElement('invented-part')).cost = 5;
  });
  const [{ payload }] = await answer(page);
  const tile = payload.cards.find(({ type }) => type === 'invented-tile');
  assert.ok(Math.abs(tile.ms - 9) < 1.5, `${tile.ms} ms of 9`);
  assert.equal(tile.name, 'Hall');
  assert.equal(await page.evaluate(() => 'value' in Object.getOwnPropertyDescriptor(window.elements[1].seen, 'states')), true);
});

test('a view that is left meanwhile gives no figures, and its cards are not worked any further', { skip: !existsSync(chrome) }, async (t) => {
  const page = await open(t);
  await page.evaluate(build);
  await ask(page, 7);
  await page.waitForFunction(() => window.elements[1].draws > 1);
  const before = await page.evaluate(() => {
    window.elements[1].closest('div').remove();
    return window.elements.map((element) => element.draws || 0);
  });
  assert.deepEqual(await answered(page, 1), [{ type: 'cardCosts', payload: { run: 7, error: 'failed' } }]);
  assert.ok(await ownDataBack(page));
  // The card being timed as the view left, and each card's own data back.
  (await draws(page)).forEach((count, index) => assert.ok(count - before[index] <= 3, `card ${index} was drawn ${count - before[index]} more times`));
});

test('a later request stops the one still running, and only it gives figures', { skip: !existsSync(chrome) }, async (t) => {
  const page = await open(t);
  await page.evaluate(build);
  await ask(page, 1);
  await page.waitForFunction(() => window.elements[1].draws > 1);
  await ask(page, 2);
  const [first, second] = (await answered(page, 2)).map(({ payload }) => payload);
  assert.deepEqual(first, { run: 1, error: 'failed' });
  assert.equal(second.run, 2);
  assert.deepEqual([second.cards[0].type, second.cards[0].ms], ['invented-slow', 12]);
});

test('a page that shows no dashboard says so', { skip: !existsSync(chrome) }, async (t) => {
  const page = await open(t);
  await page.evaluate(() => { window.answers = []; window.haPaneldV2 = { postMessage: (raw) => window.answers.push(JSON.parse(raw)) }; });
  assert.deepEqual(await answer(page), [{ type: 'cardCosts', payload: { error: 'not_shown', run: 7 } }]);
});

// Masonry column alignment, in Chromium and WebKit: every `.cards` container keeps the first card of
// each column on one top edge without its page asking again. A stale fragment origin is stood in for
// by a transform on a column's first card, which moves the box the module measures exactly as Safari's
// stale origin does; the page then changes a card the way asynchronous hydration does, and nobody calls
// the scheduler. Before the module observed its own container, the earlier correction stayed behind.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { join } from 'node:path';
import test from 'node:test';
import { chromium, webkit } from 'playwright-core';

const root = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets');
const chrome = process.env.CHROME || '/usr/bin/chromium';

const card = (name, height) => `<div class="card" data-name="${name}" style="height:${height}px"></div>`;
const PAGE = (container) => `<!doctype html><html><head><meta charset="utf-8">
  <link rel="stylesheet" href="/info.css"></head><body style="margin:0">
  ${container}
  <script src="/card-column-alignment.js"></script></body></html>`;

async function harness(container) {
  const server = createServer(async (req, res) => {
    const path = new URL(req.url, 'http://x').pathname;
    if (path === '/') { res.writeHead(200, { 'content-type': 'text/html' }); res.end(PAGE(container)); return; }
    try {
      const body = await readFile(join(root, path.slice(1)));
      res.writeHead(200, { 'content-type': path.endsWith('.css') ? 'text/css' : 'text/javascript' });
      res.end(body);
    } catch { res.writeHead(404); res.end(); }
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, url: `http://127.0.0.1:${server.address().port}/` };
}

// The top of each column's first visible card, in document order of columns.
const columnTops = (page, selector) => page.evaluate((selector) => {
  const columns = new Map();
  for (const node of document.querySelector(selector).children) {
    const rect = node.getBoundingClientRect();
    if (!rect.width) continue;
    const key = Math.round(rect.left);
    columns.set(key, Math.min(columns.get(key) ?? Infinity, rect.top));
  }
  return [...columns.entries()].sort((a, b) => a[0] - b[0]).map(([, top]) => top);
}, selector);

// Let the module's pending passes (at load: attach, DOMContentLoaded, fonts.ready; later, the delayed
// pass after a correction) finish before a test changes a card, so none of them can correct the change
// in the module's place. Ordered in the page rather than timed from outside: a pass's frame runs before a
// frame requested after it, and its 120 ms timer fires before a longer timer set after it, however far a
// loaded runner lets them slip.
const passesDone = (page) => page.evaluate(async () => {
  await document.fonts.ready;
  const frame = () => new Promise((resolve) => requestAnimationFrame(resolve));
  await frame(); await frame();
  await new Promise((resolve) => setTimeout(resolve, 150));
});

// Wait for the columns to share one top edge, not for a fixed time: the module needs one frame plus its
// 120 ms pass, and on a loaded runner WebKit's frames and timers slip past any fixed sleep. Each change
// below leaves two top edges, so only the module's correction can end the wait; the bound is how long a
// loaded runner may take, not a latency promise.
async function untilOneTopEdge(page, selector, message, ms = 5000) {
  const end = performance.now() + ms;
  for (;;) {
    const tops = await columnTops(page, selector);
    assert.ok(tops.length >= 2, `expected two columns, got ${tops.length}`);
    if (Math.max(...tops) - Math.min(...tops) <= 1) {
      await passesDone(page);
      const after = await columnTops(page, selector);
      assert.ok(Math.max(...after) - Math.min(...after) <= 1, `${message}, after the delayed pass: column tops ${after.join(', ')}`);
      return;
    }
    if (performance.now() > end) assert.fail(`${message}: column tops ${tops.join(', ')} after ${ms} ms`);
    await new Promise((resolve) => setTimeout(resolve, 25));
  }
}

const engines = [
  { name: 'chromium', type: chromium, launch: { executablePath: chrome, args: ['--no-sandbox'] }, available: existsSync(chrome) },
  { name: 'webkit', type: webkit, launch: {}, available: existsSync(webkit.executablePath()) },
];
// 840 px holds two 400 px columns and their 18 px gap; four equal cards fill them two and two.
const FOUR = `<div id="cards" class="cards" style="width:840px">${card('a', 100)}${card('b', 100)}${card('c', 100)}${card('d', 100)}</div>`;

for (const engine of engines) {
  const engineTest = engine.available ? test : test.skip;
  async function open(t, container) {
    const h = await harness(container);
    const browser = await engine.type.launch(engine.launch);
    t.after(async () => { await browser.close(); await new Promise((resolve) => h.server.close(resolve)); });
    const page = await browser.newPage({ viewport: { width: 900, height: 900 } });
    await page.goto(h.url);
    await passesDone(page);
    return page;
  }

  engineTest(`${engine.name}: a column whose first card hydrates late keeps one top edge`, async (t) => {
    const page = await open(t, FOUR);
    await untilOneTopEdge(page, '#cards', 'at load');
    // The second column's origin is stale, and the page schedules a correction for it, as views do.
    await page.evaluate(() => {
      document.querySelector('[data-name="c"]').style.transform = 'translateY(24px)';
      window.CardColumnAlignment.attach('cards')();
    });
    await untilOneTopEdge(page, '#cards', 'after the scheduled correction');
    // The origin settles as the first column's first card hydrates; the page does not schedule again.
    await page.evaluate(() => {
      document.querySelector('[data-name="c"]').style.transform = '';
      document.querySelector('[data-name="a"]').style.height = '130px';
    });
    await untilOneTopEdge(page, '#cards', 'after late hydration with no call');
  });

  engineTest(`${engine.name}: a .cards container no page attached aligns on its own`, async (t) => {
    const page = await open(t, FOUR.replace(' id="cards"', ' data-test="unnamed"'));
    await page.evaluate(() => {
      document.querySelector('[data-name="c"]').style.transform = 'translateY(24px)';
      document.querySelector('[data-name="b"]').style.height = '110px';
    });
    await untilOneTopEdge(page, '[data-test="unnamed"]', 'after a card resized');
  });

  engineTest(`${engine.name}: a card added late keeps one top edge`, async (t) => {
    const page = await open(t, FOUR);
    await page.evaluate(() => {
      document.querySelector('[data-name="c"]').style.transform = 'translateY(24px)';
      const late = document.createElement('div');
      late.className = 'card';
      late.style.height = '40px';
      document.getElementById('cards').appendChild(late);
    });
    await untilOneTopEdge(page, '#cards', 'after a card was added');
  });

  // The panel page opens in a frame of zero width, where the wall is one column and its cards are thousands
  // of pixels tall. Shown, the wall gets its width and the cards shrink, and WebKit then keeps the wall at
  // the old height with the cards piled up in too few columns.
  const countRelayouts = (page) => page.evaluate(() => {
    window.relaid = 0;
    new MutationObserver((records) => { window.relaid += records.filter((r) => r.oldValue?.includes('auto')).length; })
      .observe(document.getElementById('cards'), { attributes: true, attributeFilter: ['style'], attributeOldValue: true });
  });
  const openNarrowThenWiden = async (page, width) => {
    await page.evaluate(() => { document.getElementById('cards').style.width = '400px'; });
    await passesDone(page);
    await countRelayouts(page);
    await page.evaluate((width) => {
      const root = document.getElementById('cards');
      root.children[6].style.minHeight = '20000px';
      root.style.width = `${width}px`;
      void root.offsetHeight;
      root.children[6].style.minHeight = '';
    }, width);
  };

  for (const [width, columns] of [[840, 2], [1258, 3]]) {
    engineTest(`${engine.name}: a wall that widens to ${columns} columns as its cards shrink fills them`, async (t) => {
      const twelve = Array.from({ length: 12 }, (_, i) => card(`k${i}`, 80 + (i % 4) * 60)).join('');
      const page = await open(t, `<div id="cards" class="cards" style="width:${width}px">${twelve}</div>`);
      const wall = () => page.evaluate(() => {
        const root = document.getElementById('cards');
        return { columns: new Set([...root.children].map((node) => Math.round(node.getBoundingClientRect().left))).size,
          height: root.offsetHeight, style: root.style.cssText };
      });
      const fresh = await wall();
      assert.equal(fresh.columns, columns);
      await openNarrowThenWiden(page, width);
      // A wall that stays wrong ends the wait too; the assertion below then says how it was left.
      await page.waitForFunction((height) => document.getElementById('cards').offsetHeight === height, fresh.height, { timeout: 5000 })
        .catch(() => {});
      await passesDone(page);
      assert.deepEqual(await wall(), fresh);
      // Chromium balances the wall itself, so it is never laid out again there.
      assert.equal(await page.evaluate(() => window.relaid), engine.name === 'webkit' ? 1 : 0);
    });
  }

  engineTest(`${engine.name}: a card that shrinks in two steps leaves every column filled`, async (t) => {
    const heights = [66, 559, 278, 300, 211, 407, 542, 203, 119, 76, 217, 172, 25, 41, 140, 347, 324];
    const wall = `<div id="cards" class="cards" style="width:1680px">${heights.map((height, i) => card(`k${i}`, height)).join('')}</div>`;
    const page = await open(t, wall);
    const height = () => page.evaluate(() => document.getElementById('cards').offsetHeight);
    const fresh = await height();
    // Each step is laid out before the next, so the height kept for the middle step is also the stale one.
    for (const minHeight of ['20000px', '6500px', '']) {
      await page.evaluate((minHeight) => { document.getElementById('cards').lastElementChild.style.minHeight = minHeight; }, minHeight);
      await passesDone(page);
      await passesDone(page);
    }
    assert.equal(await height(), fresh);
  });

  engineTest(`${engine.name}: a wall that laying out again cannot shorten is tried once`, async (t) => {
    const page = await open(t, `<div id="cards" class="cards" style="width:840px">${card('a', 100)}${card('b', 100)}</div>`);
    await countRelayouts(page);
    // Not a card, so the wall is taller than its cards explain however it is laid out.
    await page.evaluate(() => document.getElementById('cards').insertAdjacentHTML('beforeend', '<div style="height:3000px;break-inside:avoid"></div>'));
    for (let i = 0; i < 3; i += 1) {
      await page.evaluate(() => window.CardColumnAlignment.attach('cards')());
      await passesDone(page);
    }
    assert.equal(await page.evaluate(() => window.relaid), 1);
  });

  engineTest(`${engine.name}: a wall laid out again leaves the page where it was scrolled`, async (t) => {
    // Text takes fewer lines in one wide column, so a wall not held at its height gets shorter than the scroll.
    const text = Array.from({ length: 16 }, (_, i) => `<div class="card">${'some words that wrap '.repeat(60 + i * 4)}</div>`).join('');
    const page = await open(t, `<div id="cards" class="cards" style="width:840px">${text}</div>`);
    const end = await page.evaluate(() => document.documentElement.scrollHeight - innerHeight);
    assert.ok(end > 0);
    await openNarrowThenWiden(page, 840);
    await page.evaluate((end) => scrollTo(0, end), end);
    await passesDone(page);
    assert.equal(await page.evaluate(() => scrollY), end);
  });
}

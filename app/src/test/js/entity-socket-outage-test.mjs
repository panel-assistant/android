import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement } from './page-transport.mjs';

// A LAN Entities page talks to its panel over the stub's `/ui` WebSocket. While the panel is down every socket
// closes as soon as it is made. The transport reopens a closed socket with backoff, but any page request reopens
// it at once, so a page that answers each `unavailable` with a request reconnects as fast as the panel refuses.
// Run: node entity-socket-outage-test.mjs <entities.js>, with transport.js beside it.

// Every socket fails this long after it is made: a refused connection on the LAN.
const FAIL_AFTER_MS = 2;
const WINDOW_MS = 3000;
// With jitter pinned at the midpoint, the transport's own backoff (1 s ceiling, doubling) waits 0.5, 1, 2 s, so
// a page that adds no reconnects of its own opens 3 sockets in the 3 s window (the build before the regression
// measured 3). The page may add one direct read when the family first turns unavailable, and the reconnect that
// read makes stacks one more backoff timer, so 3 + 2 = 5, with one connect of headroom for timer slop. The
// regression measured over a thousand in the same window.
const MAX_CONNECTS = 6;

const source = fs.readFileSync(process.argv[2], 'utf8');
function element() {
  const value = textElement();
  value.indeterminate = false;
  value.querySelector = () => element();
  value.matches = () => false;
  value.getAttribute = name => value.dataset[name.replace('data-', '')];
  return value;
}

const ids = {};
['entity-status','entity-search','entity-search-status','entity-sync','entity-activate','entity-reset','entity-action-result','entity-auto-static','entity-auto-runtime','entity-issues','entity-issues-summary','entity-issues-list','entity-issues-rescan','entity-dynamic','entity-dynamic-list'].forEach(id => { ids[id] = element(); });
const card = element();
card.dataset.filter = 'suggested';
const parts = {};
card.querySelector = selector => (parts[selector] ||= element());
card.querySelectorAll = () => [];

global.document = {
  hidden: false,
  // A LAN page on a panel that is not hardened: the transport picks the `/ui` socket door.
  body: { dataset: { uiSocket: 'ui' } },
  baseURI: 'http://panel.local:8888/entities',
  getElementById: id => ids[id],
  querySelector: () => null,
  querySelectorAll: selector => selector === '.entity-list' ? [card] : [],
  createElement: () => element(),
  createTextNode: text => { const node = element(); node.textContent = text; return node; },
};
global.location = { href: 'http://panel.local:8888/entities', origin: 'http://panel.local:8888' };
global.setInterval = () => 0;
global.confirm = () => true;
global.alert = () => {};
global.fetch = async url => { throw new Error('the socket door made an HTTP request: ' + url); };
global.window = { addEventListener() {}, parent: null };

let connects = 0;
global.WebSocket = class {
  constructor() {
    connects++;
    setTimeout(() => { if (this.onclose) this.onclose({ code: 1006 }); }, FAIL_AFTER_MS);
  }
  send() { throw new Error('sent on a socket that never opened'); }
  close() {}
};

// Pin the transport's full-jitter backoff at its midpoint so the count is the same on every run.
Math.random = () => 0.5;

loadTransport(process.argv[2]);
vm.runInThisContext(source, { filename: process.argv[2] });
await new Promise(resolve => setTimeout(resolve, WINDOW_MS));
const seen = connects;
window.PaneldTransport.close();

assert.ok(seen >= 1, 'the page never opened its socket');
assert.ok(seen <= MAX_CONNECTS, `the page opened ${seen} sockets in ${WINDOW_MS} ms while the panel refused them; the transport's backoff allows ${MAX_CONNECTS}`);
console.log(`entity socket outage: ${seen} connects in ${WINDOW_MS} ms (bound ${MAX_CONNECTS})`);
console.log('entity socket outage cases passed');
process.exit(0);

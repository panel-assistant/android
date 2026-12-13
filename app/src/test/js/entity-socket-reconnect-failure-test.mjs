import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement } from './page-transport.mjs';

// A LAN Entities page on the stub's `/ui` socket. The panel drops the socket, refuses the next one, and on the
// one after that answers the `entities` family as unavailable because its learner now throws. The page must
// read the failure once the panel answers, and must not have forced any reconnect of its own while the panel
// could not be reached: the sockets opened are the transport's own (first, refused retry, recovered retry).
// The drop comes while a list read is still held and the family has changed twice, so a refresh is waiting on
// that read: the read failing with its socket must not start the refresh before the transport reconnects.
// Run: node entity-socket-reconnect-failure-test.mjs <entities.js>, with transport.js beside it.
const failureMessage = 'Entity learning failed: IllegalStateException: entity-learning manager is closed';
const failureBody = {error:'entity_learning_failed',message:failureMessage};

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
const body = element(), message = element(), previous = element(), next = element(), selectPage = element(), selected = element(), thead = element();
const card = element();
card.dataset.filter = 'suggested';
card.querySelector = selector => ({'tbody':body,'.entity-msg':message,'.entity-prev':previous,'.entity-next':next,'.entity-select-page':selectPage,'.entity-selected':selected,'thead':thead}[selector] || null);
card.querySelectorAll = () => [];

global.document = {
  hidden: false,
  getElementById: id => ids[id],
  querySelector: () => null,
  querySelectorAll: selector => selector === '.entity-list' ? [card] : [],
  createElement: () => element(),
  createTextNode: text => { const node = element(); node.textContent = text; return node; },
};
global.setInterval = () => 0;
global.confirm = () => true;
global.alert = () => {};

global.document.body = { dataset: { uiSocket: 'ui' } };
global.document.baseURI = 'http://panel.local:8888/entities';
global.location = { href: 'http://panel.local:8888/entities', origin: 'http://panel.local:8888' };
global.fetch = async url => { throw new Error('the socket door made an HTTP request: ' + url); };
global.window = { addEventListener() {}, parent: null };
// Pin the transport's full-jitter backoff at its midpoint so the retry times are the same on every run.
Math.random = () => 0.5;

const status = {state:'active',sync_running:false,stream_entity_count:4,catalog_count:5,suggested_count:1,last_sync_at:1,db_bytes:0,auto_static:true,auto_runtime:true,apply_required:false,activation_required:false,stream_change_required:false,desired_count:4,pending_additions:0,pending_removals:0,blocking_issue_count:0,ignored_issue_count:0};
const healthy = {'dashboard.entities':{items:[],total:0},'dashboard.entities.sync':status,'dashboard.entities.issues':{items:[]}};
const sockets = [];
let failedReads = 0, statusRecovered = false, holdList = false, subscription = null, held = 0;
global.WebSocket = class {
  constructor() {
    this.number = sockets.push(this);
    // The second socket is refused, as a panel restarting its server would.
    setTimeout(() => this.number === 2 ? this.onclose({ code: 1006 }) : this.onopen(), 2);
  }
  frame(data) { this.onmessage({ data: JSON.stringify(data) }); }
  send(text) {
    const request = JSON.parse(text), id = request.command_id, broken = this.number > 2;
    setImmediate(() => {
      if (request.op === 'subscribe') {
        if (this.number === 1) subscription = id;
        this.frame({ command_id: id, outcome: 'applied', result: { subscription: id } });
        this.frame({ subscription: id, observations: [broken ? { state: 'unavailable' } : { state: 'known', value: healthy }] });
      } else if (request.op !== 'unsubscribe') {
        if (holdList && request.op === 'dashboard.entities') { held++; return; }
        const failing = broken && !(statusRecovered && request.op !== 'dashboard.entities');
        if (failing) failedReads++;
        this.frame(failing ? { command_id: id, outcome: 'failed', code: 'failed', result: failureBody } : { command_id: id, outcome: 'applied', result: healthy[request.op] });
      }
    });
  }
  close() {}
};

loadTransport(process.argv[2]);
// The family's 5 s interval runs short here; the transport's reconnect backoff keeps its real timing.
const realTimeout = global.setTimeout;
global.setTimeout = (callback, delay, ...args) => realTimeout(callback, delay === 5000 ? 20 : delay, ...args);
vm.runInThisContext(source, { filename: process.argv[2] });
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
await new Promise(resolve => setTimeout(resolve, 30));
await settle();
assert.match(ids['entity-status'].textContent, /^active/, 'healthy status did not load');
// Two changed observations: the first starts a list read the panel holds, the second waits behind it.
holdList = true;
const changed = total => sockets[0].frame({ subscription, observations: [{ state: 'known', value: { ...healthy, 'dashboard.entities': { items: [], total } } }] });
changed(1);
await settle();
changed(2);
await settle();
assert.ok(held > 0, 'the panel was not holding a list read when the socket closed');
const closedAt = Date.now();
sockets[0].onclose({ code: 1006 });
holdList = false;
await new Promise(resolve => realTimeout(resolve, 80));
assert.ok(Date.now() - closedAt < 500, 'the sample came after the transport backoff');
assert.equal(sockets.length, 1, 'the failed held read reopened the socket before the transport backoff');
// With jitter at the midpoint the transport retries after 0.5 s (refused) and then 1 s more.
const deadline = Date.now() + 5000;
while (Date.now() < deadline && !ids['entity-status'].textContent.includes(failureMessage)) await new Promise(resolve => setTimeout(resolve, 50));
await settle();
assert.ok(ids['entity-status'].textContent.includes(failureMessage), 'status lacks the learner failure: ' + ids['entity-status'].textContent);
// The panel keeps the family unavailable (only the list still fails) and sends no new observation, since its
// own value did not change: the page must still show the status that recovered.
statusRecovered = true;
await new Promise(resolve => realTimeout(resolve, 200));
await settle();
assert.match(ids['entity-status'].textContent, /^active/, 'recovered status not shown while the family stayed unavailable: ' + ids['entity-status'].textContent);
assert.ok(message.textContent.includes(failureMessage), 'list lost the learner failure: ' + message.textContent);
window.PaneldTransport.close();
assert.equal(sockets.length, 3, 'the page forced a reconnect of its own: ' + sockets.length + ' sockets');
assert.ok(failedReads >= 2, 'the page never read the failure the recovered panel answered');
console.log('entity socket reconnect failure cases passed');
process.exit(0);

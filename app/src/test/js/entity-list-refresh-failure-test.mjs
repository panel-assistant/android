import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement } from './page-transport.mjs';

// A list read that alone starts failing after a healthy load. The `entities` family fails whole when any member
// fails, so the page sees only "unavailable" and its status and issues reads still succeed: the list card must
// name the learner's failure instead of keeping its last "Showing" line, and read the list again once the
// family is known again, even when the family's value equals the one before the failure.
// Run: node entity-list-refresh-failure-test.mjs <entities.js>, with transport.js beside it.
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

let menuFocused = false;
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
  // A row's override menu holds focus while the owner is choosing.
  querySelector: selector => selector === '.entity-list select:focus' && menuFocused ? {} : null,
  querySelectorAll: selector => selector === '.entity-list' ? [card] : [],
  createElement: () => element(),
  createTextNode: text => { const node = element(); node.textContent = text; return node; },
};
global.setInterval = () => 0;
global.confirm = () => true;
global.alert = () => {};

const response = (data, status = 200) => ({ok: status >= 200 && status < 300, status, json: async () => data, text: async () => typeof data === 'string' ? data : JSON.stringify(data)});
const status = {state:'active',sync_running:false,stream_entity_count:4,catalog_count:5,suggested_count:1,last_sync_at:1,db_bytes:0,auto_static:true,auto_runtime:true,apply_required:false,activation_required:false,stream_change_required:false,desired_count:4,pending_additions:0,pending_removals:0,blocking_issue_count:0,ignored_issue_count:0};
const posts = [];
let listDelay = 0, listLoads = 0, listFails = false, learnerFails = false, networkDown = false, statusFails = false, pagedFails = false, rowsMoving = 0, searchReads = 0, pageReads = 0, twoPages = false;
global.fetch = async (url, options = {}) => {
  const method = options.method || 'GET';
  // A request that never reaches the panel rejects, as fetch does when the network is down.
  if (networkDown) throw new TypeError('Failed to fetch');
  if (url.includes('limit=')) { listLoads++; if (listDelay) await new Promise(resolve => realTimeout(resolve, listDelay)); }
  if (learnerFails && method === 'GET') return response(failureBody, 500);
  if (method === 'POST') {
    posts.push(url);
    return response(failureBody, 500);
  }
  if (statusFails && (url.endsWith('/entities/sync') || url.endsWith('/entities/issues'))) return response(failureBody, 500);
  if (url.endsWith('/entities/sync')) return response(status);
  if (url.endsWith('/entities/issues')) return response({items:[]});
  // The owner's search: its first read answers the learner failure slowly; any read after it hangs past the case.
  if (url.includes('limit=') && url.includes('q=lamp')) { await new Promise(resolve => realTimeout(resolve, searchReads++ ? POLL_MS * 100 : POLL_MS * 3)); return response(failureBody, 500); }
  // The owner's next page: its first read answers the learner failure slowly; any read after it hangs.
  if (url.includes('limit=') && url.includes('offset=100')) { await new Promise(resolve => realTimeout(resolve, pageReads++ ? POLL_MS * 100 : POLL_MS * 3)); return response(failureBody, 500); }
  if (twoPages && url.includes('limit=')) return response({items:Array.from({length:100}, (_, i) => ({entity_id:'light.l' + i})), total:101});
  if (pagedFails && url.includes('limit=')) return response(failureBody, 500);
  if (rowsMoving && url.includes('/dashboard/entities') && !url.includes('limit=')) return response({items:[{entity_id:'light.x',rate:rowsMoving++}],total:1});
  if (url.includes('/dashboard/entities')) return listFails ? response(failureBody, 500) : response({items:[],total:0});
  throw new Error('unexpected request ' + method + ' ' + url);
};

global.window = {};

loadTransport(process.argv[2]);

vm.runInThisContext(source, {filename: process.argv[2]});
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
const realTimeout = global.setTimeout;
// The family polls at its 5 s floor; a short stand-in keeps the case fast without changing the order of events.
const FLOOR_MS = 5000, POLL_MS = 20;
global.setTimeout = (callback, delay, ...args) => realTimeout(callback, delay === FLOOR_MS ? POLL_MS : delay, ...args);
const polls = async count => { for (let i = 0; i < count; i++) { await new Promise(resolve => realTimeout(resolve, POLL_MS * 2)); await settle(); } };
await settle();
await polls(2);
assert.match(message.textContent, /^Showing /, 'healthy list did not load');
listFails = true;
await polls(4);
assert.ok(message.textContent.includes('This list could not be loaded'), 'active list kept stale text: ' + message.textContent);
assert.ok(message.textContent.includes(failureMessage), 'active list lost the learner diagnostic: ' + message.textContent);
assert.ok(ids['entity-status'].textContent.startsWith('active'), 'status should stay readable: ' + ids['entity-status'].textContent);
// While the family stays unavailable, which reads fail can change: status and issues start failing too, and
// later recover while the list still fails. The family reports neither change; the page must show both.
statusFails = true;
await polls(4);
assert.ok(ids['entity-status'].textContent.includes(failureMessage), 'status failure inside a failing family not shown: ' + ids['entity-status'].textContent);
assert.ok(ids['entity-issues-summary'].textContent.includes(failureMessage), 'issues failure inside a failing family not shown: ' + ids['entity-issues-summary'].textContent);
statusFails = false;
await polls(4);
assert.ok(ids['entity-status'].textContent.startsWith('active'), 'recovered status inside a failing family not shown: ' + ids['entity-status'].textContent);
assert.ok(message.textContent.includes(failureMessage), 'list failure lost: ' + message.textContent);
// A list read slower than the family's interval still lands: the next round waits for it.
listFails = false;
await polls(4);
assert.match(message.textContent, /^Showing /, 'list did not recover before the slow case: ' + message.textContent);
listDelay = POLL_MS * 3;
listFails = true;
await polls(10);
assert.ok(message.textContent.includes(failureMessage), 'a slow failing list never landed: ' + message.textContent);
listDelay = 0;
// The same while the family stays healthy: its rows move every poll, each asking for the lists again, and a
// slow paged read must still land rather than be replaced by the next poll's read.
listFails = false;
await polls(4);
assert.match(message.textContent, /^Showing /, 'list did not recover before the healthy slow case: ' + message.textContent);
rowsMoving = 1;
listDelay = POLL_MS * 3;
pagedFails = true;
await polls(10);
assert.ok(message.textContent.includes(failureMessage), 'a slow failing list behind healthy polls never landed: ' + message.textContent);
listDelay = 0;
pagedFails = false;
rowsMoving = 0;
await polls(4);
// The owner searches while healthy polls keep asking for the lists: the search's answer is shown, not replaced
// by an automatic read started while it was pending.
ids['entity-search'].value = 'lamp';
await ids['entity-search'].fire('input');
// Rows start moving once the search's read is under way (after the 250 ms typing pause).
await new Promise(resolve => realTimeout(resolve, 300));
rowsMoving = 1;
await polls(10);
assert.ok(message.textContent.includes(failureMessage), 'the search\'s failure was dropped: ' + message.textContent);
rowsMoving = 0;
ids['entity-search'].value = '';
await ids['entity-search'].fire('input');
await polls(20);
// The same through Next page: an automatic read queued meanwhile must not replace the owner's pending page.
twoPages = true;
rowsMoving = 1;
await polls(2);
rowsMoving = 0;
await polls(4);
assert.match(message.textContent, /of 101$/, 'first page did not load: ' + message.textContent);
await next.fire('click');
await new Promise(resolve => realTimeout(resolve, 5));
rowsMoving = 1;
await polls(10);
assert.ok(message.textContent.includes(failureMessage), 'the next page\'s failure was dropped: ' + message.textContent);
rowsMoving = 0;
twoPages = false;
await previous.fire('click');
await polls(20);
// A hidden page stops reading, as its subscriptions do. It is hidden while a slow list read is pending and
// moving rows have queued a refresh behind it: that read landing must not start the refresh while hidden.
rowsMoving = 1;
listDelay = POLL_MS * 3;
await polls(1);
document.hidden = true;
const loadsWhenHidden = listLoads;
await polls(6);
assert.equal(listLoads, loadsWhenHidden, 'a hidden page kept reading the lists');
rowsMoving = 0;
listDelay = 0;
document.hidden = false;
listFails = false;
await polls(4);
assert.match(message.textContent, /^Showing /, 'list stayed unavailable after the family recovered: ' + message.textContent);
// The same while the owner holds a row's menu open: the list is not redrawn under the pointer, and is read
// again once focus leaves the table, though the family's value no longer changes.
listFails = true;
await polls(4);
assert.ok(message.textContent.includes(failureMessage), 'second failure not shown: ' + message.textContent);
menuFocused = true;
listFails = false;
await polls(4);
assert.ok(message.textContent.includes(failureMessage), 'list redrawn while a menu had focus: ' + message.textContent);
menuFocused = false;
await body.fire('focusout');
await polls(2);
assert.match(message.textContent, /^Showing /, 'list stayed unavailable after focus left: ' + message.textContent);
// The panel cannot be reached for a while, then answers again with its learner failing on every read. The
// answer after the outage is a different failure and must be read, not taken for more of the outage.
networkDown = true;
await polls(4);
assert.match(ids['entity-status'].textContent, /could not be read from the panel.*reload this page\.$/, 'an outage was read as a panel answer: ' + ids['entity-status'].textContent);
networkDown = false;
learnerFails = true;
await polls(4);
assert.ok(ids['entity-status'].textContent.includes(failureMessage), 'status after the outage lacks the learner failure: ' + ids['entity-status'].textContent);
assert.ok(ids['entity-issues-summary'].textContent.includes(failureMessage), 'issues after the outage lack the learner failure: ' + ids['entity-issues-summary'].textContent);
assert.ok(message.textContent.includes(failureMessage), 'list after the outage lacks the learner failure: ' + message.textContent);
window.PaneldTransport.close();
console.log('entity list refresh failure cases passed');
process.exit(0);

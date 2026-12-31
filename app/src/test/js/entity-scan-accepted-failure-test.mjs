import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement } from './page-transport.mjs';

// A scan the panel started (202) whose status it then could not read: the reply carries the learner's failure.
// The page must keep that diagnostic and must not call the scan complete from status it never saw change.
// Run: node entity-scan-accepted-failure-test.mjs <entities.js>, with transport.js beside it.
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

const response = (data, status = 200) => ({ok: status >= 200 && status < 300, status, json: async () => data, text: async () => typeof data === 'string' ? data : JSON.stringify(data)});
let status = {state:'active',sync_running:false,stream_entity_count:4,catalog_count:5,suggested_count:1,last_sync_at:1,db_bytes:0,auto_static:true,auto_runtime:true,apply_required:false,activation_required:false,stream_change_required:false,desired_count:4,pending_additions:0,pending_removals:0,blocking_issue_count:0,ignored_issue_count:0};
const posts = [];
let statusReadable = true, reachable = true, runningReads = 0;
// What the panel does when a scan is posted: by default it starts one whose status it cannot then read.
let onScan = () => response(failureBody, 202);
global.fetch = async (url, options = {}) => {
  if (!reachable) throw new Error('offline');
  const method = options.method || 'GET';
  if (method === 'POST') {
    posts.push(url);
    return onScan();
  }
  if (statusReadable && url.endsWith('/entities/sync')) return response(runningReads-- > 0 ? {...status, sync_running:true} : status);
  if (url.endsWith('/entities/issues')) return response({items:[]});
  if (url.includes('/dashboard/entities')) return response({items:[],total:0});
  throw new Error('unexpected request ' + method + ' ' + url);
};

global.window = {};

loadTransport(process.argv[2]);

vm.runInThisContext(source, {filename: process.argv[2]});
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
const realTimeout = global.setTimeout;
// The scan's 60 s wait and the family's 5 s poll run short; their order is unchanged.
global.setTimeout = (callback, delay, ...args) => realTimeout(callback, delay === 60000 ? 200 : delay === 5000 ? 20 : delay, ...args);
await settle();
await ids['entity-sync'].fire('click');
await settle();
const result = () => ids['entity-action-result'].textContent;
assert.ok(result().includes(failureMessage), 'accepted scan dropped its status-read diagnostic');
assert.ok(result().startsWith('The panel has not reported how this scan ended'), 'an unobserved scan was reported finished: ' + result());
assert.deepEqual(posts, ['api/v1/dashboard/entities/sync']);

// A failure shown before the scan is not this scan's outcome: the panel still reports the earlier error and
// the scan was never seen running, so the started scan's own diagnostic stays in front.
status = {...status, state:'degraded', error:'previous scan failure'};
await ids['entity-sync'].fire('click');
await settle();
assert.ok(result().startsWith('The panel has not reported how this scan ended') && result().includes(failureMessage), 'an earlier failure was reported as this scan\'s: ' + result());
assert.ok(!result().includes('previous scan failure'), 'an earlier failure was reported as this scan\'s: ' + result());

// A scan the panel reports running and then failing with the same error as before did fail again.
onScan = () => { const running = {...status, sync_running:true}; return response(running, 202); };
await ids['entity-sync'].fire('click');
await settle();
assert.ok(result().startsWith('The scan did not finish') && result().includes('previous scan failure'), 'a repeated failure was not reported: ' + result());

// The same when the start's answer could not carry the status: the scan is seen running on the panel first.
onScan = () => { runningReads = 1; return response(failureBody, 202); };
await ids['entity-sync'].fire('click');
await settle();
assert.ok(result().startsWith('The scan did not finish') && result().includes('previous scan failure'), 'a failure after the scan was seen running was not reported: ' + result());

// A failure keeps its cause even while safety checks are waiting, which the panel reports as 'blocked'.
status = {...status, state:'blocked', automatic_activation_blocked:true, blocking_issue_count:1, error:'Home Assistant credential rejected', problem:'authentication'};
await ids['entity-sync'].fire('click');
await settle();
assert.ok(result().startsWith("Home Assistant did not accept this panel's sign-in"), 'a rejected sign-in was not named: ' + result());

// The panel goes out of reach during a scan last seen running: nothing says that scan still runs.
status = {...status, state:'active', automatic_activation_blocked:false, blocking_issue_count:0, error:'', problem:null};
onScan = () => { runningReads = Infinity; realTimeout(() => { reachable = false; }, 60); return response({...status, sync_running:true}, 202); };
await ids['entity-sync'].fire('click');
await settle();
assert.ok(result().startsWith('The panel has not reported how this scan ended'), 'an unreachable panel was reported still scanning: ' + result());
window.PaneldTransport.close();
console.log('entity accepted scan failure cases passed');
process.exit(0);

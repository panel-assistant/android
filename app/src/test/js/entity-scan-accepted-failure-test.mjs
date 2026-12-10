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
const status = {state:'active',sync_running:false,stream_entity_count:4,catalog_count:5,suggested_count:1,last_sync_at:1,db_bytes:0,auto_static:true,auto_runtime:true,apply_required:false,activation_required:false,stream_change_required:false,desired_count:4,pending_additions:0,pending_removals:0,blocking_issue_count:0,ignored_issue_count:0};
const posts = [];
let statusReadable = true;
global.fetch = async (url, options = {}) => {
  const method = options.method || 'GET';
  if (method === 'POST') {
    posts.push(url);
    return response(failureBody, 202);
  }
  if (statusReadable && url.endsWith('/entities/sync')) return response(status);
  if (url.endsWith('/entities/issues')) return response({items:[]});
  if (url.includes('/dashboard/entities')) return response({items:[],total:0});
  throw new Error('unexpected request ' + method + ' ' + url);
};

global.window = {};

loadTransport(process.argv[2]);

vm.runInThisContext(source, {filename: process.argv[2]});
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
const realTimeout = global.setTimeout;
global.setTimeout = (callback, delay, ...args) => realTimeout(callback, delay === 60000 ? 10 : delay, ...args);
await settle();
await ids['entity-sync'].fire('click');
await settle();
window.PaneldTransport.close();
assert.ok(ids['entity-action-result'].textContent.includes(failureMessage), 'accepted scan dropped its status-read diagnostic');
assert.ok(ids['entity-action-result'].textContent.startsWith('Scan is still running'), 'an unobserved scan was reported finished: ' + ids['entity-action-result'].textContent);
assert.deepEqual(posts, ['api/v1/dashboard/entities/sync']);
console.log('entity accepted scan failure cases passed');
process.exit(0);

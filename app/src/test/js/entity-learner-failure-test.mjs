import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement } from './page-transport.mjs';

// When the panel's entity learner throws, every entity route answers HTTP 500 with this body; the page must
// show the server's message beside its own label rather than nothing, "null" or the raw JSON.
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
let statusReadable = false;
global.fetch = async (url, options = {}) => {
  const method = options.method || 'GET';
  if (method === 'POST') {
    posts.push(url);
    return response(failureBody, 500);
  }
  if (statusReadable && url.endsWith('/entities/sync')) return response(status);
  if (url.includes('/dashboard/entities')) return response(failureBody, 500);
  throw new Error('unexpected request ' + method + ' ' + url);
};

global.window = {};

loadTransport(process.argv[2]);

vm.runInThisContext(source, {filename: process.argv[2]});
const settle = async () => { for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve)); };
await settle();

const listText = message.textContent;
assert.match(listText, /This list could not be loaded/, 'failed list read did not say the list is unavailable: ' + listText);
assert.ok(listText.includes(failureMessage), 'failed list read did not show the server message: ' + listText);

// The status line on a freshly opened page already names the failure, before anyone presses Scan.
const loadedStatus = ids['entity-status'].textContent;
assert.match(loadedStatus, /entity status could not be read/, 'status at load did not say it is unavailable: ' + loadedStatus);
assert.ok(loadedStatus.includes(failureMessage), 'status at load did not show the server message: ' + loadedStatus);
// A scan first reads the status; that read fails, so the scan does not start and the status line says why.
await ids['entity-sync'].fire('click');
await settle();
assert.deepEqual(posts, [], 'a scan was sent without a readable status');
const statusText = ids['entity-status'].textContent;
assert.match(statusText, /entity status could not be read/, 'failed status read did not say the status is unavailable: ' + statusText);
assert.ok(statusText.includes(failureMessage), 'failed status read did not show the server message: ' + statusText);

// With the status readable again, the scan request itself fails.
statusReadable = true;
await ids['entity-sync'].fire('click');
await settle();
assert.deepEqual(posts, ['api/v1/dashboard/entities/sync'], 'the scan request was not sent');
const scanText = ids['entity-action-result'].textContent;
assert.match(scanText, /could not start the scan/, 'failed scan did not say it failed to start: ' + scanText);
assert.ok(scanText.includes(failureMessage), 'failed scan did not show the server message: ' + scanText);
assert.ok(!scanText.includes('null'), 'failed scan showed "null": ' + scanText);
assert.ok(!scanText.includes('{"error"'), 'failed scan showed the raw JSON body: ' + scanText);

window.PaneldTransport.close();
console.log('entity learner failure cases passed');
process.exit(0);

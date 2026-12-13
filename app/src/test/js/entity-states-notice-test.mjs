// The Entities page after a scan that read the catalogue around a failed /api/states.
//
// Home Assistant answers /api/states with HTTP 500 when one entity's attributes cannot be serialised, and
// the panel then reads the entities over the WebSocket instead. The scan succeeds, so the status line has
// no error; it must still name Home Assistant's failure, so the owner can find the entity in its log.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import { loadTransport, textElement as element } from './page-transport.mjs';

const source = fs.readFileSync(process.argv[2], 'utf8');

async function render(status) {
  const ids = {};
  for (const id of ['entity-status', 'entity-search', 'entity-search-status', 'entity-sync', 'entity-activate',
    'entity-reset', 'entity-action-result', 'entity-auto-static', 'entity-auto-runtime', 'entity-issues',
    'entity-issues-summary', 'entity-issues-list', 'entity-issues-rescan', 'entity-dynamic', 'entity-dynamic-list']) {
    ids[id] = element(id);
  }
  // Each render is a fresh page: end the previous page's subscriptions as unloading it would.
  if (global.window && global.window.PaneldTransport) global.window.PaneldTransport.close();
  global.window = { innerHeight: 800, matchMedia: () => ({ matches: false }) };
  global.document = {
    hidden: false,
    documentElement: { clientHeight: 800 },
    getElementById: (id) => ids[id],
    querySelector: () => null,
    querySelectorAll: () => [],
    createElement: (tag) => element(tag),
    createTextNode: (text) => { const node = element('#text'); node.textContent = text; return node; },
  };
  global.setInterval = () => 0;
  global.confirm = () => false;
  global.alert = () => {};
  const response = (data) => ({ ok: true, status: 200, json: async () => data, text: async () => '' });
  global.fetch = async (url) => {
    if (url.includes('/entities/issues')) {
      return response({
        dashboard_issue_count: 0, blocking_issue_count: 0, ignored_issue_count: 0, items: [], dynamic_expressions: [],
      });
    }
    return response({
      state: 'active', stream_entity_count: 4, stream_mode: 'filtered', catalog_count: 442,
      suggested_count: 0, blocking_issue_count: 0, ignored_issue_count: 0,
      unresolved_count: 0, last_sync_at: 0, db_bytes: 0, error: '', ...status,
    });
  };
  loadTransport(process.argv[2]);
  vm.runInThisContext(source, { filename: process.argv[2] });
  await new Promise((resolve) => setImmediate(resolve));
  await new Promise((resolve) => setImmediate(resolve));
  return ids;
}

const notice = 'Home Assistant answered /api/states with HTTP 500 Internal Server Error, so Panel Assistant read the entities over its WebSocket instead.';

let ids = await render({ states_notice: notice });
assert.ok(ids['entity-status'].textContent.includes(notice), 'the status line names the /api/states failure');
assert.ok(ids['entity-status'].querySelectorAll('.hot').some((node) => node.textContent === notice), 'the notice has warning emphasis');

ids = await render({ states_notice: null });
assert.ok(!ids['entity-status'].textContent.includes('/api/states'), 'a scan that read /api/states says nothing about it');

if (global.window && global.window.PaneldTransport) global.window.PaneldTransport.close();
console.log('entity states notice cases passed');

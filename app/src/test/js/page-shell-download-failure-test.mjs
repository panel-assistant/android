import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';

// The page shell's download script, as the panel serves it: over the stub's socket or the sidebar relay a link
// naming an operation (data-op) is fetched through the page transport. A failed answer is reported in an alert,
// which says so and adds the panel's message when the answer carries one.
// Run: node page-shell-download-failure-test.mjs <file holding the served script's text>.
const script = fs.readFileSync(process.argv[2], 'utf8');

let onClick = null;
const alerts = [];
let reply = null;
global.document = {
  addEventListener: (type, handler) => { if (type === 'click') onClick = handler; },
  body: { hasAttribute: name => name === 'data-ui-socket' },
};
global.window = {
  alert: text => alerts.push(text),
  open: () => { throw new Error('a same-tab link opened a window'); },
  PaneldTransport: { request: async () => reply },
};
// In a browser the window's properties are globals; the script names the transport both ways.
global.PaneldTransport = window.PaneldTransport;
vm.runInThisContext(script);
assert.ok(onClick, 'the script registered no click handler');

const link = { target: '', getAttribute: name => ({ 'data-op': 'dashboard.entities.export', 'data-file': 'ha-paneld-entities.json' })[name] ?? null, hasAttribute: () => false };
async function click(answer) {
  reply = answer;
  alerts.length = 0;
  onClick({ target: { closest: () => link }, defaultPrevented: false, button: 0, preventDefault() {} });
  for (let i = 0; i < 5; i++) await new Promise(resolve => setImmediate(resolve));
  return alerts.slice();
}

const failed = 'The file could not be downloaded. Try again.';
const message = 'Entity learning failed: IllegalStateException: entity-learning manager is closed';
assert.deepEqual(await click({ outcome: 'failed', code: 'failed', status: 500, result: { error: 'entity_learning_failed', message } }), [`${failed}\n\n${message}`]);
// An answer without a message says only that the download failed, never a bare code.
assert.deepEqual(await click({ outcome: 'failed', code: 'failed', result: null }), [failed]);
assert.deepEqual(await click({ outcome: 'refused', code: 'invalid_value', result: 'bad request\n' }), [failed]);
assert.deepEqual(await click({ outcome: 'failed', code: 'failed', result: {} }), [failed]);
console.log('page shell download failure cases passed');
process.exit(0);

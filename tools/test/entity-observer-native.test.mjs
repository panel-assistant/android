import assert from 'node:assert/strict';
import test from 'node:test';
import {createEntityObserverNativePort} from '../../app/src/main/assets/entity-observer-native.mjs';

const document = 'document-a', handle = 'captured-native-handle';
const source = {version: 'pa-lovelace-source-v1', hash: 'c'.repeat(64)};
const begin = {request: 'entity-load-1', dashboard: 'lovelace', view: 'main'};
const result = (request, value) => JSON.stringify({v: 1, document: request.document, id: request.id, result: value});
const fixture = options => {
  const sent = [];
  const port = createEntityObserverNativePort({document, post(raw) { sent.push(raw); }, ...options});
  return {...port, sent, request: index => JSON.parse(sent[index])};
};

test('explicit construction installs nothing and each method preserves its captured arguments', async () => {
  const f = fixture();
  assert.deepEqual(f.sent, []);
  const first = f.native.begin(begin), one = f.request(0);
  assert.deepEqual(one, {v: 1, document, id: 1, method: 'begin', params: begin});
  const ready = {...begin, handle, nonce: 'native-nonce', life: 'accepted-life', context: 'lease'};
  assert.equal(f.receive(result(one, ready)), true);
  assert.deepEqual(await first, ready);
  const raw = '{"type":"entityLearningAccesses","payload":{"accessed":{"light.one":3},"missing":["light.one"]}}';
  for (const [method, params] of [['capture', {handle, source}], ['callback', {handle, raw}], ['sourceError', {handle, error: 'retired'}]]) {
    const pending = f.native[method](params), request = f.request(f.sent.length - 1);
    assert.equal(request.method, method); assert.deepEqual(request.params, params);
    assert.equal(f.receive(result(request, {handle, accepted: true})), true);
    assert.deepEqual(await pending, {handle, accepted: true});
  }
  assert.deepEqual(f.sent.map(text => JSON.parse(text).id), [1, 2, 3, 4]);
  f.close();
});

test('mounted cohort has its own RPC and accepts only a whole finite membership', async () => {
  const f = fixture();
  const cohort = {handle, slot: '/views/0/cards/0', generation: 1, library: 'c'.repeat(64), ids: ['sensor.mounted']};
  const intake = {handle, accepted: true, consumption: '00000000-0000-0000-0000-000000000001'};
  const pending = f.native.cohort(cohort);
  const request = f.request(0);
  assert.deepEqual(request, {v: 1, document, id: 1, method: 'cohort', params: cohort});
  assert.equal(f.receive(result(request, intake)), true);
  assert.deepEqual(await pending, intake);
  for (const params of [
    {...cohort, nonce: 'invented'}, {...cohort, slot: '/views/0/cards/1'}, {...cohort, generation: 0},
    {...cohort, generation: Number.MAX_SAFE_INTEGER + 1}, {...cohort, library: 'x'.repeat(64)},
    {...cohort, ids: []}, {...cohort, ids: ['sensor.mounted', 'sensor.mounted']}, {...cohort, ids: ['Sensor.mounted']},
    {...cohort, ids: Array.from({length: 251}, (_, i) => `sensor.entity_${i}`)},
  ]) await assert.rejects(f.native.cohort(params), /entity_observer_invalid_request/);
  assert.equal(f.sent.length, 1);
  f.close();
});

test('wrong document, unknown id and delayed replies cannot consume or close current calls', async () => {
  const f = fixture(), pending = f.native.begin(begin), request = f.request(0);
  assert.equal(f.receive(result({...request, document: 'retired-document'}, {handle})), false);
  assert.equal(f.receive(result({...request, id: 900}, {handle})), false);
  assert.equal(f.receive(result(request, null)), true);
  assert.equal(await pending, null);
  assert.equal(f.receive(result(request, {handle: 'late'})), false);
  const next = f.native.capture({handle, source}), second = f.request(1);
  assert.equal(f.receive(result(second, {handle, accepted: false})), true);
  assert.deepEqual(await next, {handle, accepted: false});
  f.close();
});

test('close rejects pending calls and posts exactly one disposal for its original document', async () => {
  const f = fixture(), pending = f.native.begin(begin);
  const refusal = assert.rejects(pending, /entity_observer_closed/);
  f.close(); f.close();
  await refusal;
  assert.equal(f.sent.length, 2);
  assert.deepEqual(f.request(1), {v: 1, document, id: 2, method: 'close', params: {}});
  assert.equal(f.receive(result(f.request(0), {handle})), false);
  await assert.rejects(f.native.begin(begin), /entity_observer_closed/);
  assert.equal(f.sent.length, 2);
});

for (const deadline of ['native', 'page']) {
  test(`a ${deadline} timeout rejects only that begin and the document can begin again`, async t => {
    t.mock.timers.enable({apis: ['setTimeout']});
    const f = fixture(), expired = assert.rejects(f.native.begin(begin), /entity_observer_timeout/);
    t.mock.timers.tick(100);
    const other = f.native.callback({handle, raw: 'pending'});
    if (deadline === 'native') f.receive(JSON.stringify({v: 1, document, id: 1, error: 'timeout'}));
    else t.mock.timers.tick(1800);
    await expired;
    assert.equal(f.receive(result(f.request(1), {accepted: true})), true);
    assert.deepEqual(await other, {accepted: true});
    const retry = f.native.begin({...begin, request: 'retry'});
    assert.equal(f.receive(result(f.request(0), {handle: 'late'})), false);
    assert.equal(f.receive(result(f.request(2), {handle})), true);
    assert.deepEqual(await retry, {handle});
    f.close();
  });
}

test('timeout fails closed using controlled time, while successful replies clear their timers', async t => {
  t.mock.timers.enable({apis: ['setTimeout']});
  const f = fixture({timeoutMs: 1900}), first = f.native.begin(begin), request = f.request(0);
  f.receive(result(request, {handle})); await first;
  t.mock.timers.tick(1900);
  assert.equal(f.sent.length, 1, 'settled timer must not dispose the document');
  const pending = f.native.capture({handle, source});
  const refusal = assert.rejects(pending, /entity_observer_timeout/);
  t.mock.timers.tick(1900); await refusal;
  assert.equal(f.request(2).method, 'close');
  await assert.rejects(f.native.begin(begin), /entity_observer_closed/);
});

test('at most eight promises remain outstanding and a released slot can be reused', async () => {
  const f = fixture(), pending = [];
  for (let i = 0; i < 8; i++) pending.push(f.native.callback({handle, raw: `raw-${i}`}));
  await assert.rejects(f.native.begin(begin), /entity_observer_busy/);
  assert.equal(f.sent.length, 8);
  f.receive(result(f.request(0), {handle, accepted: true})); await pending.shift();
  pending.push(f.native.begin(begin));
  assert.equal(f.request(8).id, 9);
  for (let i = 1; i < 9; i++) f.receive(result(f.request(i), null));
  await Promise.all(pending); f.close();
});

test('whole RPC envelope is measured after JSON escaping and exact limit differs from raw guard', async () => {
  const f = fixture();
  const raw = '\u0000'.repeat(66560), pending = f.native.callback({handle, raw});
  const encoded = f.sent[0];
  assert.ok(encoded.length > 66560 && encoded.length <= 400000);
  assert.equal(f.request(0).params.raw, raw, 'no parsing, prefixing, flattening or truncation');
  f.receive(result(f.request(0), {handle, accepted: false})); await pending;
  const empty = JSON.stringify({v: 1, document, id: 2, method: 'callback', params: {handle, raw: ''}}).length;
  const exactRaw = 'x'.repeat(400000 - empty);
  const exact = f.native.callback({handle, raw: exactRaw});
  assert.equal(f.sent[1].length, 400000);
  f.receive(result(f.request(1), {handle, accepted: false})); await exact;
  await assert.rejects(f.native.callback({handle, raw: `${exactRaw}x`}), /entity_observer_invalid_request/);
  assert.equal(f.sent.length, 2);
  f.close();
});

test('invalid method params are rejected before transport without coercion', async () => {
  const f = fixture();
  for (const [method, params] of [
    ['begin', {...begin, extra: true}], ['begin', {...begin, request: 'x'.repeat(129)}],
    ['begin', {...begin, dashboard: '../settings'}], ['begin', {...begin, view: '\ud800'}],
    ['capture', {handle, source: {...source, hash: 'C'.repeat(64)}}],
    ['callback', {handle, raw: 4}], ['sourceError', {handle, error: {message: 'not a string'}}],
  ]) await assert.rejects(f.native[method](params), /entity_observer_invalid_request/);
  assert.equal(f.sent.length, 0);
  f.close();
});

test('matching malformed replies and fixed native errors fail closed without reflecting payloads', async () => {
  for (const extra of [{v: 2, result: {}}, {v: 1, result: []}, {v: 1, error: 'raw-private-detail'}, {v: 1, error: 'failed'}]) {
    const f = fixture(), pending = f.native.begin(begin), request = f.request(0);
    const refusal = assert.rejects(pending, /entity_observer_(invalid_request|failed)/);
    assert.equal(f.receive(JSON.stringify({document, id: request.id, ...extra})), true);
    await refusal;
    assert.equal(f.request(1).method, 'close');
    assert.equal(f.sent.some(text => text.includes('raw-private-detail')), false);
  }
});

test('oversized or unparseable replies have no authority and cannot escape the input ceiling', async () => {
  const f = fixture(), pending = f.native.begin(begin), request = f.request(0);
  assert.equal(f.receive(' '.repeat(8193)), false);
  assert.equal(f.receive('broken JSON'), false);
  assert.equal(f.receive(result(request, {handle})), true);
  assert.deepEqual(await pending, {handle}); f.close();
});

test('synchronous and asynchronous post failures reject and dispose only this document', async () => {
  for (const asyncFailure of [false, true]) {
    const sent = [], f = createEntityObserverNativePort({document, post(raw) {
      sent.push(JSON.parse(raw));
      if (sent.length === 1) { if (asyncFailure) return Promise.reject(Error('transport failure')); throw Error('transport failure'); }
    }});
    await assert.rejects(f.native.begin(begin), /entity_observer_failed/);
    assert.equal(sent[1].document, document); assert.equal(sent[1].method, 'close');
    await assert.rejects(f.native.begin(begin), /entity_observer_closed/);
  }
});

test('invalid construction never creates a transport or permits a timeout beyond the loader bound', () => {
  for (const options of [{document: '', post() {}}, {document, post: null}, {document, post() {}, timeoutMs: 1901},
    {document, post() {}, timeoutMs: 0}, {document, post() {}, timeoutMs: NaN}]) {
    assert.throws(() => createEntityObserverNativePort(options), /Invalid entity observer channel/);
  }
});

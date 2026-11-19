import assert from 'node:assert/strict';
import {createHash, webcrypto} from 'node:crypto';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';
import {createSourceCodec} from '../../app/src/main/assets/entity-observer-codec.mjs';

const fixtures = JSON.parse(readFileSync(new URL('./fixtures/entity-observer-codec-vectors.json', import.meta.url), 'utf8'));
const portable = createSourceCodec({crypto: null});
const native = createSourceCodec({crypto: webcrypto});
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const hex = bytes => Buffer.from(bytes).toString('hex');

test('fixed cross-language vectors pin exact semantic bytes and both hash paths', async () => {
  assert.equal(fixtures.vectors.length, 18);
  for (const vector of fixtures.vectors) {
    // JSON.stringify normalizes -0, so preserve this numeric input explicitly.
    const value = vector.negativeZero ? -0 : vector.value;
    if (vector.negativeZero) assert.equal(Object.is(value, -0), true);
    assert.equal(hex(portable.encode(value)), vector.encodedHex, vector.name);
    assert.equal(hex(native.encode(value)), vector.encodedHex, vector.name);
    const expected = {version: fixtures.version, hash: vector.hash};
    assert.deepEqual(await portable.identity(value), expected, vector.name);
    assert.deepEqual(await native.identity(value), expected, vector.name);
  }
});

test('canonical objects retain shared values while array order and Unicode spelling remain significant', () => {
  const shared = {x: [1, 'é']};
  assert.deepEqual(portable.encode([shared, shared]), portable.encode([{x: [1, 'é']}, {x: [1, 'é']}]));
  assert.deepEqual(portable.encode({a: 1, b: 2}), portable.encode({b: 2, a: 1}));
  assert.deepEqual(portable.encode(Object.assign(Object.create(null), {a: 1})), portable.encode({a: 1}));
  assert.deepEqual(portable.encode(Object.freeze({x: Object.freeze([1])})), portable.encode({x: [1]}));
  assert.notDeepEqual(portable.encode([1, 2]), portable.encode([2, 1]));
  assert.notDeepEqual(portable.encode('é'), portable.encode('e\u0301'));
  assert.deepEqual(portable.encode(-0), portable.encode(0));
});

test('unsupported values and property descriptors refuse without invoking accessors', async () => {
  let gets = 0;
  const getter = {}, arrayGetter = [null], hidden = {}, extra = [];
  Object.defineProperty(getter, 'x', {enumerable: true, get() { gets++; throw Error('getter'); }});
  Object.defineProperty(arrayGetter, '0', {get() { gets++; throw Error('array getter'); }});
  Object.defineProperty(hidden, 'x', {value: 1});
  extra.x = 1;
  const cycle = []; cycle.push(cycle);
  const objectCycle = {}; objectCycle.self = objectCycle;
  const hostile = new Proxy({}, {ownKeys() { throw Error('own keys'); }});
  const rejected = [undefined, () => {}, 1n, Symbol('value'), new Date(), new Number(1), new String('x'),
    new Uint8Array(), Object.create({x: 1}), getter, arrayGetter, hidden, extra, Array(1), [undefined],
    {x: undefined}, {[Symbol('key')]: 1}, cycle, objectCycle, hostile, Infinity, -Infinity, NaN,
    2 ** 53, -(2 ** 53), '\ud800', '\udfff', 'x\ud800x', {'\ud800': 1}];
  for (const value of rejected) {
    assert.equal(portable.encode(value), null);
    assert.equal(await portable.identity(value), null);
  }
  assert.equal(gets, 0);
});

test('depth and value limits include containers, keys and repeated occurrences', () => {
  for (const wrap of [value => [value], value => ({child: value})]) {
    let value = null;
    for (let depth = 0; depth < 64; depth++) value = wrap(value);
    assert.notEqual(portable.encode(value), null);
    assert.equal(portable.encode(wrap(value)), null);
  }
  assert.notEqual(portable.encode(Array(99999).fill(null)), null);
  assert.equal(portable.encode(Array(100000).fill(null)), null);
  const entries = Object.fromEntries(Array.from({length: 49999}, (_, i) => [String(i), null]));
  assert.notEqual(portable.encode([entries]), null);
  assert.equal(portable.encode([entries, null]), null);
});

test('the four MiB boundary includes prefix and headers for ASCII, multibyte and astral text', async () => {
  for (const character of ['a', 'é', '🙂']) {
    const width = Buffer.byteLength(character), payloadBytes = 4194273;
    const value = character.repeat(Math.floor(payloadBytes / width)) + 'a'.repeat(payloadBytes % width);
    const bytes = portable.encode(value);
    assert.equal(bytes.length, 4194304);
    assert.deepEqual(native.encode(value), bytes);
    assert.equal((await portable.identity(value)).hash, hash(bytes));
    assert.equal(portable.encode(value + 'a'), null);
    assert.equal(await portable.identity(value + 'a'), null);
  }
});

test('portable digest matches an independent SHA-256 across short and multi-block encodings', async () => {
  for (const size of [0, 1, 25, 26, 32, 33, 55, 56, 63, 64, 65, 119, 120, 127, 128, 129, 1024]) {
    const value = 'x'.repeat(size), bytes = portable.encode(value);
    assert.equal((await portable.identity(value)).hash, hash(bytes), `source characters=${size}`);
  }
  for (const value of [Number.MIN_VALUE, -Number.MIN_VALUE, 2 ** -1022, Number.MAX_SAFE_INTEGER, -Number.MAX_SAFE_INTEGER]) {
    assert.equal((await portable.identity(value)).hash, hash(portable.encode(value)));
  }
});

test('snapshot is synchronous and independently returned bytes cannot mutate an awaiting digest', async () => {
  let finish, captured;
  const codec = createSourceCodec({crypto: {subtle: {digest(algorithm, bytes) {
    captured = bytes;
    return new Promise(resolve => { finish = () => resolve(webcrypto.subtle.digest(algorithm, bytes)); });
  }}}});
  const value = {views: [{title: 'before'}]}, expected = hash(portable.encode(value));
  const independent = codec.encode(value), pending = codec.identity(value);
  independent.fill(255);
  value.views[0].title = 'after';
  assert.deepEqual(captured, portable.encode({views: [{title: 'before'}]}));
  finish();
  const result = await pending;
  assert.deepEqual(result, {version: fixtures.version, hash: expected});
  assert.equal(Object.isFrozen(result), true);
  const fallbackInput = {x: 1}, fallbackPending = portable.identity(fallbackInput);
  fallbackInput.x = 2;
  assert.equal((await fallbackPending).hash, hash(portable.encode({x: 1})));
});

test('fallback is selected only for nullish crypto or subtle capability', async () => {
  const expected = await portable.identity({x: 1});
  for (const crypto of [null, {}, {subtle: undefined}, {subtle: null}]) {
    assert.deepEqual(await createSourceCodec({crypto}).identity({x: 1}), expected);
  }
  for (const crypto of [false, 0, 1, 'crypto', Symbol('crypto'), 1n]) {
    await assert.rejects(createSourceCodec({crypto}).identity(null), TypeError);
  }
  for (const subtle of [false, 0, 'subtle', {}, {digest: null}, {digest: 1}]) {
    await assert.rejects(createSourceCodec({crypto: {subtle}}).identity(null), TypeError);
  }
});

test('present WebCrypto keeps its receiver and its errors never silently choose fallback', async () => {
  let calls = 0;
  const subtle = {digest(algorithm, bytes) {
    calls++;
    assert.equal(this, subtle);
    assert.equal(algorithm, 'SHA-256');
    assert.deepEqual(bytes, portable.encode(null));
    return Promise.resolve(new Uint8Array(32).fill(7).buffer);
  }};
  assert.equal((await createSourceCodec({crypto: {subtle}}).identity(null)).hash, '07'.repeat(32));
  assert.equal(calls, 1);
  const error = {digest: 'failure'}, cryptoGetter = {}, digestGetter = {};
  Object.defineProperty(cryptoGetter, 'subtle', {get() { throw error; }});
  Object.defineProperty(digestGetter, 'digest', {get() { throw error; }});
  for (const crypto of [cryptoGetter, {subtle: digestGetter}, {subtle: {digest() { throw error; }}},
    {subtle: {digest() { return Promise.reject(error); }}}]) {
    const codec = createSourceCodec({crypto});
    assert.equal(await codec.identity(undefined), null, 'unsupported input returns before crypto access');
    await assert.rejects(codec.identity(null), actual => actual === error);
  }
});

test('the packaged factory works in an HTTP-like context without crypto or Node dependencies', async () => {
  const factory = vm.runInNewContext(`(${createSourceCodec.toString()})`, {TextEncoder});
  const codec = factory();
  assert.equal(hex(codec.encode(null)), fixtures.vectors.find(row => row.name === 'null').encodedHex);
  assert.deepEqual({...await codec.identity(null)}, {...await portable.identity(null)});
  const noEncoder = vm.runInNewContext(`(${createSourceCodec.toString()})`);
  assert.throws(() => noEncoder(), error => error?.name === 'TypeError');
});

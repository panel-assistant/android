import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { readdirSync, readFileSync } from 'node:fs';
import test from 'node:test';
import { SECONDS, shards, suiteFiles } from './suite-shard.mjs';

const here = new URL('.', import.meta.url);
const workflow = readFileSync(new URL('../../.github/workflows/ui-layout.yml', here), 'utf8');
const count = Number(workflow.match(/node suite-shard\.mjs \$\{\{ matrix\.shard \}\} (\d+)/)[1]);

test('the workflow shards, run as it runs them, cover every suite file exactly once', () => {
  const printed = Array.from({ length: count }, (_, k) =>
    execFileSync(process.execPath, ['suite-shard.mjs', String(k + 1), String(count)], { cwd: here, encoding: 'utf8' })
      .split('\n').filter(Boolean));
  const all = printed.flat().map((line) => line.replace(/^\.\//, ''));
  assert.deepEqual([...all].sort(), suiteFiles());
  assert.equal(new Set(all).size, all.length, 'no file runs twice');
  assert.ok(printed.every((files) => files.length > 0), 'no shard is empty');
  assert.deepEqual([...workflow.matchAll(/- \{ shard: (\d+) \}/g)].map((m) => Number(m[1])).sort(),
    Array.from({ length: count }, (_, k) => k + 1), 'the matrix lists every shard once');
  assert.ok(workflow.includes(`format('suite · {0}/${count}', matrix.shard)`), 'the leg names count the same shards');
});

test('the suite is every test file except those that read the JVM fixtures, which ci.yml runs', () => {
  const marker = ['test', 'fixtures'].join('-');
  const every = readdirSync(here).filter((name) => name.endsWith('.test.mjs'));
  const fixtureReaders = every.filter((name) => readFileSync(new URL(name, here), 'utf8').includes(marker));
  assert.ok(fixtureReaders.length > 0, 'some files read the fixtures');
  assert.deepEqual(suiteFiles(), every.filter((name) => !fixtureReaders.includes(name)).sort());
});

test('every timed file exists, so a rename cannot leave a slow file at the default weight', () => {
  const files = suiteFiles();
  for (const name of Object.keys(SECONDS)) assert.ok(files.includes(name), name);
});

test('files are dealt slowest first to the shard with the least time so far', () => {
  const out = shards(['a', 'b', 'c', 'd', 'e'], 2, { a: 10, b: 9, c: 2, d: 1 });
  assert.deepEqual(out.map((shard) => shard.files), [['a', 'c', 'd'], ['b', 'e']]);
  assert.deepEqual(out.map((shard) => shard.seconds), [13, 14]);
});

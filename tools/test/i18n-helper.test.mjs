import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import test from 'node:test';
import vm from 'node:vm';

const asset = join(process.cwd(), '..', '..', 'app', 'src', 'main', 'assets', 'i18n.js');

async function load(rawPayload, intl = Intl) {
  const source = await readFile(asset, 'utf8');
  const script = rawPayload == null ? null : { textContent: rawPayload };
  const window = {
    document: { getElementById: (id) => id === 'ha-i18n' ? script : null },
  };
  vm.runInNewContext(source, { window, JSON, Object, Array, String, Intl: intl });
  return window.HaI18n;
}

test('i18n helper resolves string and catalogue-entry projections with caller-owned fallback', async () => {
  const i18n = await load(JSON.stringify({
    locale: 'zh-Hans',
    strings: {
      'ui.nav.dashboard': '仪表板',
      'ui.status.ready': { text: '已连接到 {service}' },
    },
  }));

  assert.equal(i18n.locale, 'zh-Hans');
  assert.equal(i18n.t('ui.nav.dashboard', 'Dashboard'), '仪表板');
  assert.equal(i18n.t('ui.status.ready', 'Connected to {service}', { service: 'HA' }), '已连接到 HA');
  assert.equal(i18n.t('ui.nav.configure', 'Configure'), 'Configure');
});

test('i18n helper preserves unknown placeholders and machine tokens', async () => {
  const i18n = await load(JSON.stringify({
    strings: {
      'ui.detail': 'Link {state} · HA {missing} · io.homeassistant.companion.android',
    },
  }));

  assert.equal(
    i18n.t('ui.detail', 'fallback', { state: 'online' }),
    'Link online · HA {missing} · io.homeassistant.companion.android',
  );
  assert.equal(i18n.t('missing', 'Version {version}', { version: '$& 0.9.7-rc3' }), 'Version $& 0.9.7-rc3');
  assert.equal(i18n.t('toString', 'safe fallback'), 'safe fallback');
});

test('browser translations and fallback preserve the shared literal value contract', async () => {
  const corpus = JSON.parse(await readFile(join(process.cwd(), '..', '..', 'app', 'src', 'test', 'resources', 'i18n', 'named-template-cases.json'), 'utf8'));
  for (const { name, template, values, expected } of corpus) {
    const i18n = await load(JSON.stringify({ strings: { template } }));
    assert.equal(i18n.t('template', 'unused fallback', Object.fromEntries(values)), expected, name);
    assert.equal(i18n.t('missing', template, Object.fromEntries(values)), expected, name);
  }
});

test('text helper assigns textContent and malformed input fails safely to English', async () => {
  const translated = await load(JSON.stringify({ strings: { warning: '<b>不是标记</b>' } }));
  const node = { textContent: '' };
  assert.equal(translated.text(node, 'warning', 'Not markup'), '<b>不是标记</b>');
  assert.equal(node.textContent, '<b>不是标记</b>');

  const malformed = await load('{not-json');
  assert.equal(malformed.locale, 'en');
  assert.equal(malformed.t('warning', 'English remains available'), 'English remains available');
});

test('counted text uses locale categories and sensible English grammar without a translation', async () => {
  const strings = {
    'items.one': 'one {count}', 'items.few': 'few {count}', 'items.many': 'many {count}', 'items.other': 'other {count}',
  };
  for (const [locale, cases] of [
    ['pl', [[1, 'one'], [22, 'few'], [12, 'many'], [21, 'many']]],
    ['uk', [[21, 'one'], [22, 'few'], [12, 'many']]],
    ['cs', [[3, 'few'], [22, 'other']]],
    ['ro', [[0, 'few'], [22, 'other']]],
  ]) {
    const languages = Object.fromEntries(Object.keys(strings).map((key) => [key, locale]));
    const i18n = await load(JSON.stringify({ locale, strings, languages }));
    for (const [count, category] of cases) {
      assert.equal(i18n.plural('items', count, '{count} item', '{count} items', { count }), category + ' ' + count);
    }
  }

  const englishProjection = await load(JSON.stringify({
    locale: 'uk', strings: { 'items.one': '{count} item' }, languages: { 'items.one': 'en' },
  }));
  assert.equal(englishProjection.plural('items', 21, '{count} item', '{count} items', { count: 21 }), '21 items');

  const noPluralRules = await load(JSON.stringify({}), {});
  assert.equal(noPluralRules.plural('items', 1, '{count} item', '{count} items', { count: 1 }), '1 item');
  assert.equal(noPluralRules.plural('items', 2, '{count} item', '{count} items', { count: 2 }), '2 items');
});

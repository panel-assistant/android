// Prints the test files of one ui-layout.yml suite shard: `node suite-shard.mjs K N` for shard K of N.
// Every *.test.mjs that does not read app/build/test-fixtures (ci.yml runs those after the JVM unit tests
// that write them) is in exactly one shard. node's own --test-shard deals files out by index, which put
// both of the slowest files in one shard (6.2 and 7.4 min against 2.9); this deals them by measured time,
// slowest first, each to the shard with the least so far. A file not listed weighs DEFAULT_SECONDS.
import { readdirSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

// Seconds per file on the private runner (two CPUs, four files at a time), 2026-11-19. Only files over
// about 15 s are listed; a stale number only unbalances the shards, it never drops a file.
export const SECONDS = {
  'browser-behavior.test.mjs': 296,
  'install-i18n-browser.test.mjs': 247,
  'setup-i18n.test.mjs': 180,
  'configure-voice-tuning.test.mjs': 178,
  'dashboard-camera-card.test.mjs': 151,
  'shared-inline-severity.test.mjs': 123,
  'notification-design-browser.test.mjs': 30,
  'configure-live-settings.test.mjs': 111,
  'auto-sleep-browser.test.mjs': 97,
  'proximity-calibration-browser.test.mjs': 95,
  'notification-actions-browser.test.mjs': 93,
  'page-transport.test.mjs': 86,
  'configure-dashboard-theme.test.mjs': 80,
  'configure-zoom-promotion.test.mjs': 67,
  'language-layout-harness.test.mjs': 57,
  'dashboard-screenshot.test.mjs': 55,
  'install-restore-approval.test.mjs': 54,
  'card-wall-column-regime.test.mjs': 52,
  'configure-density.test.mjs': 52,
  'configure-proximity-anchor.test.mjs': 40,
  'install-restore-preview.test.mjs': 40,
  'configure-network-adb-managed.test.mjs': 39,
  'profiles-i18n-browser.test.mjs': 38,
  'api-explorer-i18n-browser.test.mjs': 37,
  'configure-embedded-oauth.test.mjs': 34,
  'sidebar-download-links.test.mjs': 32,
  'proximity-sensors-card.test.mjs': 31,
  'configure-ambient-source.test.mjs': 30,
  'install-apk-cancel.test.mjs': 30,
  'entities-search-reachable-browser.test.mjs': 29,
  'configure-connection.test.mjs': 25,
  'configure-wake-words.test.mjs': 23,
  'configure-voice-microphone.test.mjs': 22,
  'configure-camera-help.test.mjs': 21,
  'configure-card-badges.test.mjs': 18,
  'notification-images-browser.test.mjs': 18,
  'configure-worthwhile-help.test.mjs': 17,
  'one-of-several-menus.test.mjs': 16,
  'backup-download-name.test.mjs': 16,
};
const DEFAULT_SECONDS = 5;

export function suiteFiles(dir = fileURLToPath(new URL('.', import.meta.url))) {
  return readdirSync(dir).filter((name) => name.endsWith('.test.mjs')).sort()
    .filter((name) => !readFileSync(new URL(name, `file://${dir}/`), 'utf8').includes('test-fixtures'));
}

export function shards(files, count, seconds = SECONDS) {
  const out = Array.from({ length: count }, () => ({ seconds: 0, files: [] }));
  const weight = (file) => seconds[file] ?? DEFAULT_SECONDS;
  for (const file of [...files].sort((a, b) => weight(b) - weight(a) || a.localeCompare(b))) {
    const least = out.reduce((best, shard) => (shard.seconds < best.seconds ? shard : best));
    least.files.push(file);
    least.seconds += weight(file);
  }
  return out;
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const [index, count] = process.argv.slice(2).map(Number);
  if (!(count >= 1 && index >= 1 && index <= count)) throw new Error('usage: node suite-shard.mjs K N');
  for (const file of shards(suiteFiles(), count)[index - 1].files) console.log(`./${file}`);
}

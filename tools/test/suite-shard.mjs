// Prints the test files of one ui-layout.yml suite shard: `node suite-shard.mjs K N` for shard K of N.
// Every *.test.mjs that does not read app/build/test-fixtures (ci.yml runs those after the JVM unit tests
// that write them) is in exactly one shard. node's own --test-shard deals files out by index, which left
// the private runner's shards at 2.9, 6.2 and 7.4 min; this deals them by measured time, slowest first,
// each to the shard with the least so far. A file not listed weighs DEFAULT_SECONDS.
import { readdirSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

// Seconds per file with four files sharing two CPUs, as a private runner leg runs them (measured
// 2026-11-19; the unlisted files took 5 s on average). Only files over 20 s are listed. A stale number
// only unbalances the shards; it never drops a file.
export const SECONDS = {
  'browser-behavior.test.mjs': 434,
  'install-i18n-browser.test.mjs': 349,
  'configure-voice-tuning.test.mjs': 287,
  'setup-i18n.test.mjs': 271,
  'dashboard-camera-card.test.mjs': 191,
  'configure-dashboard-theme.test.mjs': 176,
  'shared-inline-severity.test.mjs': 174,
  'notification-design-browser.test.mjs': 169,
  'proximity-calibration-browser.test.mjs': 125,
  'page-transport.test.mjs': 122,
  'configure-live-settings.test.mjs': 122,
  'card-wall-column-regime.test.mjs': 106,
  'auto-sleep-browser.test.mjs': 105,
  'language-layout-harness.test.mjs': 102,
  'notification-actions-browser.test.mjs': 91,
  'configure-zoom-promotion.test.mjs': 91,
  'configure-density.test.mjs': 67,
  'install-relay-operations.test.mjs': 63,
  'dashboard-screenshot.test.mjs': 59,
  'configure-proximity-anchor.test.mjs': 57,
  'configure-network-adb-managed.test.mjs': 54,
  'one-of-several-menus.test.mjs': 53,
  'proximity-sensors-card.test.mjs': 48,
  'configure-embedded-oauth.test.mjs': 46,
  'sidebar-download-links.test.mjs': 41,
  'entities-search-reachable-browser.test.mjs': 39,
  'configure-voice-microphone.test.mjs': 38,
  'configure-card-badges.test.mjs': 37,
  'install-restore-preview.test.mjs': 36,
  'install-apk-cancel.test.mjs': 35,
  'profiles-i18n-browser.test.mjs': 34,
  'api-explorer-i18n-browser.test.mjs': 33,
  'configure-wake-words.test.mjs': 32,
  'profiles-action-order.test.mjs': 31,
  'network-warning-layout.test.mjs': 31,
  'configure-ambient-source.test.mjs': 31,
  'configure-worthwhile-help.test.mjs': 30,
  'notification-images-browser.test.mjs': 28,
  'configure-connection.test.mjs': 27,
  'page-errors-over-socket.test.mjs': 25,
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

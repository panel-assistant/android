// The colour source itself: every text colour in tools/tokens/tokens.json reads at 4.5:1 or better on every surface
// text is drawn on, and every control edge and graphic at 3:1, in dark and in light (WCAG 2.2 AA, 1.4.3 and 1.4.11).
// accessibility.test.mjs measures the pages as drawn; this holds the colours of states no fixture shows.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

const { themed, fixed } = JSON.parse(readFileSync(new URL('../tokens/tokens.json', import.meta.url), 'utf8')).web;
const value = (name, theme) => themed[name]?.[theme] ?? fixed[name];

function luminance(hex) {
  const digits = hex.slice(1);
  const full = digits.length === 3 ? [...digits].map((digit) => digit + digit).join('') : digits;
  const [r, g, b] = [0, 2, 4].map((at) => parseInt(full.slice(at, at + 2), 16) / 255)
    .map((part) => (part <= 0.04045 ? part / 12.92 : ((part + 0.055) / 1.055) ** 2.4));
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}
const contrast = (a, b) => { const [high, low] = [luminance(a), luminance(b)].sort((x, y) => y - x); return (high + 0.05) / (low + 0.05); };

const PAGE = ['bg', 'card', 'card-head', 'input-bg', 'input-bg2', 'hover'];
// [colours, the surfaces they are drawn on, the least contrast]
const PAIRS = [
  [['text', 'text-bright', 'text-soft', 'tab', 'dim', 'accent', 'accent2', 'ok-dim', 'fg-ok', 'fg-warn', 'fg-bad', 'profile-danger-fg'], PAGE, 4.5],
  [['setup-fg', 'setup-link'], ['setup-bg'], 4.5], [['crit-fg', 'crit-link'], ['crit-bg'], 4.5],
  [['info-fg', 'info-link'], ['info-bg'], 4.5], [['vtagrec-fg'], ['vtagrec-bg'], 4.5],
  [['primary-text'], ['primary'], 4.5],
  [['sleep-off-fg'], ['sleep-off'], 4.5], [['sleep-allow-fg'], ['sleep-allow'], 4.5], [['sleep-detected-fg'], ['sleep-detected'], 4.5],
  [['sleep-interval-fg'], ['sleep-hold', 'sleep-blocked-a', 'sleep-blocked-b'], 4.5],
  [['log-verbose', 'log-info', 'log-warn', 'log-error', 'chart-label', 'api-response-fg'], ['chart-bg'], 4.5],
  [['border2', 'icon', 'icon-dim', 'primary'], ['bg', 'card'], 3],
  [['knob'], ['icon-dim', 'primary'], 3],
  [['sleep-off', 'sleep-allow', 'sleep-detected', 'sleep-hold', 'sleep-blocked-a'], ['card'], 3],
  [['chart-cpu', 'chart-ram', 'chart-gpu', 'chart-updates', 'chart-blocked', 'chart-interaction', 'chart-observed', 'chart-expected', 'chart-proposed'], ['chart-bg'], 3],
];

for (const theme of ['dark', 'light']) {
  test(`every colour is readable on the surfaces it is drawn on, in ${theme}`, () => {
    const low = PAIRS.flatMap(([colours, surfaces, least]) => colours.flatMap((colour) => surfaces.flatMap((surface) => {
      const [front, back] = [value(colour, theme), value(surface, theme)];
      assert.ok(front && back, `tokens.json has no ${front ? surface : colour}`);
      const ratio = contrast(front, back);
      return ratio >= least ? [] : [`${colour} ${front} on ${surface} ${back} is ${ratio.toFixed(2)}, needs ${least}`];
    })));
    assert.deepEqual(low, []);
  });
}

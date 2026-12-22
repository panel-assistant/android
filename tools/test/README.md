# Web interface browser tests

Browser tests for the web interface served from `app/src/main/assets`: behaviour tests (`*.test.mjs`), the
**language layout gate** (blocking) and the **CLS matrix** (report-only).

```bash
cd tools/test && npm ci --ignore-scripts          # per worktree; exact playwright-core from package-lock.json
npx playwright-core install webkit                # once per machine; Chromium comes from CHROME (default /usr/bin/chromium)
npm test                                          # every *.test.mjs, including the layout gate's own negative controls
```

GitHub Actions runs every test that reads `app/build/test-fixtures` in `ci.yml` after the debug unit tests that produce those fixtures, not in `ui-layout.yml`.

## Language layout gate (blocking)

`language-layout-gate.mjs` lays out every page in every catalogue locale in the base dark theme — plus
English and German in the colour-only light override (enforced by `language-layout-harness.test.mjs`) — in
Chromium and WebKit, and fails on functional layout errors. Few contributors read every shipped language,
so this is the check that a translation has not broken a page.

- **Pages** (`language-layout/pages/`): Dashboard `/`, Configure, Setup, Entities, Install and
  the API explorer. Each module mirrors the Kotlin page builder in `PaneldServer.kt` (shell, nav, body) and
  answers the page's `api/v1/*` requests with neutral fixture data that puts it in its richest translated
  state. The panel switcher is part of the direct-view shell of every page.
- **Views**: the panel's own screen at 480×480, 520×480 and 480×800; the Panel Assistant sidebar, with the
  page embedded (`data-embedded`) in an iframe beside Home Assistant's chrome, on desktop (1440×900, 256 px
  menu, 56 px toolbar), phone (390×844, full width) and tablet (820×1180, 56 px rail); direct `:8888` on
  desktop (1440×900) and on the narrowest laptop (1280×800); and direct `:8888` on a phone with the browser's text size raised (`phone-large`,
  390×844 with a 20 px root font, about Android's "Large" font scale, applied before any page script runs).
- **Errors**: (a) text cut off or hidden; (b) horizontal overflow, content escaping its card, overlapping
  controls and labels; (c) a control off-screen or clipped out of reach; (d) a control or label (button, tab,
  toggle, card title, field label, column header) wrapping onto a second line, or a card growing too much.
  On the panel sizes only (a) and (c) block; (b) and (d) are reported. In the two geometry views (the
  1280 laptop and the enlarged-text phone) (a) to (c) block and (d) is reported: a label that wraps or a
  card that grows is the narrower card or the larger text working.
- **Unnecessary splits** (`language-layout/unnecessary-splits.mjs`) block in every view, theme and locale: a
  setting row (`.frow`) whose control sits under its label although the label's first line, the row's gap
  and the control at its natural width fit side by side; a free-text field, which takes the whole row on a
  phone by design, is not examined. The other checks all pass such a stacked row. A
  page that draws setting rows (`settingRows: true`, Configure) fails when the check finds none. Panel
  Assistant's All panels test uses the same file, copied by its `sync-tokens.mjs`.
- **English is the baseline** at the same page, view, theme and browser: truncation or wrapping English shows
  too is reported, not blocking (English cosmetics stay report-only). Overflow, overlap and unreachable
  controls are absolute.
- **Card growth**: every card more than 20% taller than English is reported. It blocks only when its growth
  exceeds the locale's expected scale by more than 20% (height > English × max(1, scale) × 1.2 + 12 px for
  sub-line rounding). A locale's scale is the median ratio of translated to English string length across its
  catalogue, computed at run time and printed with the results; nothing to maintain.
- **Row headers** of key/value tables (a `th` beside `td` cells, 46% of a narrow card) are reported when
  they wrap, not blocking: keeping them on one line needs shorter translations or a table layout that
  changes English.
- **Descriptive labels** (Entities checkbox labels, and the label a text field carries, such as the
  Entities search or the backup passphrase) may wrap and are reported. Clipping, overflow, overlap,
  reachability and excessive card growth retain their normal checks.
- **Known translation-length issues** (`language-layout/known-issues.json`): breakages only a shorter
  translation can fix (English must stay as it is, and no layout keeps the label whole at that width). Each
  is reported on every run; an entry that no longer occurs fails as stale, so fixed ones must be removed.
- `language-layout-harness.test.mjs` proves every check can fail (injected cut-off text, nowrap overflow,
  page overflow, overlap, an off-screen control, a wrapping title, unexplained card growth, a stacked
  setting row that fits) in both
  browsers, that panel sizes only report (b) and (d), and that a stale known issue fails.

The language gate checks functional geometry. The CLS matrix below measures layout stability separately
and stays report-only; a single page-load CLS reading does not decide this gate.

### Run it

```bash
cd tools/test
node --test language-layout-gate.mjs                                   # everything, both browsers
LAYOUT_PAGES=configure,install LAYOUT_BROWSERS=webkit node --test language-layout-gate.mjs
```

Selectors (comma lists): `LAYOUT_PAGES` (dashboard, configure, setup, entities, install, api),
`LAYOUT_BROWSERS` (chromium, webkit), `LAYOUT_VIEWS`, `LAYOUT_THEMES`, `LAYOUT_LOCALES` (English is always
added as the baseline). `LAYOUT_LOCALE_PART=K/N` keeps every Nth translated language, so N CI jobs can share
one page (written `page@K/N` in the workflow's layout groups). `LAYOUT_REPORT_LIMIT` caps the printed non-blocking report lines. Each page × browser
is one test and prints `language-layout {page, browser, cells, failures, reports, ms}`.

Measured locally (2026-09-27, arm64 dev container, 9 locales × 2 themes × 7 views = 126 cells per shard,
2016 cells in all): the full gate took 569 s serially. Per shard, Chromium / WebKit in seconds: dashboard
20 / 28, configure 25 / 50, setup 42 / 44, entities 21 / 23, install 54 / 55,
api 19 / 20. In CI the shards run in parallel, so the gate takes about as long as its slowest shard plus setup.

### Local rule

A change to `app/src/main/assets/**` (the i18n catalogues live under it) or `tools/test/**` runs the
gate for the pages it touches, in both browsers, before it is merged:
`LAYOUT_PAGES=<pages> node --test language-layout-gate.mjs`. A change to shared CSS or JavaScript
(`info.css`, `i18n.js`, `switcher.js`, `buildwatch.js`, `power-safety.js`) touches every page. A catalogue
change touches the pages that show the changed keys.

### CI

[`.github/workflows/ui-layout.yml`](../../.github/workflows/ui-layout.yml) runs on pull requests and pushes to
`main` that change `app/src/main/assets/**`, `tools/test/**` or the workflow, and on demand. Its one
`browser-tests` job runs the layout gate's page groups per browser and the rest of `npm test` in three
`suite` shards side by side (`suite-shard.mjs` deals the files out by measured time); the `ui-layout` job
aggregates them so one required check can be configured. Nothing in `ci.yml` needs or waits for it. The CLS job below stays
report-only and does not run on pushes to `main`.

## CLS matrix (report-only)

Objective layout-stability testing for the info page (`GET /`). **Non-blocking by design**: it never
fails a build or gates a merge — it produces a report that flags **regressions** (vs a committed
baseline) and lists high-CLS cells as **backlog**. The intent is ongoing visibility as the UI settles,
not a gate.

### What it does

`layout-matrix.mjs` serves the **real** `app/src/main/assets/info.css` + `info.js` (via
`fixtures/info-fixture.html` — no duplication), mocks `/perf`, `/proximity`, `/inspect` with worst-case
**cycling** data (process names long↔short, render drawing↔idle, proximity raw sweeping), then measures
**Cumulative Layout Shift** (the `layout-shift` PerformanceObserver) across a matrix of:

- viewport **widths** `480 / 1280 / 1920 / 2560` — 480 = smallest real panel (NSPanel Pro 480×480),
  then real panel sizes (1920 ≈ 10″, 2560 ≈ 15″; masonry expands to up to 4 columns), and
- **text sizes** `16 / 20 / 24 px` root font (the *myopic-user* axis — larger text wraps to more lines).

…while the live cards are scrolled **off-screen**. Each cell is the median of repeated independent page loads and includes the observed range, then the median is diffed against `baseline.json`.

### Run the CLS matrix

```bash
cd tools/test && npm ci                # exact playwright-core version from package-lock.json (no browser download)
# needs a chromium: apk add chromium / apt-get install chromium ; or set CHROME=
CHROME=/usr/bin/chromium node layout-matrix.mjs              # report
CHROME=/usr/bin/chromium node layout-matrix.mjs --update-baseline   # rewrite baseline.json
```

Env: `CHROME` (chromium path), `SECS` (poll window per run), `RUNS` (odd page-load count per cell, default `3`, maximum `21`), `EPS` (regression slack, default `0.06`). Use at least `RUNS=5` when refreshing the committed baseline.

### CLS in CI

The `cls` job in [`.github/workflows/ui-layout.yml`](../../.github/workflows/ui-layout.yml) runs the matrix on
pull requests and on demand and writes the table to the job summary. It is `continue-on-error` and not part
of the aggregate — **green regardless** of CLS.

### Known limitations / backlog

- **CLS varies run-to-run** because poll, scroll and masonry timing can align differently. The harness reports the median of three loads and their range; the median rejects isolated timing outliers while retaining one real run's offender attribution. `EPS=0.06` remains report-only and deliberately tolerant. A mean would be pulled by outliers and would not have one matching offender breakdown; worst-of-N would over-report one-off timing noise.
- **Current baseline is below the 0.1 target in every cell.** The committed 12-cell matrix has a maximum CLS of 0.0247; treat only reproducible regressions as actionable.
- **Fixture vs real page**: absolute numbers may over-state vs the device (the fixture's card heights /
  scroll differ) — calibrate against a live panel when convenient.

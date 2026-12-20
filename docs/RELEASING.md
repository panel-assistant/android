# Releasing ha-paneld

A release is cut by pushing a `vX.Y.Z` tag; the [Release workflow](../.github/workflows/release.yml) then verifies the already-green exact source, builds, signs and publishes the single application APK, which carries both root-helper binaries inside it, taking the human-readable notes from the matching `docs/CHANGELOG.md` section. Run this checklist **before** tagging.

> [!IMPORTANT]
> **Releases are contenders until approved.** Pushing a tag starts the public Release workflow and publishes the resulting GitHub release if its gates pass, so prepare and verify a release *before* tagging and **tag only on explicit approval**. Pushing dev commits to `main` is fine; the **tag push is the gate**. Don't eager-tag and then force-move the tag to absorb late fixes — fold late changes into the still-untagged contender instead. (Force-moving a published tag rewrites a release others may have pulled.)

## Pre-tag checklist

1. **Public reference currency — required for every public stable and prerelease build.** Reconcile the complete public reference set with the final contender, not only files touched by the release:
   - Check README capability, support, privilege and release-status claims against the current source.
   - Check the [control reference](https://panel-assistant.io/go/docs?page=api) against the stub's endpoints, the Home Assistant entities and the native Panel Assistant channel contract; check the profile-format reference against the runtime schema and driver catalog.
   - Check feature, provisioning, security, build and hardware guides against current settings, scripts, profiles and access probes. Run the repository's documentation link/source checks and resolve stale headings as well as missing files.
   - Review every addition or removal in `/diag` instrumentation. Keep only data with concrete issue-triage value; keep it terse; remove duplication with existing status/capability fields; and verify that values, examples and redaction rules do not expose credentials, tokens or passwords, camera or stream URLs, audio or transcripts, the Home Assistant address or the Wi-Fi network name.
   - On the [roadmap](https://panel-assistant.io/go/docs?page=roadmap), move every item that's now done **out of "Planned"** (it's shipped — it belongs in `docs/CHANGELOG.md`, not the roadmap).
   - Confirm the README's release badge still reads GitHub dynamically and that no surrounding prose hard-codes an older release or candidate. The badge is the release-status summary; the README deliberately does not duplicate it in a manually maintained section.
   - Refresh screenshot sources in `src/assets/screenshots/` in the [website repository](https://github.com/panel-assistant/panel-assistant.io) from the final combined contender when the UI changed; the website build generates normalized files in `public/screenshots/`. Use the [website screenshot tools](https://github.com/panel-assistant/panel-assistant.io/blob/main/tools/screenshots/README.md) and deterministic capture harness with Roboto loaded and verified, fixed documented viewports and normalized image metadata; the on-panel standing-screen shot is **480×480**.

2. **docs/CHANGELOG.md** — the release workflow looks for a section whose header matches the **exact tag** (`## v0.8.4-rc3`, not `## v0.8.4`). For a missing prerelease (rc or preview) section the workflow **errors** (not just warns) so the CI job fails before a release is published with wrong notes.

   - **RC tags** (`-rc1`, `-rc2`, …): add a `## vX.Y.Z-rcN - <date>` section describing **only what changed since the previous RC** — not a repeat of prior RC content. This curated section is the complete changelog prose, so include every user-visible change needed to evaluate the candidate without adding maintainer-oriented commit lists. The workflow prepends its static **Installation** guidance to form the complete public release body.
   - **Preview tags** (`-preview1`, `-preview2`, …) are early-adopter prereleases published before the first rc of a line; they follow every rc rule here (own delta-only section, GitHub prerelease) and sort before `-rc1`: `0.9.0` < `1.0.0-preview1` < `1.0.0-preview2` < `1.0.0-rc1` < `1.0.0`. **The first rc is a one-way step, like stable:** the `## vX.Y.Z-rc1` section rolls up every `-previewN` section into one self-contained summary (no "see the previews", no per-bullet `(previewN)` attributions), the preview sections are removed, and the preview releases and tags are deleted once rc1 is published (see [rc1 promotion: remove superseded previews](#rc1-promotion-remove-superseded-previews)).
   - **RC numbers normally track PUBLISHED prereleases only** — the `-rcN` suffix increments when an rc is tagged and pushed to GitHub, while ordinary internal iteration bumps `versionCode` alone. Bump `versionCode` aggressively: it drives in-place upgrades and the `/health` build token. If the maintainer explicitly allocates a numbered local candidate before publication, give it its own delta-only section and preserve every earlier RC section; do not make the newest candidate cumulative.
   - **Stable tags**: add `## vX.Y.Z - <date>` with cumulative notes for the whole version. The workflow falls back to the base-version section only for stable tags, so the stable section is the one place to summarise the full release for users upgrading directly from the previous stable.
   - **The stable section must be SELF-CONTAINED**. It is the canonical summary of everything the RC line delivered, so it must not point at or cite RC notes (no "see the rc sections", no per-bullet `(rcN)` attributions). Keep the separate delta-only `-rcN` sections throughout the prerelease cycle. At stable promotion, merge their user-relevant content into the stable section and remove those superseded RC sections; the RC prereleases and tags are deleted at the same point (see [Stable promotion: remove superseded release candidates](#stable-promotion-remove-superseded-release-candidates)).

   Group entries under **Added / Changed / Fixed / Docs** (only the groups with content) — see the format note at the top of `docs/CHANGELOG.md`.
3. **Version bump** — `app/version.properties` `versionName` matches the tag and `versionCode` is incremented. (A higher `versionCode` lets panels `install -r` in place.) Confirm the dynamic release badge in `README.md` still points at this repository's GitHub releases; no version edit is needed for the badge itself.
4. **Docs** — any new capability has matching documentation on [panel-assistant.io](https://panel-assistant.io/).
5. **Build + sanity-test** on at least one real panel. Install the signed candidate through Panel Assistant and verify the running version and health.
   - For a rooted panel and local APK, provisioning extracts the ABI-matched helper embedded in that exact APK. It treats the APK and helper as one compatibility unit and refuses to replace the APK unless the running helper reports the embedded source-derived build identity and required protocol.
   - Before tagging, wait for the final `main` CI, Lint and Security workflows for the exact contender commit to complete successfully. The tag workflow requires the latest successful Android build, Android lint, host contracts, dependency-integrity, privileged-helper and CodeQL checks for that source commit, rejects open CodeQL alerts, and independently creates the release inputs from a clean checkout of the exact tag, building the two app identities in parallel jobs.
   - Full Android lint runs in the [Lint workflow](../.github/workflows/lint.yml) on every push to `main` and on pull requests, beside CI rather than inside it; release builds skip the duplicate fatal-only lint pass. The release unit tests run nightly in the [Release unit tests workflow](../.github/workflows/release-unit-tests.yml), or dispatch it.
6. **Authorship / no-secrets gate** — verify that commit authors and trailers are intentional and that the published history contains no keystore or credentials. Scan the pending commits before pushing.

## Tag + publish

Replace `<exact-contender-sha>` with the full reviewed commit ID. Explicit source and destination refs prevent a divergent local `main` or an unrelated checked-out `HEAD` from selecting the release source. Run the first command, then verify that exact commit is on `origin/main` and that its required checks have passed before running the final two commands.

```sh
git push origin <exact-contender-sha>:refs/heads/main
git tag vX.Y.Z <exact-contender-sha>
git push origin refs/tags/vX.Y.Z
```

## Stable promotion: remove superseded release candidates

After the stable Release workflow succeeds and its expected assets have been verified, remove every `vX.Y.Z-rcN` Release object and matching tag for that exact version. Keep the release candidates available until then so a failed stable workflow does not remove the newest downloadable build. Preserve every release and tag that does not match the exact `vX.Y.Z-rcN` pattern.

First enumerate the exact stable release and RC release, remote-tag and local-tag sets. Replace `X.Y.Z` with the stable version; do not broaden the pattern to another version line.

```sh
gh release view vX.Y.Z --repo panel-assistant/android --json tagName,isDraft,isPrerelease,url
gh release list --repo panel-assistant/android --limit 100 \
  --json tagName,isPrerelease,isDraft \
  --jq '.[] | select(.tagName | test("^vX\\.Y\\.Z-rc[0-9]+$")) | [.tagName, .isPrerelease, .isDraft] | @tsv'
git ls-remote --tags origin 'refs/tags/vX.Y.Z-rc*'
git tag --list 'vX.Y.Z-rc*'
```

The `isPrerelease` and `isDraft` columns are audit evidence only. The exact tag pattern determines membership even when a Release object has incorrect prerelease metadata.

Compare the Release-object inventory with the remote-tag inventory and classify each exact RC tag before deletion:

- When a Release object exists, delete it with `gh release delete --cleanup-tag`; this also deletes its matching remote tag.
- When a remote RC tag has no Release object, classify it as an orphan and delete that exact remote ref directly.
- When the exact tag is present locally as well as remotely, delete the local tag only after its applicable remote deletion succeeds.
- When the exact tag appears only in the local inventory, classify it as local-only and delete it only after both the Release-object and remote-tag inventories prove that literal tag absent.

Before running either remote deletion command, replace `X.Y.Z` and `N` with one literal tag, preview the complete classification and exact commands, and obtain explicit approval for the destructive public actions. Use only the applicable remote command for each tag. Never use a wildcard, loop or inferred numeric range in a mutation command. Run the local deletion only when that literal tag appeared in the local inventory and either its applicable remote deletion succeeded or both remote inventories proved it local-only.

```sh
# A Release object exists for this exact tag:
gh release delete vX.Y.Z-rcN --repo panel-assistant/android --cleanup-tag --yes

# No Release object exists and this exact remote tag is an orphan:
git push origin :refs/tags/vX.Y.Z-rcN

# This exact tag appeared locally and its remote deletion succeeded, or both remote inventories prove it local-only:
git tag --delete vX.Y.Z-rcN
```

Re-run all four inventory commands afterwards and confirm that no `vX.Y.Z-rcN` Release object, remote tag or local tag remains for the promoted version, that every non-matching release and tag remains untouched and that the stable release is still present.

## rc1 promotion: remove superseded previews

After the `vX.Y.Z-rc1` Release workflow succeeds and its assets have been verified, remove every `vX.Y.Z-previewN` Release object and matching tag for that exact version, so previews no longer appear in the GitHub release chain. Keep them until then so a failed rc1 workflow does not remove the newest downloadable build. Use the same inventory and deletion commands as [stable promotion](#stable-promotion-remove-superseded-release-candidates), with the pattern `^vX\.Y\.Z-preview[0-9]+$` in place of the rc pattern, and leave every release and tag that does not match it untouched.

## After release

- Install releases through Panel Assistant and verify each panel is running the new version.
- Confirm the release carries no installer script, provisioner script or standalone helper binary. From 0.9.10 the root helper ships only inside the APK, and the workflow's contract test fails if any of those assets comes back.
- Confirm the release contains one APK, `panel-assistant-<tag>-manual-setup-required.apk.bin`, with its `.idsig`, `.sha256` and `.sha256.sig`, and that no asset name ends in `.apk`. From 0.9.10 the `.bin` suffix is what stops every earlier updater (the app's own updater through 0.9.9, old `install.sh` copies and Panel Assistant 0.7.0) from finding an APK to install, so only Panel Assistant 0.7.1 or newer moves a panel onto the release. The workflow asserts this against the published release and fails the run if it does not hold. Note that the release is already public by then, so if that step fails, delete the release object and its tag immediately: panels poll the release and will act on whatever is there.
- Confirm panels report the new version and reappear in HA.

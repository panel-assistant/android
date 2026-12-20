#!/usr/bin/env bash
# Focused behavioral checks for release-workflow shell contracts.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORKFLOW="${RELEASE_WORKFLOW_UNDER_TEST:-$ROOT/.github/workflows/release.yml}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

passes=0
failures=0

pass() {
  passes=$((passes + 1))
  printf 'ok %d - %s\n' "$passes" "$1"
}

fail_test() {
  failures=$((failures + 1))
  printf 'not ok - %s\n' "$1" >&2
}

# The shared release corpus drives the tag-gate checks below. A missing, empty or misshapen corpus
# ends the suite here, before any check, so the gates can never pass over zero vectors.
if ! release_tag_vectors="$(python3 -c 'import json, sys
tags = json.load(open(sys.argv[1]))["tags"]
assert {t["kind"] for t in tags} == {"stable", "prerelease", "build", "refused"}, "every tag kind, and no other"
assert all(isinstance(t["tag"], str) and t["tag"] and not set(t["tag"]) & set("\t\n") for t in tags)
for t in tags: print(t["kind"] + "\t" + t["tag"])' "$ROOT/tools/tests/fixtures/release-identity-corpus.json")"; then
  printf 'Bail out! the shared release corpus could not be loaded\n' >&2
  exit 1
fi

extract_named_step() {
  step_name="$1"
  awk -v wanted="$step_name" '
    $0 == "      - name: " wanted { in_step=1; next }
    in_step && $0 == "        run: |" { in_script=1; next }
    in_script && (/^      - name: / || /^  [A-Za-z0-9_-]+:$/) { exit }
    in_script { print substr($0, 11) }
  ' "$WORKFLOW"
}

extract_named_step_yaml() {
  step_name="$1"
  awk -v wanted="$step_name" '
    $0 == "      - name: " wanted { in_step=1 }
    in_step && /^      - name: / && $0 != "      - name: " wanted { exit }
    in_step { print }
  ' "$WORKFLOW"
}

extract_release_notes_step() {
  extract_named_step "Extract release notes from CHANGELOG"
}

run_release_notes_step() {
  event_name="$1"
  release_tag="$2"
  case_dir="$3"
  (
    cd "$case_dir" || exit 1
    GITHUB_EVENT_NAME="$event_name" \
      RELEASE_TAG="$release_tag" \
      APK_NAME=test.apk \
      bash <(extract_release_notes_step)
  ) > "$case_dir/output.log" 2>&1
}

extract_integrated_checks_step() {
  extract_named_step "Require clean integrated checks for the source commit"
}

run_integrated_checks_step() {
  checks_file="$1"
  output_file="$2"
  runs_file="${3:-$TMP/main-runs.json}"
  mock_bin="$TMP/mock-bin"
  mkdir -p "$mock_bin"
  printf '%s\n' \
    '#!/usr/bin/env bash' \
    'case "$*" in' \
    '  *check-runs*) pages="$MOCK_CHECKS_FILE"; [[ "$*" == *--paginate* ]] && pages="$pages $MOCK_CHECKS_PAGE2"' \
    '    for page in $pages; do if [[ "$*" == *--jq* ]]; then jq -c ".check_runs[] | .check_suite.id //= 10" "$page"; else sed -n "p" "$page"; fi; done ;;' \
    '  *actions/runs\?head_sha=*) [[ "$*" == *"&branch=$SOURCE_BRANCH&"* ]] || exit 2; cat "$MOCK_RUNS_FILE" ;;' \
    '  *code-scanning/alerts*) printf "%s\n" 0 ;;' \
    '  *) printf "unexpected gh invocation: %s\n" "$*" >&2; exit 2 ;;' \
    'esac' > "$mock_bin/gh"
  chmod +x "$mock_bin/gh"
  PATH="$mock_bin:$PATH" \
    SOURCE_BRANCH="${5:-main}" \
    MOCK_CHECKS_FILE="$checks_file" \
    MOCK_RUNS_FILE="$runs_file" \
    MOCK_CHECKS_PAGE2="${4:-}" \
    SOURCE_COMMIT=1111111111111111111111111111111111111111 \
    GITHUB_REPOSITORY=maxlyth/ha-paneld \
    GITHUB_ENV="$TMP/github-env" \
    bash <(extract_integrated_checks_step | sed -e 's/max_attempts=150/max_attempts=1/' -e 's/sleep_seconds=10/sleep_seconds=0/') > "$output_file" 2>&1
}

if extract_release_notes_step | bash -n; then
  pass "release-notes workflow shell is syntactically valid"
else
  fail_test "release-notes workflow shell is syntactically valid"
fi

stable_missing="$TMP/stable-missing"
mkdir -p "$stable_missing/release-input" "$stable_missing/docs"
printf '## v1.0.0\n\nExisting notes.\n' > "$stable_missing/docs/CHANGELOG.md"
run_release_notes_step push v9.9.9 "$stable_missing"
stable_missing_status=$?
if [ "$stable_missing_status" -ne 0 ] && \
   grep -Fq "::error::No docs/CHANGELOG.md section for stable release v9.9.9." "$stable_missing/output.log" && \
   ! grep -Fq "_No changelog entry for v9.9.9._" "$stable_missing/release-input/release-body.md"; then
  pass "stable tag publication fails closed without an exact changelog entry"
else
  fail_test "stable tag publication fails closed without an exact changelog entry"
fi

dry_run_missing="$TMP/dry-run-missing"
mkdir -p "$dry_run_missing/release-input" "$dry_run_missing/docs"
printf '## v1.0.0\n\nExisting notes.\n' > "$dry_run_missing/docs/CHANGELOG.md"
run_release_notes_step workflow_dispatch v9.9.9 "$dry_run_missing"
dry_run_status=$?
if [ "$dry_run_status" -eq 0 ] && \
   grep -Fq "::warning::Dry run has no docs/CHANGELOG.md section for stable candidate v9.9.9." "$dry_run_missing/output.log" && \
   grep -Fq "_No changelog entry for v9.9.9._" "$dry_run_missing/release-input/release-body.md"; then
  pass "manual stable dry run preserves diagnostic missing-changelog behavior"
else
  fail_test "manual stable dry run preserves diagnostic missing-changelog behavior"
fi

prerelease_missing="$TMP/prerelease-missing"
mkdir -p "$prerelease_missing/release-input" "$prerelease_missing/docs"
printf '## v9.9.9\n\nStable notes.\n' > "$prerelease_missing/docs/CHANGELOG.md"
run_release_notes_step push v9.9.9-rc1 "$prerelease_missing"
prerelease_missing_status=$?
preview_missing="$TMP/preview-missing"
mkdir -p "$preview_missing/release-input" "$preview_missing/docs"
printf '## v9.9.9\n\nStable notes.\n' > "$preview_missing/docs/CHANGELOG.md"
run_release_notes_step push v9.9.9-preview1 "$preview_missing"
preview_missing_status=$?
if [ "$prerelease_missing_status" -ne 0 ] && \
   grep -Fq "each prerelease needs its own ## v9.9.9-rc1 entry" "$prerelease_missing/output.log" && \
   [ "$preview_missing_status" -ne 0 ] && \
   grep -Fq "each prerelease needs its own ## v9.9.9-preview1 entry" "$preview_missing/output.log"; then
  pass "prerelease tag still requires its own exact changelog entry"
else
  fail_test "prerelease tag still requires its own exact changelog entry"
fi

stable_present="$TMP/stable-present"
mkdir -p "$stable_present/release-input" "$stable_present/docs"
printf '## v9.9.9\n\nStable release notes.\n' > "$stable_present/docs/CHANGELOG.md"
run_release_notes_step push v9.9.9 "$stable_present"
stable_present_status=$?
if [ "$stable_present_status" -eq 0 ] && \
   grep -Fq "Stable release notes." "$stable_present/release-input/release-body.md"; then
  pass "stable tag with an exact changelog entry remains publishable"
else
  fail_test "stable tag with an exact changelog entry remains publishable"
fi

# The release page carries only the Panel Assistant installation text above the changelog.
expected_body="$TMP/expected-release-body.md"
cat > "$expected_body" <<'BODY'
## Installation

Install and update the panel app through the [Panel Assistant integration](https://github.com/panel-assistant/ha-integration) for Home Assistant: add a panel from Settings, Devices & services, and Panel Assistant installs the right app for it. The files attached to this release are for Panel Assistant to use; they are not meant to be installed by hand.


Stable release notes.
BODY
if [ "$stable_present_status" -eq 0 ] && \
   cmp -s "$expected_body" "$stable_present/release-input/release-body.md"; then
  pass "release page carries only the Panel Assistant installation text above the changelog"
else
  fail_test "release page carries only the Panel Assistant installation text above the changelog"
fi

if grep -Fq "body_path: release-input/release-body.md" "$WORKFLOW" && \
   ! grep -Eq '^[[:space:]]*generate_release_notes:' "$WORKFLOW"; then
  pass "curated changelog remains the sole release prose source"
else
  fail_test "curated changelog remains the sole release prose source"
fi

required_check_names='["Android build","Android lint","Host contracts","Dependency integrity","Privileged helper","CodeQL · actions","CodeQL · c-cpp","CodeQL · java-kotlin","CodeQL · javascript-typescript","CodeQL · python"]'
main_run() {  # id workflow_id name head_branch status conclusion
  jq -cn --argjson id "$1" --argjson wf "$2" --arg name "$3" --arg branch "$4" --arg status "$5" --arg conclusion "$6" \
    '{id: $id, check_suite_id: $id, workflow_id: $wf, name: $name, head_sha: "1111111111111111111111111111111111111111", head_branch: $branch,
      event: "push", status: $status, conclusion: (if $conclusion == "" then null else $conclusion end),
      html_url: "https://example.test/run/\($id)"}'
}
main_runs() { jq -cs '{workflow_runs: .}'; }

main_run 10 1 CI main completed success | main_runs > "$TMP/main-runs.json"
latest_success_checks="$TMP/latest-success-checks.json"
jq -cn --argjson names "$required_check_names" '
  {check_runs: [$names[] as $name |
    {id: 100, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: "2026-07-27T00:00:00Z", status: "completed", conclusion: "failure"},
    {id: 200, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: "2026-07-27T00:01:00Z", status: "completed", conclusion: "success"},
    {id: 300, name: $name, head_sha: "2222222222222222222222222222222222222222", app: {slug: "github-actions"}, started_at: "2026-07-27T00:02:00Z", status: "completed", conclusion: "failure"},
    {id: 400, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "untrusted-check-writer"}, started_at: "2026-07-27T00:03:00Z", status: "completed", conclusion: "failure"}
  ]}' > "$latest_success_checks"
if run_integrated_checks_step "$latest_success_checks" "$TMP/latest-success-output.log"; then
  pass "integrated gate selects the latest exact-source check instead of an older or foreign result"
else
  sed -n '1,20p' "$TMP/latest-success-output.log" >&2
  fail_test "integrated gate selects the latest exact-source check instead of an older or foreign result"
fi

latest_failure_checks="$TMP/latest-failure-checks.json"
jq -cn --argjson names "$required_check_names" '
  {check_runs: [$names[] as $name |
    {id: 100, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: "2026-07-27T00:00:00Z", status: "completed", conclusion: "success"},
    {id: 200, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: "2026-07-27T00:01:00Z", status: "completed", conclusion: "failure"}
  ]}' > "$latest_failure_checks"
if ! run_integrated_checks_step "$latest_failure_checks" "$TMP/latest-failure-output.log" && \
   grep -Fq 'Latest required Android build check' "$TMP/latest-failure-output.log"; then
  pass "integrated gate rejects a latest exact-source failure even when an older run passed"
else
  fail_test "integrated gate rejects a latest exact-source failure even when an older run passed"
fi

latest_queued_checks="$TMP/latest-queued-checks.json"
jq -cn --argjson names "$required_check_names" '
  {check_runs: [$names[] as $name |
    {id: 100, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: "2026-07-27T00:00:00Z", status: "completed", conclusion: "success"},
    {id: 200, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, started_at: null, status: "queued", conclusion: null}
  ]}' > "$latest_queued_checks"
if ! run_integrated_checks_step "$latest_queued_checks" "$TMP/latest-queued-output.log" && \
   grep -Fq 'Timed out waiting for required checks' "$TMP/latest-queued-output.log"; then
  pass "integrated gate waits for a newer queued exact-source check instead of accepting an older success"
else
  fail_test "integrated gate waits for a newer queued exact-source check instead of accepting an older success"
fi

# The tag can be pushed with main, so every workflow that main push started for the source commit
# gates publication, including path-filtered ones with no fixed check name.
{ main_run 10 1 CI main completed success; main_run 11 2 "Android instrumentation" main completed success
  main_run 12 3 Release v9.9.9 in_progress ""; } | main_runs > "$TMP/runs-green.json"
if run_integrated_checks_step "$latest_success_checks" "$TMP/runs-green-output.log" "$TMP/runs-green.json"; then
  pass "integrated gate passes when every main push workflow passed, ignoring the tag's own run"
else
  sed -n '1,20p' "$TMP/runs-green-output.log" >&2
  fail_test "integrated gate passes when every main push workflow passed, ignoring the tag's own run"
fi

{ main_run 10 1 CI main completed success; main_run 11 2 "Android instrumentation" main completed failure; } | main_runs > "$TMP/runs-failed.json"
if ! run_integrated_checks_step "$latest_success_checks" "$TMP/runs-failed-output.log" "$TMP/runs-failed.json" && \
   grep -Fq 'did not pass: Android instrumentation completed as failure' "$TMP/runs-failed-output.log"; then
  pass "integrated gate refuses a failed path-filtered main workflow even when every named check passed"
else
  fail_test "integrated gate refuses a failed path-filtered main workflow even when every named check passed"
fi

{ main_run 10 1 CI main completed success; main_run 11 4 "UI layout" main completed failure
  main_run 13 4 "UI layout" main completed success; } | main_runs > "$TMP/runs-rerun.json"
if run_integrated_checks_step "$latest_success_checks" "$TMP/runs-rerun-output.log" "$TMP/runs-rerun.json"; then
  pass "integrated gate judges each main workflow by its latest run"
else
  sed -n '1,20p' "$TMP/runs-rerun-output.log" >&2
  fail_test "integrated gate judges each main workflow by its latest run"
fi

{ main_run 10 1 CI main completed success; main_run 11 4 "UI layout" main in_progress ""; } | main_runs > "$TMP/runs-pending.json"
if ! run_integrated_checks_step "$latest_success_checks" "$TMP/runs-pending-output.log" "$TMP/runs-pending.json" && \
   grep -Fq 'Timed out waiting for required checks' "$TMP/runs-pending-output.log" && \
   grep -Fq 'UI layout workflow (in_progress)' "$TMP/runs-pending-output.log"; then
  pass "integrated gate waits for a running main workflow after the named checks pass"
else
  fail_test "integrated gate waits for a running main workflow after the named checks pass"
fi

{ main_run 10 1 CI main completed success; main_run 12 3 Release v9.9.9 completed failure; } | main_runs > "$TMP/runs-tag-failed.json"
if run_integrated_checks_step "$latest_success_checks" "$TMP/runs-tag-output.log" "$TMP/runs-tag-failed.json"; then
  pass "integrated gate ignores runs that are not the main push"
else
  sed -n '1,20p' "$TMP/runs-tag-output.log" >&2
  fail_test "integrated gate ignores runs that are not the main push"
fi

main_run 20 1 CI release/1.2 completed success | main_runs > "$TMP/rc-only.json"
jq '.check_runs[].check_suite.id = 20' "$latest_success_checks" > "$TMP/rc-checks.json"
{ main_run 10 1 CI main completed failure; main_run 20 1 CI release/1.2 completed success; } | main_runs > "$TMP/rc-runs.json"
if run_integrated_checks_step "$TMP/rc-checks.json" "$TMP/rc.log" "$TMP/rc-runs.json" "" release/1.2 &&
   ! run_integrated_checks_step "$latest_success_checks" "$TMP/wrong.log" "$TMP/rc-only.json" "" release/1.2 &&
   ! run_integrated_checks_step "$TMP/rc-checks.json" "$TMP/stable.log" "$TMP/rc-only.json"; then
  pass "release checks belong to the selected branch push even when main has the same commit"
else
  fail_test "release checks belong to the selected branch push even when main has the same commit"
fi
for mutation in '.workflow_runs=[]' '.workflow_runs[].head_sha="other"' '.workflow_runs[].event="schedule"'; do
  jq "$mutation" "$TMP/rc-only.json" > "$TMP/missing.json"
  if ! run_integrated_checks_step "$TMP/rc-checks.json" "$TMP/missing.log" "$TMP/missing.json" "" release/1.2 &&
     grep -Fq 'Timed out waiting' "$TMP/missing.log"; then
    pass "checks cannot replace an absent exact push ($mutation)"
  else
    fail_test "checks cannot replace an absent exact push ($mutation)"
  fi
done

# A commit gathers check-runs from every nightly, so the gate reads every page of them: the push lint's
# success on page two still counts, and a newer failure of another check on page two still refuses.
jq -cn --argjson names "$required_check_names" '
  {check_runs: ([$names[] as $name | select($name != "Android lint") |
    {id: 100, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, status: "completed", conclusion: "success"}] +
    [{id: 200, check_suite: {id: 99}, name: "Android lint", head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, status: "completed", conclusion: "timed_out"}])}' > "$TMP/paged-first.json"
printf '%s\n' '{"check_runs":[{"id":50,"name":"Android lint","head_sha":"1111111111111111111111111111111111111111","app":{"slug":"github-actions"},"status":"completed","conclusion":"success"}]}' > "$TMP/paged-lint-success.json"
printf '%s\n' '{"check_runs":[{"id":50,"name":"Android lint","head_sha":"1111111111111111111111111111111111111111","app":{"slug":"github-actions"},"status":"completed","conclusion":"success"},{"id":300,"name":"Android build","head_sha":"1111111111111111111111111111111111111111","app":{"slug":"github-actions"},"status":"completed","conclusion":"failure"}]}' > "$TMP/paged-build-failure.json"
{ main_run 10 1 CI main completed success; main_run 14 5 Lint main completed success; } | main_runs > "$TMP/runs-paged.json"
if run_integrated_checks_step "$TMP/paged-first.json" "$TMP/paged-lint.log" "$TMP/runs-paged.json" "$TMP/paged-lint-success.json" && \
   ! run_integrated_checks_step "$TMP/paged-first.json" "$TMP/paged-build.log" "$TMP/runs-paged.json" "$TMP/paged-build-failure.json" && \
   grep -Fq 'Latest required Android build check for 1111111111111111111111111111111111111111 completed as failure' "$TMP/paged-build.log"; then
  pass "integrated gate reads every page of check-runs, for the push lint success and for a newer failure"
else
  sed -n '1,20p' "$TMP/paged-lint.log" "$TMP/paged-build.log" >&2
  fail_test "integrated gate reads every page of check-runs, for the push lint success and for a newer failure"
fi

# The nightly lint re-lints a commit whose push lint already passed. A later Android lint check-run that
# timed out, was cancelled or failed on the same source no longer refuses the release: Android lint is
# judged only on the push suite, while the main push Lint run must still have passed and finished.
lint_rerun_checks() {  # file older_conclusion newer_status newer_conclusion
  jq -cn --argjson names "$required_check_names" --arg older "$2" --arg status "$3" --arg conclusion "$4" '
    {check_runs: ([$names[] as $name |
      {id: 100, name: $name, head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, status: "completed",
       conclusion: (if $name == "Android lint" then $older else "success" end)}] +
      [{id: 200, check_suite: {id: 99}, name: "Android lint", head_sha: "1111111111111111111111111111111111111111", app: {slug: "github-actions"}, status: $status,
        conclusion: (if $conclusion == "" then null else $conclusion end)}])}' > "$1"
}
{ main_run 10 1 CI main completed success; main_run 14 5 Lint main completed success; } | main_runs > "$TMP/runs-lint-green.json"
for newer in timed_out cancelled failure; do
  lint_rerun_checks "$TMP/lint-rerun-$newer.json" success completed "$newer"
  if run_integrated_checks_step "$TMP/lint-rerun-$newer.json" "$TMP/lint-rerun-$newer.log" "$TMP/runs-lint-green.json"; then
    pass "integrated gate accepts a passed push lint when a later nightly lint of the same source completed as $newer"
  else
    sed -n '1,20p' "$TMP/lint-rerun-$newer.log" >&2
    fail_test "integrated gate accepts a passed push lint when a later nightly lint of the same source completed as $newer"
  fi
done

lint_rerun_checks "$TMP/lint-rerun-queued.json" success queued ""
if run_integrated_checks_step "$TMP/lint-rerun-queued.json" "$TMP/lint-rerun-queued.log" "$TMP/runs-lint-green.json"; then
  pass "integrated gate does not wait for a later nightly lint once the push lint passed"
else
  sed -n '1,20p' "$TMP/lint-rerun-queued.log" >&2
  fail_test "integrated gate does not wait for a later nightly lint once the push lint passed"
fi

lint_rerun_checks "$TMP/lint-no-success.json" failure completed timed_out
if ! run_integrated_checks_step "$TMP/lint-no-success.json" "$TMP/lint-no-success.log" "$TMP/runs-lint-green.json" && \
   grep -Fq 'Latest required Android lint check for 1111111111111111111111111111111111111111 completed as failure' "$TMP/lint-no-success.log"; then
  pass "integrated gate refuses Android lint when no exact-source lint check succeeded"
else
  fail_test "integrated gate refuses Android lint when no exact-source lint check succeeded"
fi

lint_rerun_checks "$TMP/lint-rerun-timed-out.json" success completed timed_out
{ main_run 10 1 CI main completed success; main_run 14 5 Lint main completed failure; } | main_runs > "$TMP/runs-lint-failed.json"
if ! run_integrated_checks_step "$TMP/lint-rerun-timed-out.json" "$TMP/lint-push-failed.log" "$TMP/runs-lint-failed.json" && \
   grep -Fq 'did not pass: Lint completed as failure' "$TMP/lint-push-failed.log"; then
  pass "integrated gate refuses a failed main push Lint run even when an exact-source lint check succeeded"
else
  fail_test "integrated gate refuses a failed main push Lint run even when an exact-source lint check succeeded"
fi

{ main_run 10 1 CI main completed success; main_run 14 5 Lint main in_progress ""; } | main_runs > "$TMP/runs-lint-pending.json"
if ! run_integrated_checks_step "$TMP/lint-rerun-timed-out.json" "$TMP/lint-push-pending.log" "$TMP/runs-lint-pending.json" && \
   grep -Fq 'Lint workflow (in_progress)' "$TMP/lint-push-pending.log"; then
  pass "integrated gate waits for a running main push Lint run even when an exact-source lint check succeeded"
else
  fail_test "integrated gate waits for a running main push Lint run even when an exact-source lint check succeeded"
fi

verify_job="$(awk '/^  verify:$/ { in_job=1 } /^  package:$/ { exit } in_job' "$WORKFLOW")"
package_job="$(awk '/^  package:$/ { in_job=1 } /^  sign-and-publish:$/ { exit } in_job' "$WORKFLOW")"
publish_job="$(awk '/^  sign-and-publish:$/ { in_job=1 } in_job' "$WORKFLOW")"
# Source-text reason: GitHub owns check inventory, API permissions, polling budget and
# job scheduling. Runtime cases above cover selection and failure semantics.
if grep -Fq 'Require clean integrated checks for the source commit' "$WORKFLOW" && \
   grep -Fq 'commits/$SOURCE_COMMIT/check-runs' "$WORKFLOW" && \
   grep -Fq 'code-scanning/alerts?state=open' "$WORKFLOW" && \
   grep -Fq '"Android build"' "$WORKFLOW" && \
   grep -Fq '"Android lint"' "$WORKFLOW" && \
   grep -Fq '"Host contracts"' "$WORKFLOW" && \
   grep -Fq '"Dependency integrity"' "$WORKFLOW" && \
   grep -Fq '"Privileged helper"' "$WORKFLOW" && \
   grep -Fq '"CodeQL · actions"' "$WORKFLOW" && \
   grep -Fq '"CodeQL · c-cpp"' "$WORKFLOW" && \
   grep -Fq '"CodeQL · java-kotlin"' "$WORKFLOW" && \
   grep -Fq '"CodeQL · javascript-typescript"' "$WORKFLOW" && \
   grep -Fq '"CodeQL · python"' "$WORKFLOW" && \
   grep -Fq 'max_attempts=150' "$WORKFLOW" && \
   grep -Fqx '      actions: read' <<<"$verify_job" && \
   grep -Fq 'sleep_seconds=10' "$WORKFLOW" && \
   grep -Fqx '      checks: read' <<<"$verify_job" && \
   grep -Fqx '      security-events: read' <<<"$verify_job" && \
   ! grep -Fq 'Require clean integrated checks for the source commit' <<<"$package_job"; then
  pass "release consumes the latest successful exact-source CI and CodeQL checks and fails closed"
else
  fail_test "release consumes the latest successful exact-source CI and CodeQL checks and fails closed"
fi

if grep -Fq 'Test release workflow contracts' <<<"$verify_job" && \
   grep -Fq 'Require clean integrated checks for the source commit' <<<"$verify_job" && \
   ! grep -Fq 'Set up JDK 17' <<<"$verify_job" && \
   ! grep -Fq 'Set up Android SDK' <<<"$verify_job" && \
   ! grep -Fq 'Install Android build toolchain' <<<"$verify_job" && \
   ! grep -Fq 'Test privileged helper boundaries and app contract' <<<"$verify_job" && \
   ! grep -Fq 'Test installer and provisioning contracts' <<<"$verify_job" && \
   ! grep -Fq 'Run JVM tests and Android lint' <<<"$verify_job" && \
   grep -Fq 'Build release APK' <<<"$package_job" && \
   grep -Fq 'Upload sealed release inputs' <<<"$package_job" && \
   ! grep -Fq 'Require clean integrated checks for the source commit' <<<"$package_job"; then
  pass "release exact-source gate stays lightweight while packaging performs a clean exact-tag build"
else
  fail_test "release exact-source gate stays lightweight while packaging performs a clean exact-tag build"
fi

if grep -Fqx '    needs: [verify, seal]' <<<"$publish_job" && \
   grep -Fqx '    needs: [package, package-apk]' <<<"$package_job" && \
   grep -Fqx '      input-manifest-sha256: ${{ steps.manifest.outputs.sha256 }}' <<<"$package_job" && \
   grep -Fq 'EXPECTED_MANIFEST_SHA256: ${{ needs.seal.outputs.input-manifest-sha256 }}' <<<"$publish_job" && \
   grep -Fqx "    if: github.event_name == 'push'" <<<"$publish_job"; then
  pass "publication requires the verify gate and the manifest sealed from the APK build"
else
  fail_test "publication requires the verify gate and the manifest sealed from the APK build"
fi

if grep -Fqx '      contents: read' <<<"$verify_job" && \
   grep -Fqx '      contents: read' <<<"$package_job" && \
   ! grep -Fq 'contents: write' <<<"$verify_job" && \
   ! grep -Fq 'contents: write' <<<"$package_job" && \
   ! grep -Fq 'environment: release' <<<"$verify_job" && \
   ! grep -Fq 'environment: release' <<<"$package_job" && \
   grep -Fqx '      contents: write' <<<"$publish_job" && \
   grep -Fqx '    environment: release' <<<"$publish_job"; then
  pass "parallel jobs stay read-only and release credentials remain publish-only"
else
  fail_test "parallel jobs stay read-only and release credentials remain publish-only"
fi

if python3 - "$WORKFLOW" <<'PY'
from pathlib import Path
import re
import sys

lines = Path(sys.argv[1]).read_text().splitlines()
name = "      - name: Validate release catalogue provenance"
assert lines.count(name) == 1
start = lines.index("  verify:")
end = next(index for index in range(start + 1, len(lines)) if re.fullmatch(r"  [\w-]+:", lines[index]))
verify = lines[start:end]
assert not any(re.match(r"    (?:if|continue-on-error):", line) for line in verify)
starts = [index for index, line in enumerate(verify) if line.startswith("      - ")]
blocks = [verify[left:right] for left, right in zip(starts, [*starts[1:], len(verify)])]
gate_index = next(index for index, block in enumerate(blocks) if block[0] == name)
gate = blocks[gate_index]
assert "        run: |" in gate
assert not any(re.match(r"        (?:if|continue-on-error):", line) for line in gate)
checkout = [block for block in blocks[:gate_index] if "uses: actions/checkout@" in block[0]]
assert len(checkout) == 1 and "          fetch-depth: 0" in checkout[0]
assert not any(re.match(r"        (?:if|continue-on-error):", line) for line in checkout[0])
assert any(block[0] == "      - name: Validate release tag and source commit" for block in blocks[:gate_index])
poll_index = next(index for index, block in enumerate(blocks) if block[0] == "      - name: Require clean integrated checks for the source commit")
assert gate_index < poll_index
before_gate_end = "\n".join(verify[:starts[gate_index] + len(gate)])
assert not re.search(r"\$\{\{\s*(?:secrets\.|github\.token)|\bGH_TOKEN:", before_gate_end)
PY
then
  pass "release catalogue provenance is one unconditional full-history verify gate before credentials and polling"
else
  fail_test "release catalogue provenance is one unconditional full-history verify gate before credentials and polling"
fi

provenance_step="$TMP/provenance-step.sh"
extract_named_step 'Validate release catalogue provenance' > "$provenance_step"
provenance_seed="$TMP/provenance-seed"
git -c init.defaultBranch=main init --quiet --template= "$provenance_seed"
provenance_git() {
  git -C "$provenance_seed" -c user.name='Release contract test' \
    -c user.email=release-contract@example.invalid -c commit.gpgSign=false \
    -c tag.gpgSign=false -c core.hooksPath=/dev/null "$@"
}
provenance_blob=$(printf 'catalogue fixture\n' | provenance_git hash-object -w --stdin)
provenance_tree=$(printf '100644 blob %s\tfixture\n' "$provenance_blob" | provenance_git mktree)
provenance_ancestor=$(provenance_git commit-tree "$provenance_tree" -m 'Catalogue ancestor')
provenance_second=$(provenance_git commit-tree "$provenance_tree" -p "$provenance_ancestor" -m 'Second ancestor')
provenance_source=$(provenance_git commit-tree "$provenance_tree" -p "$provenance_second" -m 'Release source')
provenance_descendant=$(provenance_git commit-tree "$provenance_tree" -p "$provenance_source" -m 'Later commit')
provenance_unrelated=$(provenance_git commit-tree "$provenance_tree" -m 'Unrelated history')
provenance_git update-ref refs/heads/main "$provenance_source"
provenance_tag=$(printf 'object %s\ntype commit\ntag catalogue-source\ntagger %s\n\nAnnotated catalogue source\n' \
  "$provenance_ancestor" "$(provenance_git var GIT_COMMITTER_IDENT)" | provenance_git mktag)

# Run each actual job against divergent local branches without making a tag or contacting GitHub.
PYTHONPATH="$ROOT/tools/tests" python3 - "$WORKFLOW" "$TMP" <<'PYGATES' || exit 1
from ci_budget_test import _load_yaml
from pathlib import Path
import sys
workflow = Path(sys.argv[1])
jobs = _load_yaml(workflow)["jobs"]
for job in ("verify", "package"):
    gate, = [s for s in jobs[job]["steps"] if s.get("name") == "Validate release tag and source commit"]
    assert "if" not in gate and "continue-on-error" not in gate
    Path(sys.argv[2], job + ".sh").write_text(gate["run"])
PYGATES
provenance_git remote add origin "$provenance_seed"
for line in 1.2 1.10 2.0; do
  provenance_git branch "release/$line" "$provenance_unrelated"
done
check_source() (
  cd "$provenance_seed" || exit 1
  git switch --quiet --detach "$1" || exit 1
  : > "$TMP/source-env"
  if ! GITHUB_EVENT_NAME=push RELEASE_TAG="$2" GITHUB_ENV="$TMP/source-env" bash -e "$TMP/$job.sh"; then
    [ "$3" = reject ]
    exit
  fi
  [ "$3" != reject ] &&
    grep -Fxq "SOURCE_BRANCH=$3" "$TMP/source-env" &&
    grep -Fxq "SOURCE_COMMIT=$1" "$TMP/source-env"
)
for job in verify package; do
  if {
    check_source "$provenance_second" v1.2.0 main &&
    check_source "$provenance_source" v1.1.0-rc2 main &&
    check_source "$provenance_unrelated" v1.2.0-rc1 release/1.2 &&
    check_source "$provenance_unrelated" v1.10.3-preview2 release/1.10 &&
    check_source "$provenance_unrelated" v2.0.0-rc1 release/2.0 &&
    check_source "$provenance_source" v1.2.0-rc1 reject &&
    check_source "$provenance_unrelated" v1.2.0 reject &&
    check_source "$provenance_unrelated" v1.3.0-rc1 reject
  } > "$TMP/$job.log" 2>&1; then
    pass "$job checks ancestry on the version's release branch"
  else
    cat "$TMP/$job.log" >&2
    fail_test "$job checks ancestry on the version's release branch"
  fi
done
provenance_git switch --quiet main
provenance_real_git=$(command -v git)
mapfile -t provenance_locales < <(
  PYTHONPATH="$ROOT" python3 -c \
    'from tools.i18n_catalogue import LOCALES; print("en"); print(*sorted(LOCALES), sep="\n")'
)
provenance_target_locale=$(
  PYTHONPATH="$ROOT" python3 -c \
    'from tools.i18n_catalogue import LOCALES; print(sorted(LOCALES)[0])'
)

make_provenance_case() {
  provenance_case="$TMP/provenance-$1"
  cp -a "$provenance_seed" "$provenance_case"
  provenance_catalogues="$provenance_case/app/src/main/assets/i18n"
  mkdir -p "$provenance_catalogues"
  mkdir -p "$provenance_case/tools"
  cp "$ROOT/tools/i18n_catalogue.py" "$provenance_case/tools/i18n_catalogue.py"
  for locale in "${provenance_locales[@]}"; do
    printf '{"sourceRevision":"%s"}\n' "$2" > "$provenance_catalogues/$locale.json"
  done
}

check_provenance_case() {
  local label="$1" expected_error="$2" source_binding="${3-$provenance_source}" status=0
  (
    cd "$provenance_case" || exit 2
    SOURCE_COMMIT="$source_binding" PATH="$provenance_case/mock-bin:$PATH" \
      timeout 10s bash -e "$provenance_step"
  ) > "$provenance_case/output.log" 2>&1 || status=$?
  if { [ -z "$expected_error" ] && [ "$status" -eq 0 ] && \
       grep -Fxq 'Release catalogue provenance verified.' "$provenance_case/output.log" && \
       ! grep -Fq '::error::' "$provenance_case/output.log"; } || \
     { [ -n "$expected_error" ] && [ "$status" -eq 1 ] && \
       grep -Fxq "::error::$expected_error" "$provenance_case/output.log" && \
       ! grep -Fq 'Release catalogue provenance verified.' "$provenance_case/output.log"; }; then
    pass "release catalogue provenance $label"
  else
    sed -n '1,20p' "$provenance_case/output.log" >&2
    fail_test "release catalogue provenance $label"
  fi
}

make_provenance_case valid "$provenance_ancestor"
check_provenance_case 'accepts a valid ancestor' ''
make_provenance_case next-locale "$provenance_ancestor"
python3 - "$provenance_case/tools/i18n_catalogue.py" <<'PY'
from pathlib import Path
import ast
import re
import sys

path = Path(sys.argv[1])
source = path.read_text(encoding="utf-8")
# The set may sit on one line or be wrapped over several, with or without a trailing comma.
pattern = re.compile(r'^LOCALES = \{(?P<values>[^{}]+?),?\s*\}$', re.MULTILINE)
policy = pattern.search(source)
assert policy is not None
assert "test-Latn" not in ast.literal_eval("{" + policy.group("values") + "}")
source, replacements = pattern.subn(
    lambda match: f'LOCALES = {{{match.group("values")}, "test-Latn"}}',
    source,
    count=1,
)
assert replacements == 1
path.write_text(source, encoding="utf-8")
PY
cp "$provenance_catalogues/$provenance_target_locale.json" "$provenance_catalogues/test-Latn.json"
check_provenance_case 'derives a newly registered catalogue from locale policy' ''
rm "$provenance_catalogues/test-Latn.json"
check_provenance_case 'rejects an omitted newly registered catalogue' 'Release catalogue files do not match the supported locales.'
make_provenance_case differing "$provenance_ancestor"
printf '{"sourceRevision":"%s"}\n' "$provenance_second" > "$provenance_catalogues/$provenance_target_locale.json"
check_provenance_case 'rejects differing valid ancestors' 'Release catalogues do not share one source revision.'

for revision_case in missing abbreviated symbolic nonstring invalid duplicate; do
  make_provenance_case "$revision_case" "$provenance_ancestor"
  expected_error='Release catalogue source revision is not one full commit SHA.'
  case "$revision_case" in
    missing) printf '{}\n' > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects missing revision' ;;
    abbreviated) printf '{"sourceRevision":"%.12s"}\n' "$provenance_ancestor" > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects abbreviated revision' ;;
    symbolic) printf '{"sourceRevision":"HEAD~1"}\n' > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects symbolic revision' ;;
    nonstring) printf '{"sourceRevision":123}\n' > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects nonstring revision' ;;
    invalid) printf '{invalid\n' > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects invalid JSON'; expected_error='Unable to inspect release catalogue provenance.' ;;
    duplicate) printf '{"sourceRevision":"%s","sourceRevision":"%s"}\n' "$provenance_ancestor" "$provenance_ancestor" > "$provenance_catalogues/$provenance_target_locale.json"; label='rejects duplicate JSON key'; expected_error='Release catalogue contains a duplicate JSON key.' ;;
  esac
  if [ "$revision_case" = abbreviated ] || [ "$revision_case" = symbolic ]; then
    for locale in "${provenance_locales[@]}"; do
      [ "$locale" = "$provenance_target_locale" ] || \
        cp "$provenance_catalogues/$provenance_target_locale.json" "$provenance_catalogues/$locale.json"
    done
  fi
  check_provenance_case "$label" "$expected_error"
done

make_provenance_case missing-catalogue "$provenance_ancestor"
mv "$provenance_catalogues/$provenance_target_locale.json" "$provenance_case/$provenance_target_locale.json"
check_provenance_case 'rejects missing catalogue' 'Release catalogue files do not match the supported locales.'
make_provenance_case extra-catalogue "$provenance_ancestor"
cp "$provenance_catalogues/$provenance_target_locale.json" "$provenance_catalogues/extra-locale.json"
check_provenance_case 'rejects extra catalogue' 'Release catalogue files do not match the supported locales.'

for object_case in missing blob tree tag unrelated descendant; do
  expected_error='Release catalogue source revision does not name a commit.'
  case "$object_case" in
    missing) revision=0000000000000000000000000000000000000000; label='rejects missing object'; expected_error='Unable to inspect release catalogue provenance.' ;;
    blob) revision="$provenance_blob"; label='rejects blob object' ;;
    tree) revision="$provenance_tree"; label='rejects tree object' ;;
    tag) revision="$provenance_tag"; label='rejects annotated tag object' ;;
    unrelated) revision="$provenance_unrelated"; label='rejects unrelated commit'; expected_error='Release catalogue source revision is not an ancestor of the release source.' ;;
    descendant) revision="$provenance_descendant"; label='rejects descendant commit'; expected_error='Release catalogue source revision is not an ancestor of the release source.' ;;
  esac
  make_provenance_case "$object_case-object" "$revision"
  check_provenance_case "$label" "$expected_error"
done

# Keep the named ancestor object available so only the shallow-history guard rejects this case.
make_provenance_case shallow "$provenance_source"
printf '%s\n' "$provenance_source" > "$provenance_case/.git/shallow"
check_provenance_case 'rejects shallow history' 'Release catalogue provenance requires full Git history.'

for git_error in inspection ancestry; do
  make_provenance_case "git-$git_error" "$provenance_ancestor"
  mkdir -p "$provenance_case/mock-bin"
  if [ "$git_error" = inspection ]; then
    git_command=cat-file
    expected_error='Unable to inspect release catalogue provenance.'
  else
    git_command=merge-base
    expected_error='Release catalogue source revision is not an ancestor of the release source.'
  fi
  printf '#!/usr/bin/env bash\nif [ "$1" = "%s" ]; then exit 128; fi\nexec "%s" "$@"\n' \
    "$git_command" "$provenance_real_git" > "$provenance_case/mock-bin/git"
  chmod +x "$provenance_case/mock-bin/git"
  check_provenance_case "fails closed on Git $git_error error" "$expected_error"
done

for binding_case in missing malformed mismatched; do
  make_provenance_case "binding-$binding_case" "$provenance_ancestor"
  case "$binding_case" in
    missing) source_binding='' ;;
    malformed) source_binding=HEAD ;;
    mismatched) source_binding="$provenance_descendant" ;;
  esac
  check_provenance_case "rejects $binding_case source binding" 'Release catalogue source binding is invalid.' "$source_binding"
done

descriptor_step="$(extract_named_step 'Generate bounded install descriptor without release credentials')"
proof_step="$(extract_named_step 'Sign and authenticate release proofs')"
final_step="$(extract_named_step 'Final exact verification before publication')"
# Source-text reason: sealed job inputs, secret injection and publication order are
# hosted workflow boundaries; extracted-step cases below cover signatures.
# Source-text reason: the generator suppresses tool stderr, so fixture output cannot
# independently attest its UID or its landlock confinement. Keep the explicit
# privilege-drop and filesystem-isolation boundary contracts.
if grep -Fq 'cp tools/generate_install_descriptor.py release-input/generate_install_descriptor.py' <<<"$package_job" && \
   [ "$(grep -Fc 'generate_install_descriptor.py \' <<<"$package_job")" -eq 1 ] && \
   grep -Fq 'sha256sum android-gradle-runtime.cdx.json generate_install_descriptor.py' <<<"$package_job" && \
   grep -Fq 'generate_install_descriptor.py \' <<<"$publish_job" && \
   grep -Fq '(cd release-input && sha256sum --check MANIFEST.sha256)' <<<"$publish_job" && \
   grep -Fq '/usr/bin/setpriv \' <<<"$descriptor_step" && \
   grep -Fq -- '--reuid=65534 \' <<<"$descriptor_step" && \
   grep -Fq 'SYS_landlock_restrict_self' <<<"$descriptor_step" && \
   ! grep -Fq 'KEYSTORE_B64: ${{' <<<"$(extract_named_step_yaml 'Generate bounded install descriptor without release credentials')" && \
   ! grep -Eq '(^|[[:space:]])(python3|release-input/[^[:space:]]+\.py)([[:space:]]|$)' <<<"$proof_step" && \
   ! grep -Fq -- '-srcstorepass "$KEYSTORE_PASSWORD"' <<<"$proof_step" && \
   ! grep -Fq -- '-srckeypass "$KEY_PASSWORD"' <<<"$proof_step" && \
   ! grep -Fq -- '-passin "pass:' <<<"$proof_step" && \
   grep -Fq 'Final exact verification before publication' <<<"$publish_job" && \
   grep -Fq 'files: dist/*' <<<"$publish_job"; then
  pass "release seals descriptor inputs and separates generation from credentialed publication"
else
  fail_test "release seals descriptor inputs and separates generation from credentialed publication"
fi

# Source-text reason: hosted tool installation and the credentialed tool paths cannot be replaced
# by the fixture executables below; require the same pinned SDK version across those boundaries.
if grep -Fq 'build-tools/36.0.0' <<<"$descriptor_step" && \
   grep -Fq 'build-tools/36.0.0' <<<"$proof_step" && \
   grep -Fq 'build-tools/36.0.0' <<<"$final_step" && \
   [ "$(grep -Fc 'build-tools;36.0.0' <<<"$publish_job")" -eq 1 ] && \
   ! grep -Eiq 'build-tools/(latest|[0-9]+\.[0-9]+\.[1-9][0-9]*)' <<<"$descriptor_step$proof_step$final_step"; then
  pass "descriptor generation and verification stay pinned to Android Build-Tools 36.0.0"
else
  fail_test "descriptor generation and verification stay pinned to Android Build-Tools 36.0.0"
fi

descriptor_step_yaml="$(extract_named_step_yaml 'Generate bounded install descriptor without release credentials')"
proof_step_yaml="$(extract_named_step_yaml 'Sign and authenticate release proofs')"
final_step_yaml="$(extract_named_step_yaml 'Final exact verification before publication')"
asset_step="$(extract_named_step 'Sign and validate release APK')"
if grep -Fq '/usr/bin/install -d -m 0755 dist' <<<"$asset_step" && \
   grep -Fq 'apk_idsig="$signed_apk.idsig"' <<<"$asset_step" && \
   grep -Fq 'APK Signature Scheme v4 sidecar is not one regular nofollow file.' <<<"$asset_step" && \
   grep -Fq 'APK Signature Scheme v4 sidecar is empty or exceeds its size limit.' <<<"$asset_step" && \
   [ "$(grep -Fc -- '--v4-signature-file "$apk_idsig"' <<<"$asset_step")" -eq 2 ] && \
   grep -Fq '/usr/bin/chmod 0644 "$signed_apk" "$apk_idsig"' <<<"$asset_step" && \
   grep -Fq 'subject_idsig="$subject_apk.idsig"' <<<"$proof_step" && \
   [ "$(grep -Fc -- '--v4-signature-file "$subject_idsig"' <<<"$proof_step")" -eq 2 ] && \
   grep -Fq '"$apk_name.idsig" \' <<<"$final_step" && \
   grep -Fq 'apk_idsig="dist/$apk_name.idsig"' <<<"$final_step" && \
   [ "$(grep -Fc -- '--v4-signature-file "$apk_idsig"' <<<"$final_step")" -eq 3 ] && \
   grep -Fq 'Final APK Signature Scheme v4 sidecar is empty or exceeds 1 MiB: $apk_idsig' <<<"$final_step"; then
  pass "the signed APK and its bounded V4 sidecar remain in the exact readable release set"
else
  fail_test "the signed APK and its bounded V4 sidecar remain in the exact readable release set"
fi
# Both tag gates in the workflow run, as written, over the shared release corpus: stable and prerelease (rc, preview)
# tags pass, every other kind is refused.
tag_gates="$(grep -hE '^[[:space:]]*if .*=~ .*RELEASE_TAG|^[[:space:]]*if .*RELEASE_TAG.*=~' "$TMP/verify.sh" "$TMP/package.sh" | sed 's/^[[:space:]]*//')"
tag_gate_disagreements="$(
  while IFS= read -r gate; do
    while IFS=$'\t' read -r kind tag; do
      verdict="$(RELEASE_TAG="$tag" bash -c "$gate echo refused; else echo accepted; fi")"
      case "$kind:$verdict" in stable:accepted|prerelease:accepted|build:refused|refused:refused) ;; *) echo "$kind $tag -> $verdict" ;; esac
    done <<<"$release_tag_vectors"
  done <<<"$tag_gates"
)"
if [ "$(grep -c . <<<"$tag_gates")" -eq 2 ] && [ -z "$tag_gate_disagreements" ]; then
  pass "both release tag gates agree with the shared release corpus"
else
  printf '# %s\n' "$tag_gate_disagreements"
  fail_test "both release tag gates agree with the shared release corpus"
fi
# Without the shared corpus the suite must fail rather than pass its tag checks over nothing. The copy
# differs only by the missing corpus; the file test stops a copy whose load went silent from recursing.
mkdir -p "$TMP/no-corpus"
cp -R "$ROOT/tools" "$ROOT/.github" "$TMP/no-corpus/"
rm -f "$TMP/no-corpus/tools/tests/fixtures/release-identity-corpus.json"
if [ ! -f "$ROOT/tools/tests/fixtures/release-identity-corpus.json" ] || \
   RELEASE_WORKFLOW_UNDER_TEST="$WORKFLOW" bash "$TMP/no-corpus/tools/tests/release_workflow_test.sh" >/dev/null 2>&1; then
  fail_test "the suite fails when the shared release corpus is missing"
else
  pass "the suite fails when the shared release corpus is missing"
fi
if ! grep -Eq '^[[:space:]]*if:[[:space:]]*(\$\{\{[[:space:]]*)?false' <<<"$descriptor_step_yaml$proof_step_yaml$final_step_yaml" && \
   ! grep -Eq '^[[:space:]]*continue-on-error:[[:space:]]*true' <<<"$descriptor_step_yaml$proof_step_yaml$final_step_yaml" && \
   ! grep -Eq '^[[:space:]]*if[[:space:]]+false([[:space:];]|$)' <<<"$descriptor_step" && \
   grep -Fq 'tools/tests/release_workflow_test.sh' "$ROOT/.github/workflows/ci.yml"; then
  pass "active descriptor step and regular host-CI coverage are explicit"
else
  fail_test "active descriptor step and regular host-CI coverage are explicit"
fi

for shell_step in "$descriptor_step" "$proof_step" "$final_step"; do
  if ! bash -n <<<"$shell_step"; then
    fail_test "descriptor release workflow shell is syntactically valid"
    shell_step_syntax_failed=1
    break
  fi
done
if [ "${shell_step_syntax_failed:-0}" -eq 0 ]; then
  pass "descriptor release workflow shell is syntactically valid"
fi

seal_case="$TMP/renderer-seal"
mkdir -p "$seal_case/release-input"
for input in android-gradle-runtime.cdx.json generate_install_descriptor.py panel-assistant-unsigned.apk \
    profile-editor-runtime.cdx.json release-body.md gecko-{arm64-v8a,armeabi-v7a}.{apk,cdx.json}; do
  printf '%s\n' "$input" > "$seal_case/release-input/$input"
done
seal_step=$(extract_named_step 'Seal exact release inputs')
download_step=$(extract_named_step 'Verify exact release inputs')
if (
  set -euo pipefail
  cd "$seal_case"
  GITHUB_OUTPUT="$seal_case/output" bash -e <<<"$seal_step"
  EXPECTED_MANIFEST_SHA256=$(cut -d= -f2 output)
  export EXPECTED_MANIFEST_SHA256
  bash -e <<<"$download_step"
  printf 'different APK\n' > release-input/gecko-arm64-v8a.apk
  ! bash -e <<<"$download_step"
) > "$seal_case/result" 2>&1 && grep -Fq 'gecko-arm64-v8a.apk: FAILED' "$seal_case/result"; then
  pass "release seals both GeckoView APKs and SBOMs and refuses changed bytes on download"
else
  cat "$seal_case/result" >&2
  fail_test "release seals both GeckoView APKs and SBOMs and refuses changed bytes on download"
fi

descriptor_case="$TMP/descriptor-contract"
mkdir -p "$descriptor_case/release-input" "$descriptor_case/dist" \
  "$descriptor_case/android/build-tools/36.0.0" "$descriptor_case/runner-temp" \
  "$descriptor_case/forbidden-write"
chmod 0755 "$TMP" "$descriptor_case" "$descriptor_case/release-input" "$descriptor_case/dist" \
  "$descriptor_case/android" "$descriptor_case/android/build-tools" \
  "$descriptor_case/android/build-tools/36.0.0" "$descriptor_case/runner-temp"
chmod 0777 "$descriptor_case/forbidden-write"
cp "$ROOT/tools/generate_install_descriptor.py" "$descriptor_case/release-input/generate_install_descriptor.py"
# `apk_name` is the descriptor's subject. It carries a `.bin` suffix so that no updater shipped before
# Panel Assistant 0.7.1 finds it.
apk_name=panel-assistant-v1.2.3-rc1-manual-setup-required.apk.bin
descriptor_name=ha-paneld-v1.2.3-rc1-install.json
protocol_name=ha-paneld-v1.2.3-rc1-protocol.json
printf 'authenticated release APK fixture\n' > "$descriptor_case/dist/$apk_name"
cat > "$descriptor_case/android/build-tools/36.0.0/aapt" <<'EOF'
#!/usr/bin/env bash
set -eu
apk_path="$*"
for argument in "$@"; do
  case "$argument" in
    /proc/self/fd/*)
      apk_path="$(readlink "$argument")"
      [ -z "${POISON+x}" ] && [ -z "${KEYSTORE_B64+x}" ] || exit 90
      escape_path="$(dirname "$0")/../../../../forbidden-write/escape"
      if printf 'escaped\n' > "$escape_path" 2>/dev/null; then
        exit 92
      fi
      ;;
  esac
done
# Badging is reproduced in the exact shape real aapt emits for these APKs, captured from
# `aapt dump badging` on a locally built release APK: the trailing platformBuildVersion and
# compileSdkVersion fields on the package line, the doubled space before `label`, and the ABI
# order aapt actually prints. A hand-shortened package line hides whether the workflow's greedy
# `.* name='...'` extraction picks the package or a later attribute.
#
# The package and launcher are read from the real artifact, not assumed. MOCK_BADGING_PACKAGE=old
# reports the retired application id, which every step must refuse.
case "$*" in
  *"dump badging"*)
    if [ "${MOCK_BADGING_PACKAGE:-}" = old ]; then
      cat <<'OLD_ID_BADGING'
package: name='io.github.maxlyth.hapaneld' versionCode='701' versionName='1.2.3-rc1' platformBuildVersionName='17' platformBuildVersionCode='37' compileSdkVersion='37' compileSdkVersionCodename='17'
sdkVersion:'26'
launchable-activity: name='io.panelassistant.android.MainActivity'  label='' icon=''
native-code: 'arm64-v8a' 'armeabi-v7a'
OLD_ID_BADGING
      exit 0
    fi
    native="native-code: 'arm64-v8a' 'armeabi-v7a'"
    case "$apk_path" in
      *arm64-v8a.gecko.bin) native="native-code: 'arm64-v8a'" ;;
      *armeabi-v7a.gecko.bin) native="native-code: 'armeabi-v7a'" ;;
    esac
    cat <<BADGING
package: name='io.panelassistant.android' versionCode='701' versionName='1.2.3-rc1' platformBuildVersionName='17' platformBuildVersionCode='37' compileSdkVersion='37' compileSdkVersionCodename='17'
sdkVersion:'26'
launchable-activity: name='io.panelassistant.android.MainActivity'  label='' icon=''
$native
BADGING
    ;;
  *"dump xmltree"*)
    if [ "${MOCK_XMLTREE_MODE:-}" = foreign-root ]; then
      cat <<'FOREIGN_XMLTREE'
E: manifest (line=2)
  E: application (line=8)
E: foreign-root (line=20)
  E: application (line=21)
    E: meta-data (line=22)
      A: android:name(0x01010003)="io.panelassistant.android.DATABASE_COMPATIBILITY"
      A: android:value(0x01010024)="hapaneld-db:v1:ha-paneld.db:11:14"
FOREIGN_XMLTREE
      exit 0
    fi
    cat <<'XMLTREE'
E: manifest (line=2)
  E: application (line=8)
    E: meta-data (line=10)
      A: android:name(0x01010003)="io.panelassistant.android.DATABASE_COMPATIBILITY" (Raw: "io.panelassistant.android.DATABASE_COMPATIBILITY")
      A: android:value(0x01010024)="hapaneld-db:v1:ha-paneld.db:11:14" (Raw: "hapaneld-db:v1:ha-paneld.db:11:14")
    E: meta-data (line=12)
      A: android:name(0x01010003)="io.panelassistant.android.PANEL_ASSISTANT_PROTOCOL" (Raw: "io.panelassistant.android.PANEL_ASSISTANT_PROTOCOL")
      A: android:value(0x01010024)="hapaneld-native:v1:3:3" (Raw: "hapaneld-native:v1:3:3")
    E: meta-data (line=14)
      A: android:name(0x01010003)="io.github.maxlyth.hapaneld.DATABASE_COMPATIBILITY" (Raw: "io.github.maxlyth.hapaneld.DATABASE_COMPATIBILITY")
      A: android:value(0x01010024)="hapaneld-db:v1:ha-paneld.db:1:2" (Raw: "hapaneld-db:v1:ha-paneld.db:1:2")
    E: meta-data (line=16)
      A: android:name(0x01010003)="io.github.maxlyth.hapaneld.PANEL_ASSISTANT_PROTOCOL" (Raw: "io.github.maxlyth.hapaneld.PANEL_ASSISTANT_PROTOCOL")
      A: android:value(0x01010024)="hapaneld-native:v1:1:1" (Raw: "hapaneld-native:v1:1:1")
    E: activity (line=20)
XMLTREE
    ;;
  *) exit 91 ;;
esac
EOF
cat > "$descriptor_case/android/build-tools/36.0.0/apksigner" <<'EOF'
#!/usr/bin/env bash
set -eu
v4_signature_file=
apk=
print_certs_pem=0
while [ "$#" -gt 0 ]; do
  case "$1" in
    --print-certs-pem) print_certs_pem=1; shift ;;
    --v4-signature-file)
      [ "$#" -ge 2 ] || exit 93
      v4_signature_file=$2
      shift 2
      ;;
    --*) shift ;;
    *) apk=$1; shift ;;
  esac
done
if [ -n "$v4_signature_file" ]; then
  [ "$v4_signature_file" = "$apk.idsig" ] || exit 94
  if ! grep -Fxq 'APK Signature Scheme v4 fixture' "$v4_signature_file"; then
    printf 'V4 signature fixture is invalid.\n' >&2
    exit 95
  fi
fi
printf '%s\n' 'Signer #1 certificate SHA-256 digest: ac6193307fb0b70113aae205d7549406f96e063bc5491b67b1d5694a34b0e339'
# Like the real tool, --print-certs-pem follows the signer lines with each certificate's PEM. The
# test signing certificate stands in for the release one; the cases run from the case directory.
if [ "$print_certs_pem" -eq 1 ]; then
  cat test-release-certificate.pem
fi
EOF
chmod 0755 "$descriptor_case/android/build-tools/36.0.0/aapt" \
  "$descriptor_case/android/build-tools/36.0.0/apksigner"

java_home="$(dirname "$(dirname "$(readlink -f "$(command -v keytool)")")")"
if (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    JAVA_HOME="$java_home" \
    POISON=must-not-reach-generator \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <(extract_named_step 'Generate bounded install descriptor without release credentials')
) > "$descriptor_case/generate.log" 2>&1 && \
   [ -f "$descriptor_case/dist/$descriptor_name" ] && \
   [ ! -L "$descriptor_case/dist/$descriptor_name" ] && \
   [ ! -e "$descriptor_case/forbidden-write/escape" ] && \
   [ "$(jq 'keys | length' "$descriptor_case/dist/$descriptor_name")" -eq 13 ] && \
   jq -e --arg apk_name "$apk_name" '
     .schema == "io.panelassistant.android.install.v1" and
     .releaseTag == "v1.2.3-rc1" and
     .versionName == "1.2.3-rc1" and
     .versionCode == 701 and
     .apkName == $apk_name and
     .minSdk == 26 and
     .supportedAbis == ["arm64-v8a", "armeabi-v7a"] and
     .databaseCompatibility == "hapaneld-db:v1:ha-paneld.db:11:14" and
     .packageId == "io.panelassistant.android" and
     .launchComponent == "io.panelassistant.android/io.panelassistant.android.MainActivity"
   ' "$descriptor_case/dist/$descriptor_name" >/dev/null; then
  pass "credential-free step behaviorally generates the exact 13-field descriptor"
else
  sed -n '1,80p' "$descriptor_case/generate.log" >&2
  fail_test "credential-free step behaviorally generates the exact 13-field descriptor"
fi

if jq -e --arg sha "$(sha256sum "$descriptor_case/dist/$apk_name" | cut -d' ' -f1)" '
    keys == ["artifacts","schema"] and .schema == "io.panelassistant.android.protocol.v1" and
    (.artifacts | map(.apkSha256)) == [$sha] and
    all(.artifacts[]; .protocolMin == 3 and .protocolMax == 3)' \
    "$descriptor_case/dist/$protocol_name" >/dev/null && \
   [ "$(find "$descriptor_case/dist" -maxdepth 1 -name '*install.json' | wc -l)" -eq 1 ]; then
  pass "credential-free generator publishes one descriptor and a protocol companion binding the exact APK hash"
else
  fail_test "credential-free generator publishes one descriptor and a protocol companion binding the exact APK hash"
fi

key_store="$descriptor_case/test-release.p12"
key_password=test-release-password
key_alias=test-release
"$java_home/bin/keytool" -genkeypair \
  -alias "$key_alias" \
  -keyalg RSA \
  -keysize 2048 \
  -dname 'CN=release workflow contract test' \
  -validity 2 \
  -storetype PKCS12 \
  -keystore "$key_store" \
  -storepass "$key_password" \
  -keypass "$key_password" \
  -noprompt >/dev/null 2>&1
"$java_home/bin/keytool" -exportcert -rfc \
  -alias "$key_alias" \
  -keystore "$key_store" \
  -storepass "$key_password" \
  > "$descriptor_case/test-release-certificate.pem"
openssl x509 -pubkey -noout \
  -in "$descriptor_case/test-release-certificate.pem" \
  > "$descriptor_case/test-release-public-key.pem"
test_public_key_sha256=$(openssl pkey -pubin \
  -in "$descriptor_case/test-release-public-key.pem" \
  -outform DER | sha256sum | cut -d' ' -f1)
printf '{}\n' > "$descriptor_case/dist/ha-paneld-v1.2.3-rc1-android-gradle-runtime.cdx.json"
printf '{}\n' > "$descriptor_case/dist/ha-paneld-v1.2.3-rc1-profile-editor-runtime.cdx.json"
printf 'APK Signature Scheme v4 fixture\n' > "$descriptor_case/dist/$apk_name.idsig"
(cd "$descriptor_case/dist" && sha256sum "$apk_name" > "$apk_name.sha256")
export GITHUB_SHA=0123456789012345678901234567890123456789
for abi in arm64-v8a armeabi-v7a; do
  variant="ha-paneld-v1.2.3-rc1-$abi.gecko.bin"
  printf '%s\n' "$abi" > "$descriptor_case/dist/$variant"
  cp "$descriptor_case/dist/$apk_name.idsig" "$descriptor_case/dist/$variant.idsig"
  printf '{}\n' > "$descriptor_case/dist/ha-paneld-v1.2.3-rc1-$abi-gecko.cdx.json"
done
keystore_b64=$(base64 -w 0 "$key_store")
test_proof_step=$(sed \
  "s/502bf38874682ff337f187022b904adbc3ab0b387fd7ceb4043ce722997273f3/$test_public_key_sha256/g" \
  <<<"$proof_step")
if (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    JAVA_HOME="$java_home" \
    KEYSTORE_B64="$keystore_b64" \
    KEYSTORE_PASSWORD="$key_password" \
    KEY_ALIAS="$key_alias" \
    KEY_PASSWORD="$key_password" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_proof_step"
) > "$descriptor_case/proof.log" 2>&1 && \
   openssl dgst -sha256 \
     -verify "$descriptor_case/test-release-public-key.pem" \
     -signature "$descriptor_case/dist/$descriptor_name.sig" \
     "$descriptor_case/dist/$descriptor_name" >/dev/null; then
  pass "proof step behaviorally rechecks content, signs the descriptor, and verifies its signature"
else
  sed -n '1,120p' "$descriptor_case/proof.log" >&2
  fail_test "proof step behaviorally rechecks content, signs the descriptor, and verifies its signature"
fi

if openssl dgst -sha256 -verify "$descriptor_case/test-release-public-key.pem" \
    -signature "$descriptor_case/dist/$protocol_name.sig" "$descriptor_case/dist/$protocol_name" >/dev/null; then
  pass "proof step signs and verifies the exact APK protocol companion"
else
  fail_test "proof step signs and verifies the exact APK protocol companion"
fi
cp "$descriptor_case/dist/$descriptor_name" "$descriptor_case/signed-descriptor.json"
# The package mutation moves the launch component with it, so only the package binding can refuse it.
for mutation in '.packageId = "io.github.maxlyth.hapaneld" | .launchComponent = "io.github.maxlyth.hapaneld/io.panelassistant.android.MainActivity"' '.apkSha256 = ("0" * 64)'; do
  jq -cS "$mutation" "$descriptor_case/signed-descriptor.json" > "$descriptor_case/dist/$descriptor_name"
  rm -f "$descriptor_case/dist/$descriptor_name.sig"
  if ! (
    cd "$descriptor_case" || exit 1
    ANDROID_HOME="$descriptor_case/android" JAVA_HOME="$java_home" \
      KEYSTORE_B64="$keystore_b64" KEYSTORE_PASSWORD="$key_password" KEY_ALIAS="$key_alias" KEY_PASSWORD="$key_password" \
      RELEASE_TAG=v1.2.3-rc1 RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_proof_step"
  ) > "$descriptor_case/mutated-proof.log" 2>&1 && \
     [ ! -e "$descriptor_case/dist/$descriptor_name.sig" ] && \
     grep -Fq 'exact canonical 13-field APK contract' "$descriptor_case/mutated-proof.log"; then
    pass "proof refuses an altered descriptor before signing: $mutation"
  else
    fail_test "proof refuses an altered descriptor before signing: $mutation"
  fi
  cp "$descriptor_case/signed-descriptor.json" "$descriptor_case/dist/$descriptor_name"
done

cp "$descriptor_case/dist/$protocol_name" "$descriptor_case/original-protocol.json"
jq -cS '.artifacts[0].protocolMax = 4' "$descriptor_case/original-protocol.json" > "$descriptor_case/dist/$protocol_name"
rm -f "$descriptor_case/dist/$protocol_name.sig"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" JAVA_HOME="$java_home" \
    KEYSTORE_B64="$keystore_b64" KEYSTORE_PASSWORD="$key_password" \
    KEY_ALIAS="$key_alias" KEY_PASSWORD="$key_password" RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_proof_step"
) > "$descriptor_case/tampered-protocol-proof.log" 2>&1 && \
   [ ! -e "$descriptor_case/dist/$protocol_name.sig" ] && \
   grep -Fq 'Protocol companion does not bind the exact signed APK.' "$descriptor_case/tampered-protocol-proof.log"; then
  pass "proof signing refuses a changed protocol range despite an unchanged APK hash"
else
  sed -n '1,80p' "$descriptor_case/tampered-protocol-proof.log" >&2
  fail_test "proof signing refuses a changed protocol range despite an unchanged APK hash"
fi
cp "$descriptor_case/original-protocol.json" "$descriptor_case/dist/$protocol_name"

cp "$descriptor_case/dist/$descriptor_name" "$descriptor_case/original-descriptor.json"
jq -cS '.versionCode = 702' "$descriptor_case/original-descriptor.json" \
  > "$descriptor_case/dist/$descriptor_name"
rm -f "$descriptor_case/dist/$descriptor_name.sig"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    JAVA_HOME="$java_home" \
    KEYSTORE_B64="$keystore_b64" \
    KEYSTORE_PASSWORD="$key_password" \
    KEY_ALIAS="$key_alias" \
    KEY_PASSWORD="$key_password" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_proof_step"
) > "$descriptor_case/tampered-proof.log" 2>&1 && \
   [ ! -e "$descriptor_case/dist/$descriptor_name.sig" ] && \
   grep -Fq 'exact canonical 13-field APK contract' "$descriptor_case/tampered-proof.log"; then
  pass "proof signing refuses a descriptor whose authenticated APK content binding was changed"
else
  sed -n '1,80p' "$descriptor_case/tampered-proof.log" >&2
  fail_test "proof signing refuses a descriptor whose authenticated APK content binding was changed"
fi

cp "$descriptor_case/original-descriptor.json" "$descriptor_case/dist/$descriptor_name"
rm -f "$descriptor_case/dist/$descriptor_name.sig"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    JAVA_HOME="$java_home" \
    KEYSTORE_B64="$keystore_b64" \
    KEYSTORE_PASSWORD="$key_password" \
    KEY_ALIAS="$key_alias" \
    KEY_PASSWORD="$key_password" \
    MOCK_XMLTREE_MODE=foreign-root \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_proof_step"
) > "$descriptor_case/foreign-root-proof.log" 2>&1 && \
   [ ! -e "$descriptor_case/dist/$descriptor_name.sig" ] && \
   grep -Fq 'database compatibility contract is invalid' "$descriptor_case/foreign-root-proof.log"; then
  pass "proof signing rejects database metadata from a same-indent foreign application node"
else
  sed -n '1,80p' "$descriptor_case/foreign-root-proof.log" >&2
  fail_test "proof signing rejects database metadata from a same-indent foreign application node"
fi

(
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    JAVA_HOME="$java_home" \
    KEYSTORE_B64="$keystore_b64" \
    KEYSTORE_PASSWORD="$key_password" \
    KEY_ALIAS="$key_alias" \
    KEY_PASSWORD="$key_password" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_proof_step"
) > "$descriptor_case/restored-proof.log" 2>&1
test_final_step=$(sed \
  "s/502bf38874682ff337f187022b904adbc3ab0b387fd7ceb4043ce722997273f3/$test_public_key_sha256/g" \
  <<<"$final_step")
if (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_final_step"
) > "$descriptor_case/final.log" 2>&1; then
  pass "final pre-upload step behaviorally verifies the exact asset set, checksums, APK signer, and signatures"
else
  sed -n '1,120p' "$descriptor_case/final.log" >&2
  fail_test "final pre-upload step behaviorally verifies the exact asset set, checksums, APK signer, and signatures"
fi

if jq -e --arg commit "$GITHUB_SHA" '
    .schema == "panel-assistant-renderers-v1" and .channel == "release" and
    (.builds | length) == 1 and (.builds[0] | .commit == $commit and
      .versionCode == 701 and .versionName == "1.2.3-rc1" and
      (.variants | map(.abi)) == ["arm64-v8a","armeabi-v7a"] and
      all(.variants[]; .renderer == "gecko" and .minSdk == 26 and .protocolMin == 3 and .protocolMax == 3))
  ' "$descriptor_case/dist/ha-paneld-v1.2.3-rc1-renderers.json" >/dev/null; then
  pass "the signed renderer companion binds both ARM targets to the release"
else
  fail_test "the signed renderer companion binds both ARM targets to the release"
fi
cp "$descriptor_case/dist/$variant" "$descriptor_case/original-gecko"
printf 'changed bytes\n' > "$descriptor_case/dist/$variant"
if (cd "$descriptor_case" && ANDROID_HOME="$descriptor_case/android" RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_final_step") >/dev/null 2>&1; then
  fail_test "final verification refuses a changed GeckoView asset"
else
  pass "final verification refuses a changed GeckoView asset"
fi
cp "$descriptor_case/original-gecko" "$descriptor_case/dist/$variant"

# The retired bridge assets cannot come back: a leftover bridge APK or bridge descriptor fails the exact
# inventory before publication.
retired_inventory_refused=1
for retired in ha-paneld-v1.2.3-rc1-manual-setup-required.apk.bin ha-paneld-v1.2.3-rc1-bridge-install.json; do
  printf 'retired asset fixture\n' > "$descriptor_case/dist/$retired"
  if (
    cd "$descriptor_case" || exit 1
    ANDROID_HOME="$descriptor_case/android" RELEASE_TAG=v1.2.3-rc1 \
      RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_final_step"
  ) > "$descriptor_case/retired-asset-final.log" 2>&1 || \
     ! grep -Fq 'Final release asset set is not exact' "$descriptor_case/retired-asset-final.log"; then
    retired_inventory_refused=0
  fi
  rm -f "$descriptor_case/dist/$retired"
done
if [ "$retired_inventory_refused" -eq 1 ]; then
  pass "final exact inventory refuses a retired bridge APK or bridge descriptor asset"
else
  fail_test "final exact inventory refuses a retired bridge APK or bridge descriptor asset"
fi

cp "$descriptor_case/dist/$apk_name.idsig" "$descriptor_case/original.idsig"
printf 'corrupt V4 signature fixture\n' > "$descriptor_case/dist/$apk_name.idsig"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_final_step"
) > "$descriptor_case/corrupt-idsig-final.log" 2>&1 && \
   grep -Fq 'V4 signature fixture is invalid.' "$descriptor_case/corrupt-idsig-final.log"; then
  pass "final pre-upload verification rejects a corrupt V4 signature sidecar"
else
  fail_test "final pre-upload verification rejects a corrupt V4 signature sidecar"
fi
mv "$descriptor_case/original.idsig" "$descriptor_case/dist/$apk_name.idsig"

openssl pkcs12 \
  -in "$key_store" \
  -nodes \
  -nocerts \
  -passin "pass:$key_password" \
  -out "$descriptor_case/test-release-private-key.pem" >/dev/null 2>&1
cp "$descriptor_case/dist/$descriptor_name.sig" "$descriptor_case/original-descriptor.sig"
for mutation in '.versionCode = 702' '.packageId = "io.github.maxlyth.hapaneld"'; do
  jq -cS "$mutation" "$descriptor_case/original-descriptor.json" > "$descriptor_case/dist/$descriptor_name"
  openssl dgst -sha256 -sign "$descriptor_case/test-release-private-key.pem" \
    -out "$descriptor_case/dist/$descriptor_name.sig" "$descriptor_case/dist/$descriptor_name"
  if ! (
    cd "$descriptor_case" || exit 1
    ANDROID_HOME="$descriptor_case/android" RELEASE_TAG=v1.2.3-rc1 \
      RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_final_step"
  ) > "$descriptor_case/mixed-final.log" 2>&1 && \
     grep -Fq 'does not bind the exact final release APK' "$descriptor_case/mixed-final.log"; then
    pass "final publication refuses a validly signed descriptor with foreign content: $mutation"
  else
    fail_test "final publication refuses a validly signed descriptor with foreign content: $mutation"
  fi
done
cp "$descriptor_case/original-descriptor.json" "$descriptor_case/dist/$descriptor_name"
cp "$descriptor_case/original-descriptor.sig" "$descriptor_case/dist/$descriptor_name.sig"
jq -cS '.artifacts[0].apkSha256 = ("0" * 64)' "$descriptor_case/original-protocol.json" > "$descriptor_case/dist/$protocol_name"
openssl dgst -sha256 -sign "$descriptor_case/test-release-private-key.pem" \
  -out "$descriptor_case/dist/$protocol_name.sig" "$descriptor_case/dist/$protocol_name"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" bash <<<"$test_final_step"
) > "$descriptor_case/foreign-protocol-final.log" 2>&1 && \
   grep -Fq 'Final protocol companion does not bind the exact final APK.' "$descriptor_case/foreign-protocol-final.log"; then
  pass "final pre-upload verification rejects a valid signed protocol companion for another APK"
else
  sed -n '1,80p' "$descriptor_case/foreign-protocol-final.log" >&2
  fail_test "final pre-upload verification rejects a valid signed protocol companion for another APK"
fi
cp "$descriptor_case/original-protocol.json" "$descriptor_case/dist/$protocol_name"
openssl dgst -sha256 -sign "$descriptor_case/test-release-private-key.pem" \
  -out "$descriptor_case/dist/$protocol_name.sig" "$descriptor_case/dist/$protocol_name"
printf 'different valid same-tag APK fixture\n' > "$descriptor_case/foreign.apk"
foreign_apk_sha256=$(sha256sum "$descriptor_case/foreign.apk" | cut -d' ' -f1)
foreign_apk_size=$(stat --format='%s' "$descriptor_case/foreign.apk")
jq -cS \
  --arg apk_sha256 "$foreign_apk_sha256" \
  --argjson apk_size "$foreign_apk_size" \
  '.apkSha256 = $apk_sha256 | .apkSize = $apk_size' \
  "$descriptor_case/original-descriptor.json" > "$descriptor_case/dist/$descriptor_name"
openssl dgst -sha256 \
  -sign "$descriptor_case/test-release-private-key.pem" \
  -out "$descriptor_case/dist/$descriptor_name.sig" \
  "$descriptor_case/dist/$descriptor_name"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_final_step"
) > "$descriptor_case/mixed-valid-final.log" 2>&1 && \
   grep -Fq 'does not bind the exact final release APK' "$descriptor_case/mixed-valid-final.log"; then
  pass "final pre-upload verification rejects a valid signed descriptor for another same-tag APK"
else
  sed -n '1,80p' "$descriptor_case/mixed-valid-final.log" >&2
  fail_test "final pre-upload verification rejects a valid signed descriptor for another same-tag APK"
fi

cp "$descriptor_case/original-descriptor.json" "$descriptor_case/dist/$descriptor_name"
openssl dgst -sha256 \
  -sign "$descriptor_case/test-release-private-key.pem" \
  -out "$descriptor_case/dist/$descriptor_name.sig" \
  "$descriptor_case/dist/$descriptor_name"
printf '\n' >> "$descriptor_case/dist/$descriptor_name"
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_final_step"
) > "$descriptor_case/tampered-final.log" 2>&1; then
  pass "final pre-upload verification refuses a descriptor changed after proof signing"
else
  fail_test "final pre-upload verification refuses a descriptor changed after proof signing"
fi

# --- one installable APK per tag ---------------------------------------------------------------
#
# The release publishes one APK, under io.panelassistant.android. Three things have to hold together
# or panels in the field break:
#   1. it is built once and asserted to carry that application id;
#   2. it keeps the asset name earlier releases used, plus a `.bin` suffix;
#   3. the published release carries no asset ending `.apk`: the app's own updater through
#      0.9.11, old install.sh copies and Panel Assistant 0.7.0 all look for one, and none of them may
#      move a panel onto this release. Only Panel Assistant 0.7.1 resolves the `.apk.bin` name.

build_step="$(extract_named_step 'Build release APK')"
collect_step="$(extract_named_step 'Collect unsigned release inputs')"
ordering_step="$(extract_named_step 'Verify shipped updaters find no installable APK')"
package_apk_job="$(awk '/^  package-apk:$/ { in_job=1 } /^  seal:$/ { exit } in_job' "$WORKFLOW")"

if grep -Fqx './gradlew ${GRADLE_OFFLINE:+--offline} :app:assembleRelease -x lintVitalRelease --stacktrace' <<<"$build_step" && \
   ! grep -Fq 'appIdentity' "$WORKFLOW" && \
   grep -Fq 'target: [webview, arm64-v8a, armeabi-v7a]' <<<"$package_apk_job" && \
   [ "$(grep -Fxc '          path: release-build/' <<<"$package_job")" -eq 1 ] && \
   [ "$(grep -Fxc '          path: release-build' <<<"$package_job")" -eq 1 ] && \
   grep -Fq 'cp "${unsigned_apks[0]}" release-input/panel-assistant-unsigned.apk' <<<"$collect_step" && \
   grep -Fq 'if [ "$application_id" != io.panelassistant.android ]; then' <<<"$collect_step" && \
   grep -Fq 'Unsigned APK versionName is' <<<"$collect_step"; then
  pass "the package job builds the default and two GeckoView APKs and checks default identity"
else
  fail_test "the package job builds the default and two GeckoView APKs and checks default identity"
fi

if grep -Fq 'release-input/panel-assistant-unsigned.apk' <<<"$asset_step" && \
   grep -Fq 'if [ "$package_name" != io.panelassistant.android ]; then' <<<"$asset_step" && \
   [ "$(grep -Fc 'expected_signer_digest=ac6193307fb0b70113aae205d7549406f96e063bc5491b67b1d5694a34b0e339' <<<"$asset_step")" -eq 1 ] && \
   [ "$(grep -Fc 'authenticate_apk "$signed_apk" "$apk_name"' <<<"$proof_step")" -eq 1 ]; then
  pass "the APK is signed and authenticated under the one release certificate"
else
  fail_test "the APK is signed and authenticated under the one release certificate"
fi

if grep -Fq 'Verify shipped updaters find no installable APK' <<<"$publish_job" && \
   [ "$(grep -Fc 'manual-setup-required.apk"' "$WORKFLOW")" -eq 0 ]; then
  pass "publication is followed by the no-APK-asset check and no step names a .apk asset"
else
  fail_test "publication is followed by the no-APK-asset check and no step names a .apk asset"
fi

# The release jobs restore the Gradle home CI saves on main and never save one: setup-gradle caches
# nothing, and the release-gradle-home action runs only in its default read mode. Full lint runs on every
# push to main or a candidate branch, never on tags, so the verify gate finds a finished "Android lint" check for the exact
# commit instead of waiting on a run the tag started.
LINT_WORKFLOW="${RELEASE_LINT_WORKFLOW_UNDER_TEST:-$ROOT/.github/workflows/lint.yml}"
if [ "$(grep -Fc 'uses: gradle/actions/setup-gradle@' "$WORKFLOW")" -eq 2 ] && \
   [ "$(grep -Fxc '          cache-provider: basic' "$WORKFLOW")" -eq 2 ] && \
   [ "$(grep -Fxc '          cache-disabled: true' "$WORKFLOW")" -eq 2 ] && \
   [ "$(grep -Fxc '        uses: ./.github/actions/release-gradle-home' "$WORKFLOW")" -eq 2 ] && \
   ! grep -Eq 'cache-write-only|mode: (save|lookup)|actions/cache/save@' "$WORKFLOW" && \
   grep -Fqx '    name: Android lint' "$LINT_WORKFLOW" && \
   grep -Fqx "    branches: [main, 'release/[0-9]+.[0-9]+']" "$LINT_WORKFLOW" && \
   ! grep -Eq '^[[:space:]]+tags:' "$LINT_WORKFLOW"; then
  pass "release builds only read main's Gradle cache and publication waits on source branch lint"
else
  fail_test "release builds only read main's Gradle cache and publication waits on source branch lint"
fi

# The nightly lint skips the Gradle lint for a commit whose push lint already passed, so it never re-lints
# that commit cold on the hosted runner (366 to 654 s against the 600 s cap). Schedules stay hosted and
# the lint job keeps its cap; a commit without a passed push lint, or a failed look-up, is still linted.
lint_job="$(awk '/^  lint:$/ { in_job=1; next } /^  [A-Za-z0-9_-]+:$/ { in_job=0 } in_job' "$LINT_WORKFLOW")"
pushed_job="$(awk '/^  already-linted:$/ { in_job=1; next } /^  [A-Za-z0-9_-]+:$/ { in_job=0 } in_job' "$LINT_WORKFLOW")"
run_push_lint_lookup() {  # gh_output gh_status output_file
  lookup_bin="$TMP/lookup-bin"
  mkdir -p "$lookup_bin"
  printf '%s\n' '#!/usr/bin/env bash' 'printf "%s\n" "$*" >> "$LOOKUP_CALLS"' 'printf "%s\n" "$LOOKUP_OUTPUT"' 'exit "$LOOKUP_STATUS"' > "$lookup_bin/gh"
  chmod +x "$lookup_bin/gh"
  : > "$3"
  : > "$TMP/lookup-calls"
  PATH="$lookup_bin:$PATH" LOOKUP_OUTPUT="$1" LOOKUP_STATUS="$2" LOOKUP_CALLS="$TMP/lookup-calls" GITHUB_OUTPUT="$3" \
    GITHUB_REPOSITORY=panel-assistant/android GITHUB_SHA=1111111111111111111111111111111111111111 \
    bash <(awk '$0 == "        run: |" { in_script=1; next } in_script && /^      - / { exit } in_script { print substr($0, 11) }' <<<"$pushed_job") > /dev/null 2>&1
}
run_push_lint_lookup 1 0 "$TMP/lookup-passed.out"; lookup_passed=$?
passed_call="$(cat "$TMP/lookup-calls")"
run_push_lint_lookup 0 0 "$TMP/lookup-none.out"; lookup_none=$?
run_push_lint_lookup "" 1 "$TMP/lookup-error.out"; lookup_error=$?
if [ "$lookup_passed" -eq 0 ] && [ "$(cat "$TMP/lookup-passed.out")" = "linted=true" ] && \
   grep -Fq 'actions/workflows/lint.yml/runs?head_sha=1111111111111111111111111111111111111111&event=push&branch=main&status=success' <<<"$passed_call" && \
   [ "$lookup_none" -eq 0 ] && [ "$(cat "$TMP/lookup-none.out")" = "linted=false" ] && \
   [ "$lookup_error" -ne 0 ] && ! grep -Fq 'linted=true' "$TMP/lookup-error.out" && \
   grep -Fqx "    if: github.event_name == 'schedule'" <<<"$pushed_job" && \
   grep -Fqx "    runs-on: ubuntu-24.04" <<<"$pushed_job" && \
   grep -Fqx "      actions: read" <<<"$pushed_job" && \
   grep -Fqx "      linted: \${{ steps.push-lint.outputs.linted }}" <<<"$pushed_job" && \
   grep -Fqx "    needs: already-linted" <<<"$lint_job" && \
   grep -Fqx "    if: \${{ !cancelled() && needs.already-linted.outputs.linted != 'true' }}" <<<"$lint_job" && \
   grep -Fqx "    timeout-minutes: 10" <<<"$lint_job" && \
   grep -Fq "runs-on: \${{ (github.event_name == 'push' || github.event_name == 'workflow_dispatch') && " <<<"$lint_job"; then
  pass "the nightly lint skips a commit whose push lint passed, lints any other, and keeps its 10-minute cap"
else
  fail_test "the nightly lint skips a commit whose push lint passed, lints any other, and keeps its 10-minute cap"
fi

# Each job starts from a clean checkout of the tag, or none at all. A step may read a repository path
# only if Git tracks it (generated files such as the bundled helper assets are ignored and absent), and
# a build output only after a Gradle run in the same job. `seal` has no checkout, so it reads no
# repository path. A job that reads a file another job generated fails on every clean release.
if python3 - "$WORKFLOW" "$ROOT" <<'PY'
import re
import subprocess
import sys
from pathlib import Path

lines = Path(sys.argv[1]).read_text().splitlines()
tracked = set(subprocess.run(["git", "-C", sys.argv[2], "ls-files"], check=True, capture_output=True, text=True).stdout.splitlines())
headers = [index for index, line in enumerate(lines) if re.fullmatch(r"  [\w-]+:", line)]
problems = []
for start, end in zip(headers, [*headers[1:], len(lines)]):
    job = lines[start].strip().rstrip(":")
    if job not in {"package", "package-apk", "seal"}:
        continue
    gradle_ran = False
    for line in lines[start:end]:
        if line.lstrip().startswith("#"):
            continue
        for path in re.findall(r"app/[\w./-]+", line):
            path = path.rstrip(".")
            if job == "seal":
                problems.append(f"{job}: reads {path} without a checkout")
            elif path.startswith("app/build/"):
                if not gradle_ran:
                    problems.append(f"{job}: reads {path} before any Gradle run")
            elif path not in tracked and not any(name.startswith(path.rstrip("/") + "/") for name in tracked):
                problems.append(f"{job}: reads untracked {path}")
        if "./gradlew " in line:
            gradle_ran = True
for problem in problems:
    print(problem, file=sys.stderr)
sys.exit(1 if problems else 0)
PY
then
  pass "package, APK and seal jobs read only tracked files or outputs they built themselves"
else
  fail_test "package, APK and seal jobs read only tracked files or outputs they built themselves"
fi

seal_helper_step="$(extract_named_step 'Verify standalone helpers match APK-bundled helpers')"
if grep -Fq 'unzip -p release-input/panel-assistant-unsigned.apk assets/hapaneld-helper-arm | cmp release-input/hapaneld-helper-armeabi-v7a -' <<<"$seal_helper_step" && \
   grep -Fq 'unzip -p release-input/panel-assistant-unsigned.apk assets/hapaneld-helper-arm64 | cmp release-input/hapaneld-helper-arm64-v8a -' <<<"$seal_helper_step" && \
   grep -Fq 'set -euo pipefail' <<<"$seal_helper_step"; then
  pass "standalone helpers are compared with the helper packaged in the APK"
else
  fail_test "standalone helpers are compared with the helper packaged in the APK"
fi

# Source-text reason: earlier installers compare these published wire identifiers byte
# for byte; absence of retired identifiers across hosted steps is a compatibility contract.
# From 0.9.11 the schemas and meta-data keys carry the new id. Panel Assistant 0.8.0 and older compare
# the schemas byte for byte and skip such a release, so the old spellings must not survive anywhere in
# the workflow: a release that published one of them would reach installers that cannot drive it.
if [ "$(grep -Fc 'io.panelassistant.android.install.v1' "$WORKFLOW")" -ge 1 ] && \
   ! grep -Eq 'io[.]github[.]maxlyth[.]hapaneld[.](install|protocol|buildfeed|DATABASE_COMPATIBILITY|PANEL_ASSISTANT_PROTOCOL)' "$WORKFLOW" && \
   grep -Fq "'io.panelassistant.android.DATABASE_COMPATIBILITY'" <<<"$proof_step" && \
   grep -Fq 'hapaneld-db:v1:ha-paneld\.db' <<<"$proof_step" && \
   grep -Fq '.schema == "io.panelassistant.android.install.v1"' <<<"$final_step" && \
   grep -Fq 'verify_final_descriptor "$apk_name" "$descriptor_name" io.panelassistant.android' <<<"$final_step" && \
   grep -Fq '.launchComponent == ($package_id+"/io.panelassistant.android.MainActivity")' <<<"$final_step" && \
   ! grep -Fq 'io.github.maxlyth.hapaneld' "$WORKFLOW"; then
  pass "schemas, metadata keys and the application id carry only the new id"
else
  fail_test "schemas, metadata keys and the application id carry only the new id"
fi

# Behavioral: the final step refuses an APK carrying the retired application id.
if ! (
  cd "$descriptor_case" || exit 1
  ANDROID_HOME="$descriptor_case/android" \
    MOCK_BADGING_PACKAGE=old \
    RELEASE_TAG=v1.2.3-rc1 \
    RUNNER_TEMP="$descriptor_case/runner-temp" \
    bash <<<"$test_final_step"
) > "$descriptor_case/old-id-final.log" 2>&1 && \
   grep -Fq 'does not carry the io.panelassistant.android application id' "$descriptor_case/old-id-final.log"; then
  pass "final pre-upload verification rejects an APK carrying the old application id"
else
  sed -n '1,80p' "$descriptor_case/old-id-final.log" >&2
  fail_test "final pre-upload verification rejects an APK carrying the old application id"
fi

# Behavioral: the post-publication no-APK-asset guard, driven against a mocked release listing that
# returns every asset name, companions included. The mock ignores `--jq`, so all filtering is the
# step's own. Accepted: the exact asset set the final verification publishes. Refused: one stray
# asset ending `.apk` (in any case), a release missing the `.apk.bin`, and one with a foreign or
# retired bridge `.apk.bin` beside it.
ordering_case="$TMP/publish-ordering"
mkdir -p "$ordering_case/mock-bin"
cat > "$ordering_case/mock-bin/gh" <<'MOCK_GH'
#!/usr/bin/env bash
set -eu
printf '%s\n' $MOCK_RELEASE_ASSETS
MOCK_GH
chmod 0755 "$ordering_case/mock-bin/gh"

run_ordering_case() {
  (
    cd "$ordering_case" || exit 1
    PATH="$ordering_case/mock-bin:$PATH" \
      MOCK_RELEASE_ASSETS="$1" \
      RELEASE_REPOSITORY=panel-assistant/android \
      RELEASE_TAG=v1.2.3-rc1 \
      bash <<<"$ordering_step"
  ) > "$ordering_case/ordering.log" 2>&1
}

gate_apk=panel-assistant-v1.2.3-rc1-manual-setup-required.apk.bin
gate_others="ha-paneld-v1.2.3-rc1-android-gradle-runtime.cdx.json ha-paneld-v1.2.3-rc1-install.json ha-paneld-v1.2.3-rc1-install.json.sig ha-paneld-v1.2.3-rc1-protocol.json ha-paneld-v1.2.3-rc1-protocol.json.sig"
gate_companions="$gate_apk.idsig $gate_apk.sha256 $gate_apk.sha256.sig"
gate_release="$gate_others $gate_companions $gate_apk"
if run_ordering_case "$gate_release" || ! grep -Fq 'Missing renderer asset' "$ordering_case/ordering.log"; then
  fail_test "the release must include the renderer companion"
else
  pass "the release must include the renderer companion"
fi
gate_release+=" ha-paneld-v1.2.3-rc1-renderers.json ha-paneld-v1.2.3-rc1-renderers.json.sig"
for abi in arm64-v8a armeabi-v7a; do
  gate_release+=" ha-paneld-v1.2.3-rc1-$abi.gecko.bin ha-paneld-v1.2.3-rc1-$abi.gecko.bin.idsig ha-paneld-v1.2.3-rc1-$abi-gecko.cdx.json"
done

if run_ordering_case "$gate_release"; then
  pass "no-APK-asset guard accepts a release whose only APK is the one .apk.bin"
else
  sed -n '1,40p' "$ordering_case/ordering.log" >&2
  fail_test "no-APK-asset guard accepts a release whose only APK is the one .apk.bin"
fi

gate_apk_refused=1
for stray in ha-paneld-v1.2.3-rc1-manual-setup-required.apk panel-assistant-v1.2.3-rc1-manual-setup-required.apk renamed.APK; do
  if run_ordering_case "$gate_release $stray" || \
     ! grep -Fq 'carries an asset ending .apk' "$ordering_case/ordering.log"; then
    sed -n '1,40p' "$ordering_case/ordering.log" >&2
    gate_apk_refused=0
  fi
done
if [ "$gate_apk_refused" -eq 1 ]; then
  pass "no-APK-asset guard refuses a release carrying any asset ending .apk"
else
  fail_test "no-APK-asset guard refuses a release carrying any asset ending .apk"
fi

gate_set_refused=1
for gate_assets in "$gate_others $gate_companions" \
    "$gate_release foreign-v1.2.3-rc1.apk.bin"; do
  if run_ordering_case "$gate_assets" || \
     ! grep -Fq "expected exactly '$gate_apk'" "$ordering_case/ordering.log"; then
    sed -n '1,40p' "$ordering_case/ordering.log" >&2
    gate_set_refused=0
  fi
done
if [ "$gate_set_refused" -eq 1 ]; then
  pass "no-APK-asset guard refuses a release whose .apk.bin assets are not exactly the one APK"
else
  fail_test "no-APK-asset guard refuses a release whose .apk.bin assets are not exactly the one APK"
fi

# --- retired assets stay retired -------------------------------------------------------------
#
# The one-line installer, the provisioner and the standalone root helpers are no longer release
# assets (2026-10-06): no Panel Assistant release fetches them and the app bundles its own helper.
# The helper is still built as a comparison input under the internal name `hapaneld-helper-*`, but
# no published name, upload, checksum or signature for any of them may come back.
retired_asset_hits="$(grep -nE 'ha-paneld-(installer|provision|helper)-|provisioner_name|helper_arm(64)?_name|installer_public_key|scripts/(install|provision)\.sh' "$WORKFLOW" || true)"
if [ -z "$retired_asset_hits" ] && \
   grep -Fq 'rm -f release-input/hapaneld-helper-armeabi-v7a release-input/hapaneld-helper-arm64-v8a' <<<"$seal_helper_step"; then
  pass "the workflow publishes no installer, provisioner or standalone helper asset"
else
  printf '%s\n' "$retired_asset_hits" >&2
  fail_test "the workflow publishes no installer, provisioner or standalone helper asset"
fi

# --- release catalogue publication -----------------------------------------------------------
# The release process rebuilds the website's release list after both releases publish, so the
# release workflow needs no cross-repository token: its only secrets are the signing key's, and
# nothing dispatches the website.
foreign_credentials="$(grep -En '\$\{\{ *secrets\.' "$WORKFLOW" | grep -Ev 'secrets\.ANDROID_KEY(STORE_BASE64|STORE_PASSWORD|_ALIAS|_PASSWORD) \}\}' || true)"
website_dispatch="$(grep -En 'panel-assistant/panel-assistant\.io' "$WORKFLOW" || true)"
if [ -z "$foreign_credentials" ] && [ -z "$website_dispatch" ]; then
  pass "the release workflow uses only signing secrets and dispatches no website build"
else
  printf '%s\n' "$foreign_credentials" "$website_dispatch" >&2
  fail_test "the release workflow uses only signing secrets and dispatches no website build"
fi

printf '1..%d\n' "$((passes + failures))"
if [ "$failures" -ne 0 ]; then
  printf '%d assertion(s) failed\n' "$failures" >&2
  exit 1
fi

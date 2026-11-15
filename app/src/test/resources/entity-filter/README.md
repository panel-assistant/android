The analyzer corpus is a byte-for-byte checked copy of `tests/fixtures/entity_filter_corpus.json` from `panel-assistant/ha-integration`, introduced there by `3766cb40` and checked against PA `23d67b14066d412db9eb95fa7c9d6e13fe594430`. It holds 103 calls captured from the Kotlin tests at `be372250c71b7024af6fcbd1cc0a8d5573ca0020` plus eight hand-reviewed cases. Panel Assistant owns the language-neutral fixture; update that source first.

From the app repository, check for drift against a fetched Panel Assistant checkout:

```sh
python3 tools/check_entity_filter_corpus.py /path/to/ha-integration --ref main
```

After reviewing an upstream change, copy that file here unchanged and run `./gradlew :app:testDebugUnitTest --tests '*EntityFilterCorpusTest'`. Standalone app builds use the checked copy and need no second checkout or network. The drift check is an explicit cross-repository check, run when updating the corpus; it does not fetch upstream during a Gradle build.

`EntityFilterCorpusTest` pins raw and catalogue-filtered scan IDs, registry-known literals, bounded-selector IDs, derived static IDs, canonical targets, unresolved sources, policy version, and findings (type, view, presentation code and candidate count). `selector_matches` records pre-budget expansion for the server analyzer; the panel's public result exposes only the post-budget selectors. Core target expansion and the server's different selector budget remain tested by Panel Assistant. Existing handwritten Kotlin tests retain their distinct behavior checks.

#!/usr/bin/env python3
"""Choose the bundled browser engine's own tests for a short run of .github/scripts/check-gecko.sh.

Prints the test classes to run, one a line: everything in geckoTest, and each shared test whose file names an engine, the
dashboard surface or the code choosing between engines. Tests that reach that code only through something else, such as a
status page, wait for the whole suite.

Writes to the given file the shared test sources left out of the compile (app/build.gradle.kts, hapaneld.skipTestSources):
all but the chosen tests, the helpers, and any test file declaring something one of those names. Compiling all 1,240 files
took a quarter of the job's ten minutes, to run 119 of them.
"""
from collections import defaultdict
from pathlib import Path
import re
import sys

SHARED, ENGINE = Path("app/src/test/kotlin"), Path("app/src/geckoTest/kotlin")
NAMES_ENGINE = re.compile(r"Gecko|DashboardEngine|DashboardSurface|DashboardRendererRig|DashboardActivity|DashboardWebView"
                          r"|DashboardEntityGate|WebViewFeature|WebViewUpdate|\bPanelInfo\b")
TEST_CLASS = re.compile(r"^(?:(?:internal|open|private) )*class ([A-Z]\w*)", re.M)
DECLARED = re.compile(r"^(?:(?!private)[a-z]+ )*(?:class|interface|object|fun|val|var|typealias) (?:<[^>]*> )?(?:[\w.<>?*, ]+\.)?(\w+)", re.M)


def main(skipped):
    text = {path: path.read_text() for root in (SHARED, ENGINE) for path in sorted(root.rglob("*.kt"))}
    package = {path: re.search(r"^package (\S+)", content, re.M) for path, content in text.items()}
    package = {path: found[1] if found else "" for path, found in package.items()}
    is_test = {path for path in text if path.name.endswith("Test.kt")}
    chosen = [path for path in text if path in is_test and (path.is_relative_to(ENGINE) or NAMES_ENGINE.search(text[path]))]
    for root in (SHARED, ENGINE):
        if not any(path.is_relative_to(root) for path in chosen):
            sys.exit(f"no engine test found in {root}")  # a moved folder or a pattern that matches nothing is no short run

    declares = defaultdict(set)
    for path in is_test:
        for name in DECLARED.findall(text[path]):
            declares[name].add(path)
    needed = list(chosen) + [path for path in text if path not in is_test]
    kept = set(needed)
    for path in needed:  # grows while it is read
        for name in set(re.findall(r"\w+", text[path])) & declares.keys():
            for other in sorted(declares[name] - kept):
                if package[other] == package[path] or f"{package[other]}." in text[path]:  # imported or by its full name
                    kept.add(other)
                    needed.append(other)
    Path(skipped).parent.mkdir(parents=True, exist_ok=True)
    Path(skipped).write_text("".join(f"{path.relative_to(SHARED).as_posix()}\n" for path in text if path not in kept))
    for path in chosen:
        for name in TEST_CLASS.findall(text[path]):
            print(f"{package[path]}.{name}")


if __name__ == "__main__":
    main(*sys.argv[1:])

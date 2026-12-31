"""Reject new JVM test sleeps and slow classes in Gradle reports."""

import argparse
import math
import re
import subprocess
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

MAX_CLASS_SECONDS = 75
_TESTS = tuple(
    f":(glob)**/src/{group}/**/*.{ext}"
    for group in ("test", "geckoTest") for ext in ("kt", "java")
)
_NON_CODE = re.compile(
    r'`[^`\r\n]*`|//[^\n]*|/\*.*?\*/|""".*?"""+|"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'',
    re.DOTALL,
)
_UNITS = {"NANOSECONDS", "MICROSECONDS", "MILLISECONDS", "SECONDS", "MINUTES", "HOURS", "DAYS"}
_IMPORT = re.compile(
    r"\bimport\s+(?:static\s+)?(java\.util\.concurrent\.TimeUnit|java\.lang\.Thread|android\.os\.SystemClock)"
    r"\.(\w+|\*)"
)


def _sleep_pattern(code):
    receivers = ["Thread", "SystemClock", r"TimeUnit(?:\s*\.\s*\w+)?"]
    direct = False
    for owner, member in _IMPORT.findall(code):
        if owner.endswith(".TimeUnit"):
            if member == "*":
                receivers.extend(_UNITS)
            elif member in _UNITS:
                receivers.append(member)
        elif member in ("sleep", "*"):
            direct = True
    qualified = r"\b(?:" + "|".join(receivers) + r")\s*\.\s*sleep\s*\("
    return re.compile(qualified + (r"|(?<![\w.])sleep\s*\(" if direct else ""))


def _sleeps(source):
    # Preserve line numbers and token boundaries across comments and literals.
    code = _NON_CODE.sub(lambda m: " " + "\n" * m[0].count("\n"), source)
    for match in _sleep_pattern(code).finditer(code):
        depth = 1
        for end in range(match.end(), len(code)):
            depth += (code[end] == "(") - (code[end] == ")")
            if depth == 0:
                call = re.sub(r"\s+", "", code[match.start():end + 1])
                yield call, code.count("\n", 0, match.start()) + 1
                break


def _git(*args):
    return subprocess.check_output(["git", *args], text=True)


def new_sleeps(base: str):
    """Compare calls per file, following Git renames across test modules."""
    changes = _git("diff", "-M", "--name-status", "-z", "--diff-filter=AMR", base, "--", *_TESTS)
    changes = iter(changes.split("\0"))
    files = {}
    for status in changes:
        if not status:
            break
        old = next(changes)
        path = next(changes) if status.startswith("R") else old
        files[path] = None if status == "A" else old
    for path in _git("ls-files", "-z", "--others", "--exclude-standard", "--", *_TESTS).split("\0"):
        if path:
            files[path] = None

    for path, old in files.items():
        before = _git("show", f"{base}:{old}") if old else ""
        remaining = Counter(call for call, _ in _sleeps(before))
        for call, line in _sleeps(Path(path).read_text(encoding="utf-8")):
            if remaining[call]:
                remaining[call] -= 1
            else:
                yield f"{path}:{line}: new {call} — wait for an event or condition instead"


def slow_classes(results: Path):
    """Use Gradle's elapsed time for the class, not the sum of its test cases."""
    reports = sorted(results.glob("*/TEST-*.xml"))
    if not any(r.parent.name in ("testDebugUnitTest", "testReleaseUnitTest") for r in reports):
        yield f"No Gradle unit test reports in {results}"
    for report in reports:
        try:
            suite = ET.parse(report).getroot()
            name = suite.get("name", "").strip()
            if suite.tag != "testsuite" or not name:
                raise ValueError("expected a named testsuite")
            seconds = float(suite.attrib["time"])
            if not math.isfinite(seconds) or seconds < 0:
                raise ValueError("invalid class duration")
        except (OSError, ET.ParseError, LookupError, ValueError) as exc:
            yield f"Invalid Gradle test report {report}: {exc}"
            continue
        if seconds > MAX_CLASS_SECONDS:
            yield f"{name} took {seconds}s (limit {MAX_CLASS_SECONDS}s)"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--base", help="Git revision before the change")
    mode.add_argument("--reports", type=Path, help="Gradle test-results directory for this shard")
    args = parser.parse_args()
    if args.base is not None:
        errors = list(new_sleeps(args.base))
    else:
        errors = list(slow_classes(args.reports))
    if errors:
        raise SystemExit("\n".join(errors))

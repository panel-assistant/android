#!/usr/bin/env python3
"""Fail if the checked-in analyzer corpus differs from Panel Assistant's copy.

Pass a Panel Assistant checkout and an optional immutable ref (default: main).
No network is used; fetch that repository before checking for upstream updates.
"""

import argparse
from pathlib import Path
import subprocess


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("panel_assistant", type=Path)
    parser.add_argument("--ref", default="main")
    args = parser.parse_args()
    upstream = subprocess.run(
        ["git", "-C", str(args.panel_assistant), "show",
         f"{args.ref}:tests/fixtures/entity_filter_corpus.json"],
        check=True, capture_output=True,
    ).stdout
    local = (Path(__file__).resolve().parents[1] /
             "app/src/test/resources/entity-filter/entity_filter_corpus.json").read_bytes()
    if local != upstream:
        raise SystemExit("Analyzer corpus drift: review and copy Panel Assistant's fixture, then run EntityFilterCorpusTest")
    print("PASS: analyzer corpus matches Panel Assistant byte for byte")


if __name__ == "__main__":
    main()

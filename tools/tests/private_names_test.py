"""Tracked files carry no private review, research or infrastructure names.

Tests are named for what they check. Labels from a private review list or a private research
workspace mean nothing to a reader of the public repository, so they never appear in a tracked
file. The patterns are assembled from pieces so this file does not match itself.
"""

import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LAB = "l" + "ab"
PATTERN = re.compile(
    "|".join([
        "H" + r"CR-\d",
        "h" + r"cr\d",
        "firmware" + r"[- ]?" + LAB,
        LAB + r"[- ]?specs?\b",
        LAB + r"specs?\d",
        LAB + r"1\d",
        r"\b" + "DA" + r"SH-\d",
        "gitea" + "-runner",
        r"\bspe" + r"cs?/\d",
        r"\bspe" + r"c #\d",
        r"\bspe" + r"cs? \d",
    ]),
    re.IGNORECASE,
)


def tracked_names():
    names = subprocess.run(["git", "-C", str(ROOT), "ls-files", "-z"], capture_output=True, check=True)
    return [name for name in names.stdout.decode().split("\0") if name]


def tracked_text_files():
    for name in tracked_names():
        path = ROOT / name
        if not path.is_file() or path.is_symlink():
            continue
        try:
            yield name, path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue


class PrivateNamesTest(unittest.TestCase):
    def test_pattern_matches_each_form(self):
        for sample in ["H" + "CR-12: x", "test_" + "h" + "cr10_y", "Firmware" + "Lab" + "Test",
                       "firmware" + "-" + LAB + " spec", LAB + "-specs-11", "Lab" + "Specs11To13",
                       "Match" + "Lab" + "12", "DA" + "SH-01: x", "gitea" + "-runner exec", "(`spe" + "cs/26`)", "spe" + "c #6", "Spe" + "c 13: x", "from spe" + "cs 9, 11"]:
            self.assertRegex(sample, PATTERN)
        for sample in ["hcrypt", "label specs", "LabelSpec", "Lab Test", "dashboard-1", "gitea", "specs/", "spec sheet"]:
            self.assertNotRegex(sample, PATTERN)

    def test_no_tracked_path_or_file_carries_a_private_name(self):
        hits = [name for name in tracked_names() if PATTERN.search(name)]
        hits += [f"{name}:{n}: {line.strip()[:120]}"
                 for name, text in tracked_text_files()
                 for n, line in enumerate(text.splitlines(), 1) if PATTERN.search(line)]
        self.assertEqual([], hits, "rename these to what they check:\n" + "\n".join(hits))


if __name__ == "__main__":
    unittest.main()

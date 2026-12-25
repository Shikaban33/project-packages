"""parse() against real release names collected from the providers: the SAME fixture the Kotlin tests read
(``release-picker/src/test/resources/release/names.tsv``; its header explains the columns), never a copy,
so both languages are held to the same expectations. Port of ReleaseNamesTableTest.kt.

Rows whose ``bug`` column is "-" must parse exactly as written. Rows tagged ``B<n>`` hold the values the
parser SHOULD give but doesn't yet; they are printed, not failed.
"""

import re
import unittest
from pathlib import Path

from release_picker import parse

NAMES_TSV = Path(__file__).resolve().parents[2] / "src" / "test" / "resources" / "release" / "names.tsv"

RUSSIAN_SOURCES = {
    "kinozal",
    "rutor",
    "rutracker",
    "nnmclub",
    "lostfilm",
    "bitru",
    "megapeer",
    "korsars",
    "ultradox",
}


class Row:
    def __init__(self, line: int, cells: list) -> None:
        self.line = line
        self.cells = cells

    @property
    def source(self) -> str:
        return self.cells[0]

    @property
    def name(self) -> str:
        return self.cells[1]

    @property
    def bug(self) -> str:
        return self.cells[10]


def rows(test: unittest.TestCase) -> list:
    test.assertTrue(NAMES_TSV.is_file(), f"{NAMES_TSV} is missing")
    # Kotlin's readLines(): \n, \r\n or \r end a line
    lines = re.split(r"\r\n|\r|\n", NAMES_TSV.read_text(encoding="utf-8"))
    out = []
    header_seen = False
    for index, line in enumerate(lines):
        if line.strip() == "" or line.startswith("#"):
            continue
        if not header_seen:
            header_seen = True
            continue
        cells = line.split("\t")
        test.assertEqual(11, len(cells), f"names.tsv line {index + 1}: 11 columns expected")
        out.append(Row(index + 1, cells))
    return out


def numbers(values) -> str:
    values = list(values)
    if not values:
        return "-"
    if len(values) > 2 and values == list(range(values[0], values[-1] + 1)):
        return f"{values[0]}-{values[-1]}"
    return ",".join(str(v) for v in values)


def mismatches(row: Row) -> list:
    """Column name → expected / actual for every checked column that differs."""
    info = parse(row.name)
    actual = [
        ("season", "-" if info.season is None else str(info.season)),
        ("episodes", numbers(info.episodes)),
        ("seasons", numbers(info.seasons)),
        ("pack", "pack" if info.is_pack else "-"),
        ("resolution", info.resolution.name),
        ("russian", "ru" if info.russian_audio else "-"),
        ("voiceover", info.voiceover.name),
        ("cam", "cam" if info.is_cam else "-"),
    ]
    out = []
    for i, (column, value) in enumerate(actual):
        expected = row.cells[i + 2]
        if expected != "*" and expected != value:
            out.append(f"{column}: expected {expected}, got {value}")
    return out


class ReleaseNamesTableTest(unittest.TestCase):
    def test_table_is_big_enough_and_mostly_russian_trackers(self):
        table = rows(self)
        self.assertGreaterEqual(len(table), 200, f"only {len(table)} names")
        self.assertGreaterEqual(sum(1 for r in table if r.source in RUSSIAN_SOURCES), 70)
        self.assertEqual(len(table), len({r.name for r in table}), "duplicate names in names.tsv")

    def test_real_names_parse_as_expected(self):
        failures = []
        for row in rows(self):
            if row.bug != "-":
                continue
            wrong = mismatches(row)
            if wrong:
                failures.append(f"line {row.line} [{row.source}] {row.name}\n      " + "; ".join(wrong))
        self.assertEqual([], failures, f"{len(failures)} names parsed wrong:\n" + "\n".join(failures))

    def test_known_defect_rows_are_reported(self):
        """Never fails on a known defect; prints where each one stands."""
        tagged = [r for r in rows(self) if r.bug != "-"]
        self.assertTrue(all(re.fullmatch(r"B[0-9]+", r.bug) for r in tagged))
        fixed = [r for r in tagged if not mismatches(r)]
        still_open = [r for r in tagged if r not in fixed]
        print(f"names.tsv known-defect rows: {len(still_open)} still wrong, {len(fixed)} now right")
        groups: dict = {}
        for r in still_open:
            groups.setdefault(r.bug, []).append(r)
        for bug in sorted(groups, key=lambda b: int(b[1:])):
            first = groups[bug][0]
            print(f"  {bug}: {len(groups[bug])} row(s), e.g. line {first.line}: " + "; ".join(mismatches(first)))
        for r in fixed:
            print(f'  line {r.line} ({r.bug}) now parses right: set its bug column to "-"')


if __name__ == "__main__":
    unittest.main()

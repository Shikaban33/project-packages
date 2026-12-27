"""AnimeReleaseParser, release_group, variant_key and variant_label against real anime release names: the SAME
fixture the Kotlin tests read (``release-picker/src/test/resources/release/anime.tsv``; its header explains
the columns), never a copy. Port of AnimeNamesTableTest.kt.

Guards: "Gintama - 3-nen Z-gumi Ginpachi-sensei - 11" read as episode 3 (the dash rule took "- 3-nen");
"Spy x Family Season 3 - 12 [1080p]" read as seasons 3..12; Vol.1/2/3, BOX12/13, BD vs WEB and extras
(NCOP, Fanart Corner) merged into one card; names with no group merged at all.
"""

import re
import unittest
from pathlib import Path

from release_picker import AnimeReleaseParser, release_group, variant_key, variant_label

ANIME_TSV = Path(__file__).resolve().parents[2] / "src" / "test" / "resources" / "release" / "anime.tsv"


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
    def variant(self) -> str:
        return self.cells[8]

    @property
    def bug(self) -> str:
        return self.cells[11]


def rows(test: unittest.TestCase) -> list:
    test.assertTrue(ANIME_TSV.is_file(), f"{ANIME_TSV} is missing")
    # Kotlin's readLines(): \n, \r\n or \r end a line
    lines = re.split(r"\r\n|\r|\n", ANIME_TSV.read_text(encoding="utf-8"))
    out = []
    header_seen = False
    for index, line in enumerate(lines):
        if line.strip() == "" or line.startswith("#"):
            continue
        if not header_seen:
            header_seen = True
            continue
        cells = line.split("\t")
        test.assertEqual(12, len(cells), f"anime.tsv line {index + 1}: 12 columns expected")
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
    info = AnimeReleaseParser.parse(row.name)
    group = release_group(row.name)
    actual = [
        ("group", group.name if group else "-"),
        ("season", "-" if info.season is None else str(info.season)),
        ("episodes", numbers(info.episodes)),
        ("seasons", numbers(info.seasons)),
        ("pack", "pack" if info.is_pack else "-"),
        ("resolution", info.resolution.name),
    ]
    out = []
    for i, (column, value) in enumerate(actual):
        expected = row.cells[i + 2]
        if expected != "*" and expected != value:
            out.append(f"{column}: expected {expected}, got {value}")
    label = variant_label(row.name) or "-"
    if row.cells[9] != "*" and row.cells[9] != label:
        out.append(f"label: expected {row.cells[9]}, got {label}")
    key = variant_key(row.name, AnimeReleaseParser)
    if row.cells[10] != "*" and row.cells[10] != key:
        out.append(f"key: expected {row.cells[10]}, got {key}")
    return out


class AnimeNamesTableTest(unittest.TestCase):
    def test_table_is_big_enough_and_has_no_duplicates(self):
        table = rows(self)
        self.assertGreaterEqual(len(table), 60, f"only {len(table)} names")
        self.assertEqual(len(table), len({r.name for r in table}), "duplicate names in anime.tsv")
        self.assertTrue(all(r.bug == "-" or re.fullmatch(r"B[0-9]+", r.bug) for r in table))

    def test_real_names_read_as_expected(self):
        failures = []
        for row in rows(self):
            wrong = mismatches(row)
            if not wrong:
                continue
            text = f"line {row.line} [{row.source}] {row.name}\n      " + "; ".join(wrong)
            if row.bug == "-":
                failures.append(text)
            else:
                print(f"known defect {row.bug}: {text}")
        self.assertEqual([], failures, f"{len(failures)} names read wrong:\n" + "\n".join(failures))

    def test_variants_merge_only_as_labelled(self):
        """Same letter in a block = one release in several qualities (equal keys); different letters never merge."""
        blocks: dict = {}
        for row in rows(self):
            if row.variant != "*" and row.bug == "-":
                blocks.setdefault(row.source, []).append(row)
        failures = []
        for source, block in blocks.items():
            keys: dict = {}
            for row in block:
                keys.setdefault(row.variant, []).append(variant_key(row.name, AnimeReleaseParser))
            for variant, found in keys.items():
                if len(set(found)) > 1:
                    failures.append(f"[{source}] {variant} split: {set(found)}")
            by_key: dict = {}
            for variant, found in keys.items():
                by_key.setdefault(found[0], []).append(variant)
            for key, variants in by_key.items():
                if len(variants) > 1:
                    failures.append(f"[{source}] {variants} merged into {key}")
        self.assertEqual([], failures, "\n".join(failures))


if __name__ == "__main__":
    unittest.main()

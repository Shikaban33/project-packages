"""group_releases / merge_variants: the order the user sees (seeders, then leechers, then input order; groups by
their best card, not the sum; the no-group bucket always last), nothing dropped, the same torrent once, and
group aliases. The naming rules themselves are in anime.tsv (test_anime_table.py).
Port of ReleaseGroupsTest.kt: the same inputs and expected values.
"""

import dataclasses
import unittest

from release_picker import (
    AnimeReleaseParser,
    ReleaseCandidate,
    ReleaseGroup,
    group_releases,
    merge_variants,
    release_group,
    release_title,
    variant_label,
)


@dataclasses.dataclass(frozen=True)
class Item:
    """An app's own search result: read through its name / seeders / leechers attributes."""

    name: str
    seeders: int
    leechers: int = 0
    hash: str = ""


def item(name: str, seeders: int, leechers: int = 0) -> Item:
    return Item(name, seeders, leechers, name)


def grouped(items, aliases=None):
    return group_releases(items, AnimeReleaseParser, aliases, key=lambda i: i.hash)


SP21_1080 = item("[SubsPlease] Dandadan - 21 (1080p) [5A757FA8].mkv", 290, 3)
SP21_720 = item("[SubsPlease] Dandadan - 21 (720p) [FAF7CD93].mkv", 300, 3)
SP21_480 = item("[SubsPlease] Dandadan - 21 (480p) [677D8079].mkv", 200)
SP22 = item("[SubsPlease] Dandadan - 22 (1080p) [8242DEEF].mkv", 300, 9)
TH_CR = item("[ToonsHub] Solo Leveling S02E13 1080p CR WEB-DL AAC2.0 H.264 (Ore dake Level Up na Ken, Multi-Subs)", 50)
TH_AMZN = item(
    "[ToonsHub] Solo Leveling S02E13 1080p AMZN WEB-DL DDP2.0 H.264 (Ore dake Level Up na Ken, Dual-Audio, Multi-Subs)",
    400,
)
NO_GROUP = item("One Piece - 1156 [English Dub][1080p]", 1000)


class ReleaseGroupsTest(unittest.TestCase):
    def test_groups_by_best_card_then_cards_then_variants_no_group_last(self):
        groups = grouped([SP21_1080, NO_GROUP, TH_CR, SP21_480, SP22, TH_AMZN, SP21_720])
        # ToonsHub's best card (400) beats SubsPlease's (300) though SubsPlease has more seeders in all
        self.assertEqual(
            [ReleaseGroup("ToonsHub", "toonshub"), ReleaseGroup("SubsPlease", "subsplease"), None],
            [g.group for g in groups],
        )
        (toons_hub,) = groups[0].variants
        self.assertEqual((TH_AMZN, TH_CR), toons_hub.members)
        self.assertEqual(("1080p · AMZN · AVC · DUAL", "1080p · CR · AVC"), toons_hub.labels)
        subs_please = groups[1]
        self.assertEqual(4, subs_please.size)
        # ep 22 and ep 21's 720p both have 300 seeders: more leechers first
        self.assertEqual([(SP22,), (SP21_720, SP21_1080, SP21_480)], [v.members for v in subs_please.variants])
        self.assertEqual(("720p", "1080p", "480p"), subs_please.variants[1].labels)
        self.assertEqual(SP22, subs_please.best)
        self.assertIsNone(groups[2].group)
        (other,) = groups[2].variants
        self.assertEqual((NO_GROUP,), other.members)

    def test_nothing_dropped_same_torrent_once_no_group_never_merged(self):
        again = dataclasses.replace(SP21_720, seeders=5)  # the same torrent (hash) listed twice by the provider
        no_group_twin = dataclasses.replace(NO_GROUP, hash="other", seeders=3)
        negative = item("[SubsPlease] Dandadan - 23 (1080p) [C4B0E4C5].mkv", -4, 2)
        zero = item("[SubsPlease] Dandadan - 24 (1080p) [AD3DEA4E].mkv", 0, 1)
        items = [SP21_1080, SP21_720, again, NO_GROUP, no_group_twin, zero, negative]
        groups = grouped(items)
        listed = [m for g in groups for v in g.variants for m in v.members]
        self.assertEqual([i for i in items if i is not again], sorted(listed, key=items.index))
        # a negative count is 0: then leechers decide
        self.assertEqual([SP21_720, negative, zero], [v.best for v in groups[0].variants])
        # names with no group are never merged, not even with the same name
        self.assertEqual([(NO_GROUP,), (no_group_twin,)], [v.members for v in groups[-1].variants])
        flat = merge_variants(items, AnimeReleaseParser, key=lambda i: i.hash)
        self.assertEqual([NO_GROUP, SP21_720, no_group_twin, negative, zero], [v.best for v in flat])

    def test_aliases_merge_groups_and_candidates_work(self):
        ember = "[EMBER] Dandadan S02E10 [1080p] [Dual Audio HEVC WEBRip DDP] (Dan Da Dan Season 2)"
        encodes = "[EmberEncodes] Dandadan S02E10 [720p] [Dual Audio HEVC WEBRip DDP] (Dan Da Dan Season 2)"
        candidates = [
            ReleaseCandidate(item=1, name=encodes, key="a", seeders=80),
            ReleaseCandidate(item=2, name=ember, key="b", seeders=20),
            ReleaseCandidate(item=3, name=ember, key="b", seeders=20),
        ]
        self.assertEqual(2, len(group_releases(candidates, AnimeReleaseParser)))
        merged = group_releases(candidates, AnimeReleaseParser, aliases={"emberencodes": "ember"})
        (only,) = merged
        self.assertEqual(ReleaseGroup("EmberEncodes", "ember"), only.group)
        (card,) = only.variants
        self.assertEqual([1, 2], [c.item for c in card.members])
        flat = merge_variants(candidates, AnimeReleaseParser, {"emberencodes": "ember"})
        self.assertEqual([[1, 2]], [[c.item for c in v.members] for v in flat])

    def test_broken_names_are_listed_not_thrown(self):
        """Broken or hostile names (provider data): no exception, no group, each still listed as its own card."""
        names = ["", " ", "[", "[]", "()", "-", "【】", "[1080p]", "(" * 600, "x " + "((a)" * 140]
        names += ["x " + "(a) " * 150, "x-" * 300, "x " + "[a]" * 190 + " - " + "1-" * 100]
        for n in names:
            self.assertIsNone(release_group(n), n[:20])
            release_title(n)
            variant_label(n)
        items = [Item(n, i, 0, f"h{i}") for i, n in enumerate(names)]
        (only,) = grouped(items)
        self.assertIsNone(only.group)
        self.assertEqual(items[::-1], [v.members[0] for v in only.variants])


if __name__ == "__main__":
    unittest.main()

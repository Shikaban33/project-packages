"""The live probe's pure rules (probe.py): probe_score, probe_bytes, pick_probed, probe_clear.
Port of ProbeTest.kt: the same inputs and expected values.
"""

import unittest

from release_picker import pick_probed, probe_bytes, probe_clear, probe_score

MB = 1 << 20
DEAD = 0


def live(b: int) -> int:
    """A live candidate that received [b] bytes."""
    return probe_score(peers=4, bytes=b, has_metadata=True)


class ProbeTest(unittest.TestCase):
    def test_score_is_zero_for_a_dead_one_else_one_plus_bytes(self):
        self.assertEqual(0, probe_score(peers=5, bytes=9 * MB, has_metadata=False))
        self.assertEqual(0, probe_score(peers=0, bytes=9 * MB, has_metadata=True))
        self.assertEqual(0, probe_score(peers=-1, bytes=9 * MB, has_metadata=True))
        self.assertEqual(1, probe_score(peers=1, bytes=0, has_metadata=True))
        self.assertEqual(1, probe_score(peers=1, bytes=-50, has_metadata=True), "negative bytes count as none")
        self.assertEqual(1 + 3 * MB, probe_score(peers=2, bytes=3 * MB, has_metadata=True))
        self.assertEqual(3 * MB, probe_bytes(live(3 * MB)))
        self.assertEqual(0, probe_bytes(DEAD))
        self.assertEqual(0, probe_bytes(live(0)))

    def test_the_first_live_one_keeps_its_place(self):
        self.assertEqual(0, pick_probed([live(2 * MB), live(5 * MB), live(4 * MB)]))
        self.assertEqual(0, pick_probed([live(0), live(0)]))
        self.assertEqual(0, pick_probed([live(MB)]))
        self.assertEqual(0, pick_probed([live(MB), DEAD, DEAD]))

    def test_dead_ones_lose_to_the_earliest_live_one(self):
        self.assertEqual(1, pick_probed([DEAD, live(0), live(100)]))
        self.assertEqual(2, pick_probed([DEAD, DEAD, live(0)]))
        self.assertEqual(
            1,
            pick_probed([DEAD, live(2 * MB), live(5 * MB)]),
            "a later one still needs 3× the earliest live one",
        )
        self.assertEqual(2, pick_probed([DEAD, live(2 * MB), live(6 * MB)]))

    def test_a_later_one_wins_only_with_three_times_the_bytes_and_a_megabyte(self):
        self.assertEqual(1, pick_probed([live(MB), live(3 * MB)]))
        self.assertEqual(0, pick_probed([live(10 * MB), live(29 * MB)]), "2.9× is not enough")
        self.assertEqual(0, pick_probed([live(MB), live(3 * MB - 1)]))
        self.assertEqual(0, pick_probed([live(100_000), live(900_000)]), "9× but under 1 MB")
        self.assertEqual(0, pick_probed([live(0), live(MB - 1)]))
        self.assertEqual(1, pick_probed([live(0), live(MB)]), "exactly 1 MB against nothing")
        # the bar rises with each switch
        self.assertEqual(1, pick_probed([live(MB), live(3 * MB), live(8 * MB)]))
        self.assertEqual(2, pick_probed([live(MB), live(3 * MB), live(9 * MB)]))

    def test_all_dead_keeps_the_first(self):
        self.assertEqual(0, pick_probed([DEAD, DEAD, DEAD]))
        self.assertEqual(0, pick_probed([]))

    def test_the_probe_can_stop_once_its_pick_is_clear(self):
        self.assertFalse(probe_clear([]))
        self.assertFalse(probe_clear([DEAD, DEAD]))
        self.assertTrue(probe_clear([live(4 * MB)]))
        self.assertFalse(probe_clear([live(4 * MB - 1), DEAD]), "under 4 MB")
        self.assertTrue(probe_clear([live(6 * MB), live(2 * MB)]))
        self.assertFalse(probe_clear([live(6 * MB), live(2 * MB + 1)]), "another has more than a third")
        self.assertTrue(probe_clear([DEAD, live(4 * MB), live(MB)]), "a later winner")
        self.assertTrue(probe_clear([live(MB), live(4 * MB)]))
        # the first keeps its place (2× only) but isn't 3× ahead of the other: keep probing
        self.assertFalse(probe_clear([live(4 * MB), live(8 * MB)]))


if __name__ == "__main__":
    unittest.main()

"""Where Python ``re`` and Kotlin strings differ from java.util.regex and Kotlin (release_picker._jvm), the
port must still behave like the Kotlin library. Each case here would go the other way with plain Python
semantics. (No Kotlin counterpart: these guard the port itself.)
"""

import re
import sys
import unicodedata
import unittest

from release_picker import Resolution, Voiceover, parse, suspicious_name
from release_picker._jvm import (
    LETTER,
    LETTER_OR_NUMBER,
    is_blank,
    is_letter_or_digit,
    jregex,
    take,
    translate,
    trim,
    utf16_len,
)


class UnicodeClassesTest(unittest.TestCase):
    def test_letter_and_letter_or_number_classes_are_exactly_java_p_l_and_p_n(self):
        letter = re.compile(LETTER)
        letter_or_number = re.compile(LETTER_OR_NUMBER)
        wrong = []
        for o in range(0x20000):
            c = chr(o)
            category = unicodedata.category(c)
            if bool(letter.fullmatch(c)) != category.startswith("L"):
                wrong.append(("L", hex(o), category))
            if bool(letter_or_number.fullmatch(c)) != (category[0] in "LN"):
                wrong.append(("LN", hex(o), category))
        self.assertEqual([], wrong[:20])

    def test_a_number_ends_a_word_but_is_not_a_letter(self):
        # "гаврилов\p{L}*" then "not a letter or number": "²" is a number (No), so Java finds no word here
        self.assertEqual(Voiceover.UNKNOWN, parse("Movie (2020) | Гаврилова²").voiceover)
        self.assertEqual(Voiceover.AVO, parse("Movie (2020) | Гаврилова").voiceover)


class JavaRegexTest(unittest.TestCase):
    def test_digits_are_ascii(self):
        # Java \d is [0-9]: Arabic-Indic digits are no frame size
        self.assertEqual(Resolution.UNKNOWN, parse("Movie ١٩٢٠x١٠٨٠").resolution)
        self.assertEqual(Resolution.FHD, parse("Movie 1920x1080").resolution)

    def test_spaces_are_ascii(self):
        # Java \s is [ \t\n\x0B\f\r]: a thin space doesn't join "1920 x 1080"
        self.assertEqual(Resolution.UNKNOWN, parse("Movie 1920\u2009x\u20091080").resolution)
        self.assertEqual(Resolution.FHD, parse("Movie 1920 x 1080").resolution)

    def test_dot_stops_at_every_java_line_terminator(self):
        for terminator in ("\n", "\r", "\x85", "\u2028", "\u2029"):
            self.assertFalse(suspicious_name(f"readme{terminator}pass"), repr(terminator))
        self.assertTrue(suspicious_name("readme pass"))

    def test_dollar_matches_before_a_final_line_terminator(self):
        # FILE_EXT_TS ends in $: ".mkv.ts" before a final "\r\n" is still a file extension, not a telesync
        for end in ("", "\n", "\r\n", "\r", "\x85", "\u2028", "\u2029"):
            self.assertFalse(parse(f"Movie.480p.BDRip.mkv.ts{end}").is_cam, repr(end))
        dollar = jregex("a$")
        self.assertIsNotNone(dollar.search("a\r\n"))
        self.assertIsNone(dollar.search("a\n\n"))
        self.assertIsNone(dollar.search("a\r\n\n"))
        self.assertIsNone(jregex("\r$").search("x\r\n"), "not between \\r and \\n")

    def test_possessive_quantifiers(self):
        translated = translate(r"a*+b\s++c")
        if sys.version_info >= (3, 11):
            self.assertEqual(r"a*+b[ \t\n\x0b\f\r]++c", translated)
        else:
            self.assertEqual(r"a*b[ \t\n\x0b\f\r]+c", translated)
        self.assertEqual(r"hdr10\+", translate(r"hdr10\+"))

    def test_untranslated_java_syntax_is_refused(self):
        for pattern in (r"\bword\b", r"\w+", r"[a[b]]", r"[a&&b]", r"\p{Lu}"):
            with self.assertRaises(ValueError, msg=pattern):
                translate(pattern)


class KotlinStringTest(unittest.TestCase):
    def test_take_counts_utf16_units(self):
        self.assertEqual("ab", take("abc", 2))
        self.assertEqual("a\U0001f600", take("a\U0001f600b", 3))
        self.assertEqual("a\ud83d", take("a\U0001f600b", 2), "a split pair keeps its high surrogate")
        self.assertEqual("", take("abc", 0))
        self.assertEqual(4, utf16_len("a\U0001f600b"))

    def test_trim_and_blank_use_kotlin_whitespace(self):
        self.assertEqual("1080p", trim("\u00a0\u2003 1080p\t\u2028"))
        self.assertEqual("\x85a\x85", trim("\x85a\x85"), "U+0085 is not Kotlin whitespace")
        self.assertTrue(is_blank(" \u00a0\u3000"))
        self.assertFalse(is_blank("\x85"))
        self.assertEqual(Resolution.FHD, Resolution.from_label("\u00a01080p\u00a0"))

    def test_letter_or_digit_is_per_utf16_char(self):
        self.assertTrue(is_letter_or_digit("я"))
        self.assertTrue(is_letter_or_digit("٣"))  # Nd
        self.assertFalse(is_letter_or_digit("²"))  # No
        self.assertFalse(is_letter_or_digit("\U0001d400"), "a supplementary letter is two surrogates in Kotlin")


if __name__ == "__main__":
    unittest.main()

"""Java regex and Kotlin string semantics, so this port reads names exactly as the Kotlin library does.

The Kotlin library's regexes run on java.util.regex. Their pattern text is kept here as written in Kotlin
and translated by :func:`jregex` where Java and Python ``re`` differ:

- ``\\d`` is ASCII ``[0-9]`` in Java (any Unicode decimal digit in Python).
- ``\\s`` is ``[ \\t\\n\\x0B\\f\\r]`` in Java (any Unicode space in Python).
- ``.`` excludes every Java line terminator (``\\n \\r \\u0085 \\u2028 \\u2029``), not only ``\\n``.
- ``$`` (no MULTILINE) matches at the end or before a final line terminator: ``\\r\\n``, or one of
  ``\\n \\r \\u0085 \\u2028 \\u2029`` (but not between ``\\r`` and ``\\n``). Python's ``$`` knows ``\\n`` only.
- ``\\p{L}`` (letters) and ``[\\p{L}\\p{N}]`` (letters and numbers) don't exist in Python ``re``:
  ``[^\\W_]`` is exactly letters and numbers (``[^\\p{L}\\p{N}]`` is ``[\\W_]``); letters are ``[^\\W\\d_]`` minus the non-decimal numbers
  (``²``, ``½``, ``Ⅻ``...).
- Possessive quantifiers (``*+``, ``++``) exist from Python 3.11 only. Every one in this library is
  followed by something its class can't match, so on 3.10 the greedy form matches the same text.
- ``IGNORE_CASE``: Kotlin adds ``UNICODE_CASE``; Python's ``re.IGNORECASE`` on ``str`` is Unicode-aware.

Anything else Java-specific (``\\b``, ``\\w``, nested or intersected classes...) raises at import, so a
pattern added later can't silently mean something else.

Kotlin strings are UTF-16: ``take(n)`` and ``length`` count UTF-16 units, and ``Char`` checks
(``isLetterOrDigit``, ``isDigit``) see surrogate halves, never a supplementary letter. ``trim()`` and
``isBlank()`` use Kotlin's ``isWhitespace`` (not Python's ``isspace``, which also counts ``\\u0085``).
"""

from __future__ import annotations

import re
import sys
import unicodedata

POSSESSIVE = sys.version_info >= (3, 11)


def _escape(o: int) -> str:
    return f"\\U{o:08x}" if o > 0xFFFF else f"\\u{o:04x}"


def _class_of(code_points: list[int]) -> str:
    """A regex character class of the sorted [code_points], as ranges."""
    parts: list[str] = []
    i = 0
    while i < len(code_points):
        start = end = code_points[i]
        while i + 1 < len(code_points) and code_points[i + 1] == end + 1:
            i += 1
            end = code_points[i]
        parts.append(_escape(start) if start == end else f"{_escape(start)}-{_escape(end)}")
        i += 1
    return "[" + "".join(parts) + "]"


# Characters Python's \w counts as alphanumeric that are neither letters nor decimal digits: the other
# numbers (No, Nl). Planes 2 and up hold none (their ideographs are letters), so planes 0-1 are enough.
_NUMBERS_NOT_LETTERS = _class_of(
    [o for o in range(0x20000) if (c := chr(o)).isnumeric() and not c.isdecimal() and not c.isalpha()],
)

#: Java ``\p{L}``: a Unicode letter.
LETTER = "(?:(?!" + _NUMBERS_NOT_LETTERS + r")[^\W\d_])"
#: Java ``[\p{L}\p{N}]``: a Unicode letter or number.
LETTER_OR_NUMBER = r"[^\W_]"
#: Java ``[^\p{L}\p{N}]``: anything but a Unicode letter or number.
NOT_LETTER_OR_NUMBER = r"[\W_]"

_SPACE = r" \t\n\x0b\f\r"
_DOT = r"[^\n\r\x85\u2028\u2029]"
_DOLLAR = r"(?=(?:\r\n|(?<!\r)\n|[\r\x85\u2028\u2029])?\Z)"

_P_LN = r"[\p{L}\p{N}]"
_NOT_P_LN = r"[^\p{L}\p{N}]"
_P_L_CLASS = r"[\p{L}]"
_P_L = r"\p{L}"


def translate(pattern: str) -> str:
    """[pattern] in java.util.regex syntax → the Python ``re`` pattern that matches the same text."""
    out: list[str] = []
    i = 0
    n = len(pattern)
    in_class = False
    while i < n:
        c = pattern[i]
        if c == "\\":
            if i + 1 >= n:
                raise ValueError(f"trailing backslash in {pattern!r}")
            e = pattern[i + 1]
            if not in_class and pattern.startswith(_P_L, i):
                out.append(LETTER)
                i += len(_P_L)
                continue
            if e == "d":
                out.append("0-9" if in_class else "[0-9]")
            elif e == "s":
                out.append(_SPACE if in_class else "[" + _SPACE + "]")
            elif e in "tnrfu" or not e.isalnum():
                out.append(c + e)
            else:
                raise ValueError(f"escape \\{e} is not translated (in {pattern!r})")
            i += 2
            continue
        if in_class:
            if c == "[" or pattern.startswith("&&", i):
                raise ValueError(f"nested or intersected class in {pattern!r}")
            if c == "]":
                in_class = False
            out.append(c)
            i += 1
            continue
        if pattern.startswith(_P_LN, i):
            out.append(LETTER_OR_NUMBER)
            i += len(_P_LN)
            continue
        if pattern.startswith(_NOT_P_LN, i):
            out.append(NOT_LETTER_OR_NUMBER)
            i += len(_NOT_P_LN)
            continue
        if pattern.startswith(_P_L_CLASS, i):
            out.append(LETTER)
            i += len(_P_L_CLASS)
            continue
        if c == "[":
            in_class = True
            out.append(c)
            i += 1
            if i < n and pattern[i] == "^":
                out.append("^")
                i += 1
            continue
        if c == ".":
            out.append(_DOT)
        elif c == "$":
            out.append(_DOLLAR)
        elif c in "*+?}" and i + 1 < n and pattern[i + 1] == "+":
            # possessive quantifier
            out.append(c + ("+" if POSSESSIVE else ""))
            i += 2
            continue
        else:
            out.append(c)
        i += 1
    if in_class:
        raise ValueError(f"unclosed class in {pattern!r}")
    return "".join(out)


def jregex(pattern: str, ignore_case: bool = False) -> re.Pattern[str]:
    """Kotlin ``Regex(pattern)`` (``RegexOption.IGNORE_CASE`` when [ignore_case]) as a Python pattern."""
    return re.compile(translate(pattern), re.IGNORECASE if ignore_case else 0)


# ── Kotlin strings ───────────────────────────────────────────────────────────

# Kotlin Char.isWhitespace: Java isWhitespace or isSpaceChar = Zs, Zl, Zp and nine controls.
_WHITESPACE = frozenset("\t\n\x0b\x0c\r\x1c\x1d\x1e\x1f") | frozenset(
    chr(o) for o in range(0x3001) if unicodedata.category(chr(o)) in ("Zs", "Zl", "Zp")
)


def is_whitespace(c: str) -> bool:
    return c in _WHITESPACE


def trim(s: str) -> str:
    """Kotlin ``String.trim()``."""
    start = 0
    end = len(s)
    while start < end and s[start] in _WHITESPACE:
        start += 1
    while end > start and s[end - 1] in _WHITESPACE:
        end -= 1
    return s[start:end]


def is_blank(s: str) -> bool:
    """Kotlin ``isBlank()``."""
    return all(c in _WHITESPACE for c in s)


def high_surrogate(c: str) -> str:
    """The first UTF-16 unit of a supplementary character (what Kotlin keeps when a cut splits it)."""
    return chr(0xD800 + ((ord(c) - 0x10000) >> 10))


def take(s: str, n: int) -> str:
    """Kotlin ``take(n)``: the first [n] UTF-16 units (a split pair keeps its high surrogate, as in Kotlin)."""
    if n <= 0:
        return ""
    if len(s) * 2 <= n or (len(s) <= n and s.isascii()):
        return s
    units = 0
    for i, c in enumerate(s):
        w = 2 if c > "\uffff" else 1
        if units + w > n:
            return s[:i] + high_surrogate(c)
        units += w
        if units == n:
            return s[: i + 1]
    return s


def utf16_len(s: str) -> int:
    """Kotlin ``length``."""
    return len(s) + sum(1 for c in s if c > "\uffff")


def is_letter_or_digit(c: str) -> bool:
    """Kotlin ``Char.isLetterOrDigit()`` (a letter or Nd); a supplementary character is two non-letters there."""
    return c <= "\uffff" and (c.isalpha() or c.isdecimal())


def is_digit(c: str) -> bool:
    """Kotlin ``Char.isDigit()`` (Nd)."""
    return c <= "\uffff" and c.isdecimal()


def i32(x: int) -> int:
    """Kotlin ``Int`` arithmetic wraps around."""
    x &= 0xFFFFFFFF
    return x - (1 << 32) if x >= 1 << 31 else x


def i64(x: int) -> int:
    """Kotlin ``Long`` arithmetic wraps around."""
    x &= 0xFFFFFFFFFFFFFFFF
    return x - (1 << 64) if x >= 1 << 63 else x

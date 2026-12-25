"""Hardware video decoding a device has. Port of ``DeviceCaps.kt``."""

from __future__ import annotations

from collections.abc import Mapping, Sequence, Set
from dataclasses import dataclass
from typing import ClassVar


@dataclass(frozen=True)
class DeviceCaps:
    """Hardware video decoding a device has (Watch's pick skips releases it can't play smoothly,
    :func:`~release_picker.pick.decodable_on`). A player can decode in software, but a TV box CPU is too weak
    for HEVC/AV1/VP9 at 1080p and up, so only hardware decoders count here. On Android, build it with
    :func:`caps_from`; a desktop app usually passes :attr:`ANY`.

    ``hdr10``: a hardware decoder takes an HDR10 profile (HEVC/AV1/VP9); it says nothing about the display.
    """

    hevc: bool
    hevc10bit: bool
    av1: bool
    vp9: bool
    dolby_vision: bool
    hdr10: bool
    h264_10bit: bool

    #: Everything decodes: for tests, desktop players and when detection fails.
    ANY: ClassVar[DeviceCaps]


DeviceCaps.ANY = DeviceCaps(
    hevc=True,
    hevc10bit=True,
    av1=True,
    vp9=True,
    dolby_vision=True,
    hdr10=True,
    h264_10bit=True,
)


@dataclass(frozen=True)
class DecoderEntry:
    """One decoder as :func:`caps_from` sees it: plain values (Android's MediaCodecInfo read by the app).

    ``profiles``: MIME type (lowercase) → the profiles it declares for it (MediaCodecInfo.CodecProfileLevel.profile).
    """

    name: str
    hardware: bool
    profiles: Mapping[str, Set[int]]


MIME_AVC = "video/avc"
MIME_HEVC = "video/hevc"
MIME_AV1 = "video/av01"
MIME_VP9 = "video/x-vnd.on2.vp9"
MIME_DOLBY_VISION = "video/dolby-vision"

# MediaCodecInfo.CodecProfileLevel values (compile-time constants, the same on every API level)
_AVC_HIGH10 = 0x10
_HEVC_MAIN10 = 0x2
_HEVC_MAIN10_HDR10 = 0x1000
_HEVC_MAIN10_HDR10_PLUS = 0x2000
_AV1_MAIN10_HDR10 = 0x1000
_AV1_MAIN10_HDR10_PLUS = 0x2000
_VP9_PROFILE2_HDR = 0x1000
_VP9_PROFILE3_HDR = 0x2000
_VP9_PROFILE2_HDR10_PLUS = 0x4000
_VP9_PROFILE3_HDR10_PLUS = 0x8000


def is_software_codec_name(name: str) -> bool:
    """Before Android API 29 there is no isHardwareAccelerated: Google's and AOSP's software codecs go by name."""
    n = name.lower()
    return n.startswith(("omx.google.", "c2.android.", "omx.ffmpeg.", "c2.ffmpeg."))


def caps_from(decoders: Sequence[DecoderEntry]) -> DeviceCaps:
    """What the hardware decoders in [decoders] can do (software ones are ignored)."""
    hw = [d for d in decoders if d.hardware]

    def has(mime: str) -> bool:
        return any(mime in d.profiles for d in hw)

    def has_profile(mime: str, *profiles: int) -> bool:
        return any(any(p in profiles for p in d.profiles.get(mime, ())) for d in hw)

    hevc10 = has_profile(MIME_HEVC, _HEVC_MAIN10, _HEVC_MAIN10_HDR10, _HEVC_MAIN10_HDR10_PLUS)
    return DeviceCaps(
        hevc=has(MIME_HEVC),
        hevc10bit=hevc10,
        av1=has(MIME_AV1),
        vp9=has(MIME_VP9),
        dolby_vision=has(MIME_DOLBY_VISION),
        hdr10=has_profile(MIME_HEVC, _HEVC_MAIN10_HDR10, _HEVC_MAIN10_HDR10_PLUS)
        or has_profile(MIME_AV1, _AV1_MAIN10_HDR10, _AV1_MAIN10_HDR10_PLUS)
        or has_profile(
            MIME_VP9,
            _VP9_PROFILE2_HDR,
            _VP9_PROFILE3_HDR,
            _VP9_PROFILE2_HDR10_PLUS,
            _VP9_PROFILE3_HDR10_PLUS,
        ),
        h264_10bit=has_profile(MIME_AVC, _AVC_HIGH10),
    )

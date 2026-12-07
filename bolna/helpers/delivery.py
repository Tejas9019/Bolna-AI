"""Detects caller moments that should change delivery pacing/tone, not content.

Pure, synchronous, no I/O: this must stay cheap enough to run inline on every final caller
transcript without pushing back the first word of the reply.
"""

import re
from dataclasses import dataclass
from typing import Literal

Mode = Literal["calm", "brisk", "neutral"]


@dataclass(frozen=True)
class DeliveryDirective:
    mode: Mode
    rate_pct: int  # relative to the provider's default rate; negative is slower
    pitch_pct: int  # relative to the provider's default pitch; negative is lower
    lead_pause_ms: int  # silence to render before the turn's first chunk
    reason: str  # for logs only, never surfaced to the caller or the transcript

    def to_dict(self) -> dict:
        """Plain-dict form for meta_info: cheap to copy.deepcopy, nothing provider- or
        dataclass-specific leaks past this boundary."""
        return {
            "mode": self.mode,
            "rate_pct": self.rate_pct,
            "pitch_pct": self.pitch_pct,
            "lead_pause_ms": self.lead_pause_ms,
            "reason": self.reason,
        }


NEUTRAL = DeliveryDirective(mode="neutral", rate_pct=0, pitch_pct=0, lead_pause_ms=0, reason="")

_CALM = DeliveryDirective(mode="calm", rate_pct=-15, pitch_pct=-5, lead_pause_ms=600, reason="caller distress signal")
_BRISK = DeliveryDirective(mode="brisk", rate_pct=20, pitch_pct=0, lead_pause_ms=0, reason="caller urgency signal")

_DISTRESS_PATTERNS = [
    re.compile(p, re.IGNORECASE)
    for p in (
        r"\blost\s+my\s+job\b",
        r"\blaid\s+off\b",
        r"\bcan'?t\s+pay\b",
        r"\bcan'?t\s+afford\b",
        r"\bno\s+money\b",
        r"\bfinancial(ly)?\s+(trouble|difficult|struggl)",
    )
]

_HURRY_PATTERNS = [
    re.compile(p, re.IGNORECASE)
    for p in (
        r"\b(i'?m|im)\s+driving\b",
        r"\bmake\s+it\s+quick\b",
        r"\bin\s+a\s+hurry\b",
        r"\bno\s+time\b",
        r"\breal\s+quick\b",
        r"\bhurry\s+up\b",
    )
]


def detect_moment(transcript_text: str) -> DeliveryDirective:
    """Classify a final caller transcript into a delivery directive for the upcoming reply.

    Distress takes priority over hurry when both patterns somehow match the same turn.
    """
    text = (transcript_text or "").strip()
    if not text:
        return NEUTRAL
    if any(p.search(text) for p in _DISTRESS_PATTERNS):
        return _CALM
    if any(p.search(text) for p in _HURRY_PATTERNS):
        return _BRISK
    return NEUTRAL

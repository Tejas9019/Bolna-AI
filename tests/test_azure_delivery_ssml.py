"""AzureSynthesizer._build_ssml renders a delivery directive (see bolna.helpers.delivery) as real
SSML <prosody>/<break> elements, never as text. Covers: the no-directive path is byte-identical to
before the directive existed; a directive's rate/pitch apply; the lead-in <break> is gated by
`lead_pause` so a multi-chunk reply gets one pause, not one per chunk; and arbitrary chunk-boundary
text (mid-word, mid-sentence, with characters SSML must escape) always parses as well-formed XML.
"""

import xml.etree.ElementTree as ET

import pytest

from bolna.synthesizer.azure_synthesizer import AzureSynthesizer

CALM = {"mode": "calm", "rate_pct": -15, "pitch_pct": -5, "lead_pause_ms": 600, "reason": "caller distress signal"}
BRISK = {"mode": "brisk", "rate_pct": 20, "pitch_pct": 0, "lead_pause_ms": 0, "reason": "caller urgency signal"}


def _synth(speed=1.0, language="en", voice="en-US-JennyNeural"):
    """A bare AzureSynthesizer with only the attributes _build_ssml touches: __init__ would need
    a live Azure subscription key/region, which the collected suite must not depend on."""
    synth = object.__new__(AzureSynthesizer)
    synth.speed = speed
    synth.language = language
    synth.voice = voice
    return synth


def test_no_directive_default_speed_is_unaffected():
    assert _synth(speed=1.0)._build_ssml("Your EMI is due on the 15th.") is None


def test_no_directive_custom_speed_is_byte_identical_to_before_this_feature():
    synth = _synth(speed=1.2)
    expected = (
        '<speak version="1.0" xmlns="http://www.w3.org/2001/10/synthesis" xml:lang="en">'
        '<voice name="en-US-JennyNeural">'
        '<prosody rate="1.2">Your EMI is due on the 15th.</prosody>'
        "</voice></speak>"
    )
    assert synth._build_ssml("Your EMI is due on the 15th.") == expected


def test_calm_directive_on_first_chunk_has_break_rate_and_pitch():
    synth = _synth(speed=1.0)
    ssml = synth._build_ssml("I'm really sorry to hear that.", directive=CALM, lead_pause=True)
    root = ET.fromstring(ssml)
    voice = root.find("{http://www.w3.org/2001/10/synthesis}voice")
    children = list(voice)
    assert children[0].tag.endswith("break") and children[0].get("time") == "600ms"
    prosody = children[1]
    assert prosody.tag.endswith("prosody")
    assert prosody.get("rate") == "0.85"
    assert prosody.get("pitch") == "-5%"
    assert prosody.text == "I'm really sorry to hear that."


def test_calm_directive_on_a_later_chunk_of_the_same_turn_has_no_break():
    synth = _synth(speed=1.0)
    ssml = synth._build_ssml("There's no pressure to sort it out today.", directive=CALM, lead_pause=False)
    assert "<break" not in ssml
    assert 'rate="0.85"' in ssml and 'pitch="-5%"' in ssml


def test_brisk_directive_has_rate_but_no_pitch_attribute_and_no_pause():
    synth = _synth(speed=1.0)
    ssml = synth._build_ssml("Sure, two minutes.", directive=BRISK, lead_pause=True)
    assert "<break" not in ssml, "brisk's lead_pause_ms is 0: nothing to pause for"
    assert 'rate="1.2"' in ssml
    assert "pitch=" not in ssml


def test_directive_combines_multiplicatively_with_a_custom_base_speed():
    synth = _synth(speed=1.1)
    ssml = synth._build_ssml("Okay.", directive=CALM, lead_pause=False)
    assert 'rate="0.935"' in ssml  # 1.1 * 0.85


@pytest.mark.parametrize(
    "fragment",
    [
        "",
        " ",
        "I'm really",
        "sorry to hear that & I ",
        "<script>alert(1)</script>",
        "₹1,24,500 & counting...",
        "the 15",
        "th of this month's",
    ],
)
def test_arbitrary_chunk_boundary_text_always_yields_well_formed_ssml(fragment):
    """Replies stream in small chunks that can split anywhere; each still gets wrapped in one
    complete, parseable SSML document regardless of where the cut landed or what characters are
    in it."""
    synth = _synth(speed=1.0)
    ssml = synth._build_ssml(fragment, directive=CALM, lead_pause=True)
    ET.fromstring(ssml)  # raises if malformed


def test_a_neutral_turn_passes_no_directive_and_stays_unaffected():
    synth = _synth(speed=1.0)
    assert synth._build_ssml("Your EMI is due on the 15th.", directive=None, lead_pause=True) is None

"""CartesiaSynthesizer has no SSML, so a delivery directive (see bolna.helpers.delivery) renders
differently than on Azure. A positive rate_pct (speeding up, e.g. the brisk moment) becomes a
one-off generation_config speed, clamped to 1.5 (the ceiling CartesiaConfig.speed already
validates). A negative rate_pct (slowing down, e.g. the calm moment) is deliberately NOT sent as a
speed change — see _effective_speed's docstring. lead_pause_ms renders via _leading_silence_chunk,
a separate packet sent before the turn's real audio (see stream_synthesizer.py's
_leading_silence_chunk docstring for why it's not prepended onto a real chunk) — on the raw PCM
(non-mulaw) path only, the default/web handlers this task targets, not telephony. pitch_pct has no
Cartesia equivalent and is silently ignored.
"""

from unittest.mock import MagicMock

from bolna.synthesizer.cartesia_synthesizer import CartesiaSynthesizer

CALM = {"mode": "calm", "rate_pct": -15, "pitch_pct": -5, "lead_pause_ms": 600, "reason": "caller distress signal"}
BRISK = {"mode": "brisk", "rate_pct": 20, "pitch_pct": 0, "lead_pause_ms": 0, "reason": "caller urgency signal"}


def _cartesia(use_mulaw=False, sampling_rate="16000", speed=1.0, **kwargs):
    return CartesiaSynthesizer(
        voice="Sonic",
        voice_id="voice-id",
        model="sonic-3",
        language="en",
        speed=speed,
        sampling_rate=sampling_rate,
        use_mulaw=use_mulaw,
        synthesizer_key="test-key",
        task_manager_instance=MagicMock(),
        **kwargs,
    )


def test_no_directive_speed_is_unaffected():
    synth = _cartesia(speed=1.0)
    assert synth._effective_speed() == 1.0
    assert synth._generation_config()["speed"] == 1.0


def test_calm_directive_does_not_change_speed():
    """The one thing measurement ruled out: slowing sonic-3-family generation down via
    generation_config.speed correlated with runaway, repeating audio for some text/voice
    combinations (though every such trial also had an unrelated, now-fixed pause-prepending bug
    active — see task.md). Left disabled pending a clean re-test. Calm's effect on Cartesia is the
    pause alone (see the _leading_silence_chunk tests below), never a speed change."""
    synth = _cartesia(speed=1.0)
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")
    assert synth._effective_speed() == 1.0
    assert synth._generation_config()["speed"] == 1.0


def test_brisk_directive_speeds_up():
    synth = _cartesia(speed=1.0)
    synth._on_push({"delivery": BRISK}, "Sure, two minutes.")
    assert synth._effective_speed() == 1.2


def test_effective_speed_is_clamped_to_cartesias_valid_ceiling():
    synth = _cartesia(speed=1.4)
    extreme_brisk = {**BRISK, "rate_pct": 50}
    synth._on_push({"delivery": extreme_brisk}, "text")
    assert synth._effective_speed() == 1.5  # 1.4 * 1.5 = 2.1, clamped down to the ceiling


def test_an_extreme_slowdown_is_still_never_sent_as_a_speed_change():
    synth = _cartesia(speed=1.0)
    extreme_calm = {**CALM, "rate_pct": -90}
    synth._on_push({"delivery": extreme_calm}, "text")
    assert synth._effective_speed() == 1.0


def test_on_push_clears_delivery_for_a_later_neutral_turn():
    synth = _cartesia(speed=1.0)
    synth._on_push({"delivery": BRISK, "turn_id": 7}, "Sure, two minutes.")
    assert synth._effective_speed() == 1.2
    synth._on_push({"turn_id": 8}, "Your EMI is due on the 15th.")
    assert synth._effective_speed() == 1.0


def test_calm_directive_yields_a_leading_silence_chunk_on_the_pcm_path():
    synth = _cartesia(use_mulaw=False, sampling_rate="16000")
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")

    silence = synth._leading_silence_chunk()

    expected_bytes = 2 * int(16000 * 600 / 1000)  # 2 bytes/sample (s16le) * samples for 600ms @16kHz
    assert silence == b"\x00\x00" * (expected_bytes // 2)
    assert len(silence) == expected_bytes


def test_brisk_directive_has_no_pause_to_yield():
    synth = _cartesia(use_mulaw=False)
    synth._on_push({"delivery": BRISK}, "Sure, two minutes.")

    assert synth._leading_silence_chunk() is None


def test_mulaw_telephony_path_yields_no_pause_even_with_a_directive():
    """Scoped out deliberately: this task targets the default/web PCM handlers, not telephony."""
    synth = _cartesia(use_mulaw=True)
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")

    assert synth._leading_silence_chunk() is None


def test_a_neutral_turn_yields_no_pause():
    synth = _cartesia(use_mulaw=False)
    synth._on_push({}, "Your EMI is due on the 15th.")

    assert synth._leading_silence_chunk() is None

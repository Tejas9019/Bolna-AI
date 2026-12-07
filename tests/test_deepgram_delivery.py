"""DeepgramSynthesizer's speed control is a connection-level WS query parameter, not a per-message
field like Cartesia's generation_config.speed — so a directive's rate_pct renders via a reconnect
(ensure_speed_for_directive), triggered early by task_manager at caller-moment detection rather
than at first-chunk time, so the reconnect overlaps LLM generation instead of delaying the first
word (see that method's docstring). pitch_pct has no Deepgram equivalent and is silently ignored.
lead_pause_ms renders via _leading_silence_chunk, called by task_manager once this synthesizer has
already produced the turn's first real chunk — never from inside this class's own receive loop.
"""

from unittest.mock import AsyncMock, MagicMock

from bolna.constants import DEEPGRAM_AURA_2_SPEED_MAX, DEEPGRAM_AURA_2_SPEED_MIN
from bolna.synthesizer.deepgram_synthesizer import DeepgramSynthesizer

CALM = {"mode": "calm", "rate_pct": -15, "pitch_pct": -5, "lead_pause_ms": 600, "reason": "caller distress signal"}
BRISK = {"mode": "brisk", "rate_pct": 20, "pitch_pct": 0, "lead_pause_ms": 0, "reason": "caller urgency signal"}


def _deepgram(use_mulaw=False, sampling_rate="24000", model="aura-2", **kwargs):
    return DeepgramSynthesizer(
        voice="Thalia",
        voice_id="thalia-en",
        model=model,
        audio_format="linear16",
        sampling_rate=sampling_rate,
        use_mulaw=use_mulaw,
        synthesizer_key="test-key",
        task_manager_instance=MagicMock(),
        **kwargs,
    )


def test_on_push_captures_the_directive():
    synth = _deepgram()
    assert synth._turn_delivery is None
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")
    assert synth._turn_delivery == CALM


def test_on_push_clears_delivery_for_a_later_neutral_turn():
    synth = _deepgram()
    synth._on_push({"delivery": CALM, "turn_id": 7}, "I'm really sorry to hear that.")
    assert synth._turn_delivery == CALM
    synth._on_push({"turn_id": 8}, "Your EMI is due on the 15th.")
    assert synth._turn_delivery is None


def test_desired_speed_is_the_baseline_for_a_neutral_turn():
    synth = _deepgram(speed=1.0)
    assert synth._desired_speed(None) == 1.0
    assert synth._desired_speed({}) == 1.0


def test_desired_speed_slows_down_for_calm():
    synth = _deepgram(speed=1.0)
    assert synth._desired_speed(CALM) == 0.85


def test_desired_speed_speeds_up_for_brisk():
    synth = _deepgram(speed=1.0)
    assert synth._desired_speed(BRISK) == 1.2


def test_desired_speed_is_clamped_to_aura_2_bounds():
    synth = _deepgram(speed=1.0)
    assert synth._desired_speed({**CALM, "rate_pct": -90}) == DEEPGRAM_AURA_2_SPEED_MIN
    assert synth._desired_speed({**BRISK, "rate_pct": 90}) == DEEPGRAM_AURA_2_SPEED_MAX


def _with_fake_connection(synth):
    """No real network/credentials: a fake successful establish_connection(), matching the
    collected suite's own rule (tests/README.md)."""
    synth.establish_connection = AsyncMock(return_value=MagicMock())
    return synth


async def test_ensure_speed_reconnects_onto_the_target_speed():
    synth = _with_fake_connection(_deepgram(speed=1.0))
    await synth.ensure_speed_for_directive(CALM)
    assert synth._connected_speed == 0.85
    assert synth.speed == 0.85
    assert "speed=0.85" in synth.ws_url
    synth.establish_connection.assert_awaited_once()


async def test_ensure_speed_reverts_to_baseline_for_a_later_neutral_turn():
    synth = _with_fake_connection(_deepgram(speed=1.0))
    await synth.ensure_speed_for_directive(CALM)
    assert synth._connected_speed == 0.85
    await synth.ensure_speed_for_directive(None)
    assert synth._connected_speed == 1.0
    assert "speed=1.0" in synth.ws_url


async def test_ensure_speed_is_a_noop_when_already_at_the_target():
    synth = _with_fake_connection(_deepgram(speed=1.0))
    ws_url_before = synth.ws_url
    await synth.ensure_speed_for_directive(None)  # already at baseline
    assert synth.ws_url == ws_url_before
    synth.establish_connection.assert_not_awaited()


async def test_ensure_speed_dials_back_in_immediately_not_via_the_background_monitor():
    """The regression this guards: leaving the reconnect to monitor_connection()'s own 1s polling
    loop measured over a second of added first-audio latency live — see task.md phase 9."""
    synth = _with_fake_connection(_deepgram(speed=1.0))
    await synth.ensure_speed_for_directive(CALM)
    assert synth.websocket is not None
    assert synth.websocket_ready.is_set()


async def test_ensure_speed_is_a_noop_for_a_model_without_voice_controls():
    synth = _deepgram(model="aura-zeus-en", speed=1.0)
    assert synth.supports_voice_controls is False
    await synth.ensure_speed_for_directive(CALM)
    assert synth._connected_speed == 1.0
    assert "speed=" not in synth.ws_url


def test_calm_directive_yields_a_leading_silence_chunk_on_the_pcm_path():
    synth = _deepgram(use_mulaw=False, sampling_rate="24000")
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")

    silence = synth._leading_silence_chunk()

    expected_bytes = 2 * int(24000 * 600 / 1000)
    assert silence == b"\x00\x00" * (expected_bytes // 2)
    assert len(silence) == expected_bytes


def test_brisk_directive_has_no_pause_to_yield():
    synth = _deepgram(use_mulaw=False)
    synth._on_push({"delivery": BRISK}, "Sure, two minutes.")

    assert synth._leading_silence_chunk() is None


def test_mulaw_telephony_path_yields_no_pause_even_with_a_directive():
    """Scoped out deliberately: this task targets the default/web PCM handlers, not telephony."""
    synth = _deepgram(use_mulaw=True)
    synth._on_push({"delivery": CALM}, "I'm really sorry to hear that.")

    assert synth._leading_silence_chunk() is None


def test_a_neutral_turn_yields_no_pause():
    synth = _deepgram(use_mulaw=False)
    synth._on_push({}, "Your EMI is due on the 15th.")

    assert synth._leading_silence_chunk() is None

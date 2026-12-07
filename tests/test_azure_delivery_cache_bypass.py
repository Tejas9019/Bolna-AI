"""AzureSynthesizer.generate() must render a detected delivery directive as live SSML rather than
serving or poisoning the plain-text cache (the cache key is just the text, so a hit/write under one
directive would silently apply to a differently-toned turn later), and must gate the directive's
lead-in pause to only the first synthesized chunk of its turn.

The Azure Speech SDK is faked out entirely (a connect()/fire() signal double standing in for the
synthesizing/synthesis_completed events) so this needs no subscription key, no region, and no
network, per the collected suite's own rule.
"""

import asyncio
import types

from bolna.helpers.utils import create_ws_data_packet
from bolna.memory.cache.inmemory_scalar_cache import InmemoryScalarCache
from bolna.synthesizer import azure_synthesizer as az_mod
from bolna.synthesizer.azure_synthesizer import AzureSynthesizer

CALM = {"mode": "calm", "rate_pct": -15, "pitch_pct": -5, "lead_pause_ms": 600, "reason": "caller distress signal"}


class _Signal:
    def __init__(self):
        self._cb = None

    def connect(self, cb):
        self._cb = cb

    def fire(self, evt=None):
        if self._cb:
            self._cb(evt)


def _patch_fake_sdk(monkeypatch):
    """Every speak_*_async call fires one audio chunk then completes, synchronously."""
    calls = {"ssml": [], "text": []}

    class _FakeSpeechSynthesizer:
        def __init__(self, speech_config=None, audio_config=None):
            self.synthesizing = _Signal()
            self.synthesis_completed = _Signal()
            self.synthesis_canceled = _Signal()

        def _finish(self):
            evt = types.SimpleNamespace(result=types.SimpleNamespace(audio_data=b"\x00\x01"))
            self.synthesizing.fire(evt)
            self.synthesis_completed.fire(None)

        def speak_ssml_async(self, ssml):
            calls["ssml"].append(ssml)
            self._finish()

        def speak_text_async(self, text):
            calls["text"].append(text)
            self._finish()

    monkeypatch.setattr(az_mod.speechsdk, "SpeechSynthesizer", _FakeSpeechSynthesizer)
    return calls


async def _build_synth(monkeypatch):
    calls = _patch_fake_sdk(monkeypatch)
    synth = object.__new__(AzureSynthesizer)
    synth.speed = 1.0
    synth.language = "en"
    synth.voice = "en-US-JennyNeural"
    synth.speech_config = None
    synth.caching = True
    synth.cache = InmemoryScalarCache()
    synth.connection_time = None
    synth.first_chunk_generated = False
    synth.synthesized_characters = 0
    synth.latency_stats = {
        "request_count": 0,
        "total_first_byte_latency": 0,
        "min_latency": float("inf"),
        "max_latency": 0.0,
    }
    synth.loop = asyncio.get_running_loop()
    synth.internal_queue = asyncio.Queue()
    synth.task_manager_instance = types.SimpleNamespace(is_sequence_id_in_current_ids=lambda sid: True)
    return synth, calls


async def _push_and_pull(synth, gen, text, meta_info):
    synth.internal_queue.put_nowait(create_ws_data_packet(text, dict(meta_info)))
    return await asyncio.wait_for(gen.__anext__(), timeout=2)


async def test_a_directive_turn_renders_live_ssml_and_never_touches_the_cache(monkeypatch):
    synth, calls = await _build_synth(monkeypatch)
    synth.cache.set("Okay.", b"stale-cached-audio")  # pre-existing cache entry for this exact text
    gen = synth.generate()

    await _push_and_pull(synth, gen, "Okay.", {"sequence_id": 1, "turn_id": 7, "delivery": CALM})

    assert calls["text"] == [], "a directive must always go through SSML, never the plain-text path"
    assert len(calls["ssml"]) == 1 and "<break" in calls["ssml"][0], "first chunk of the turn gets the lead pause"
    assert synth.cache.get("Okay.") == b"stale-cached-audio", "the pre-existing cache entry must survive untouched"
    await gen.aclose()


async def test_the_lead_pause_applies_only_to_the_first_chunk_of_a_multi_chunk_reply(monkeypatch):
    synth, calls = await _build_synth(monkeypatch)
    gen = synth.generate()

    await _push_and_pull(synth, gen, "I'm really sorry to hear that.", {"sequence_id": 1, "turn_id": 7, "delivery": CALM})
    await _push_and_pull(
        synth,
        gen,
        "There's no pressure to sort it out today.",
        {"sequence_id": 1, "turn_id": 7, "delivery": CALM, "end_of_llm_stream": True},
    )

    assert len(calls["ssml"]) == 2
    assert "<break" in calls["ssml"][0]
    assert "<break" not in calls["ssml"][1]
    await gen.aclose()


async def test_a_later_neutral_turn_can_still_serve_from_cache(monkeypatch):
    synth, calls = await _build_synth(monkeypatch)
    synth.cache.set("Okay.", b"cached-audio")
    gen = synth.generate()

    packet = await _push_and_pull(synth, gen, "Okay.", {"sequence_id": 1, "turn_id": 9})

    assert packet["data"] == b"cached-audio"
    assert calls["ssml"] == [] and calls["text"] == [], "a cache hit never touches the SDK at all"
    await gen.aclose()

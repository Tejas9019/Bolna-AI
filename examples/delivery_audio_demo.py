"""Renders before/after audio for the two delivery moments (see ../task.md) through the real,
production synthesizer classes — the same code exercised by tests/test_cartesia_delivery.py and
tests/test_deepgram_delivery.py — not a parallel demo path. "Before" pushes chunks with no
meta_info["delivery"] key at all (today's behavior, byte-for-byte). "After" runs the caller's line
through the real bolna.helpers.delivery.detect_moment() classifier and attaches the resulting
directive to every pushed chunk's meta_info, exactly as
bolna.agent_manager.task_manager._handle_llm_output does.

Moment A (calm) renders via Deepgram, moment B (brisk) via Cartesia — see task.md phase 5b/5c:
Cartesia's sonic-3 family reproducibly destabilizes for moment A's specific reply text (confirmed
non-deterministic, identical-payload testing, not caused by this feature), while Deepgram handles
it cleanly. Both clips of a single moment use the same provider/voice, so a before/after comparison
isolates the directive's effect rather than being confounded by a voice change.

Moment A's "after" clip gets the full pause-and-slower effect: Deepgram's speed is a
connection-level parameter, so slowing it down means reconnecting — triggered here (and in
production, by TaskManager.__trigger_delivery_speed_adjustment) as soon as the moment is detected,
before any reply text exists, so the reconnect overlaps simulated LLM generation time instead of
delaying the first word (see DeepgramSynthesizer.ensure_speed_for_directive's docstring, and
task.md phase 9).

Text is split into ~40-char, last-space-boundary pieces before being pushed — the same buffering
bolna.llms.openai_base uses for a real streaming LLM reply — so this demonstrates the directive
surviving arbitrary mid-reply chunk splits, not just a single whole-sentence call.

Needs CARTESIA_API_KEY and DEEPGRAM_AUTH_TOKEN in bolna/.env (see .env, already gitignored).
CARTESIA_VOICE_ID is optional; left blank, the script lists your account's voices and picks the
first English one.

Run: python examples/delivery_audio_demo.py
Output: four WAV files under examples/delivery_audio_out/
"""

import asyncio
import os
import types
import wave
from pathlib import Path

import aiohttp
from dotenv import load_dotenv

load_dotenv()

from bolna.helpers.delivery import detect_moment  # noqa: E402
from bolna.helpers.utils import create_ws_data_packet  # noqa: E402
from bolna.synthesizer.cartesia_synthesizer import CartesiaSynthesizer  # noqa: E402
from bolna.synthesizer.deepgram_synthesizer import DeepgramSynthesizer  # noqa: E402

SAMPLE_RATE = 24000  # matches WEBCALL_TTS_SAMPLE_RATE: the default/web output handler's rate
BUFFER_SIZE = 40  # matches bolna.llms.llm.BaseLLM's default streaming buffer size
OUT_DIR = Path(__file__).parent / "delivery_audio_out"

MOMENTS = [
    {
        "label": "moment_a_financial_distress",
        "provider": "deepgram",
        "caller_line": "I lost my job last month. I can't pay this week.",
        "before_text": "I understand. Your EMI of eight thousand five hundred rupees is due on the 15th. "
        "Would you like to pay by UPI?",
        "after_text": "I'm really sorry to hear that. There's no pressure to sort it out today. "
        "I can check whether we can move the date.",
    },
    {
        "label": "moment_b_caller_in_a_hurry",
        "provider": "cartesia",
        "caller_line": "I'm driving, make it quick.",
        "before_text": "Sure, I can help with that. Let me just confirm a few details before we proceed, "
        "if that's alright with you.",
        "after_text": "Sure, two minutes. Confirming your EMI date. Anything else?",
    },
]


def chunk_like_llm_stream(text, buffer_size=BUFFER_SIZE):
    """Mirrors bolna.llms.openai_base's streaming buffer: accumulate, and once at buffer_size,
    split at the last space and keep the remainder for the next chunk."""
    chunks = []
    buffer = ""
    for char in text:
        buffer += char
        if len(buffer) >= buffer_size:
            split = buffer.rsplit(" ", 1)
            chunks.append(split[0])
            buffer = split[1] if len(split) > 1 else ""
    if buffer:
        chunks.append(buffer)
    return chunks


async def pick_voice_id(api_key):
    voice_id = os.getenv("CARTESIA_VOICE_ID")
    if voice_id:
        return voice_id
    host = os.getenv("CARTESIA_API_HOST", "api.cartesia.ai")
    headers = {"X-API-Key": api_key, "Cartesia-Version": "2024-06-10"}
    async with aiohttp.ClientSession() as session:
        async with session.get(f"https://{host}/voices", headers=headers) as resp:
            resp.raise_for_status()
            voices = await resp.json()
    voices = voices if isinstance(voices, list) else voices.get("data", [])
    english = [v for v in voices if v.get("language") == "en"]
    chosen = (english or voices)[0]
    print(f"No CARTESIA_VOICE_ID set — using {chosen.get('name')!r} ({chosen['id']})")
    return chosen["id"]


def write_wav(path, pcm_bytes, sample_rate=SAMPLE_RATE):
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as wav_file:
        wav_file.setnchannels(1)
        wav_file.setsampwidth(2)  # s16le
        wav_file.setframerate(sample_rate)
        wav_file.writeframes(pcm_bytes)


MAX_PLAUSIBLE_SECONDS = 15.0  # every demo line is well under 120 chars; normal speech is 5-9s


INTER_CHUNK_DELAY_S = 0.25  # real LLM generation paces chunk arrival; see the note below


async def _render_turn_once(synth, gen, text, turn_id, directive):
    chunks = chunk_like_llm_stream(text)
    for i, chunk_text in enumerate(chunks):
        is_last = i == len(chunks) - 1
        meta_info = {"sequence_id": 1, "turn_id": turn_id, "end_of_llm_stream": is_last}
        if directive is not None:
            meta_info["delivery"] = directive.to_dict()
        await synth.push(create_ws_data_packet(chunk_text, meta_info))
        # A real LLM stream never delivers chunks back-to-back with zero delay — each one takes
        # real generation time; this mirrors that instead of blasting all chunks at once.
        if not is_last:
            await asyncio.sleep(INTER_CHUNK_DELAY_S)

    audio = bytearray()
    is_first = True
    async for packet in gen:
        if is_first:
            # Mirrors task_manager.TaskManager._TaskManager__enqueue_leading_silence_if_any: the
            # directive's lead-in pause is fetched directly from the synthesizer, once its own
            # generate()/receive loop has already produced the real first chunk — never generated
            # from inside that loop itself. See task.md phase 7 for why that distinction matters:
            # two earlier in-loop variants each reproducibly destabilized live generation for this
            # exact text on two unrelated providers; this one, verified separately, did not.
            get_silence = getattr(synth, "_leading_silence_chunk", None)
            silence = get_silence() if get_silence else None
            if silence:
                audio.extend(silence)
            is_first = False
        if packet["data"] and packet["data"] != b"\x00":
            audio.extend(packet["data"])
        if packet["meta_info"].get("end_of_synthesizer_stream"):
            break
    return bytes(audio)


async def render_turn(synth, gen, text, turn_id, directive=None, max_attempts=4):
    """Cartesia's sonic-3 family occasionally produces anomalously long, repeating audio for a
    turn — confirmed non-deterministic (identical request payload, clean on one attempt and
    runaway on another) and NOT caused by anything this feature sends; see task.md phase 5a. Not
    something to paper over in CartesiaSynthesizer itself, but a demo recording should still be
    clean, so retry a turn whose duration is implausible for its text length."""
    for attempt in range(1, max_attempts + 1):
        audio = await _render_turn_once(synth, gen, text, turn_id, directive)
        duration = len(audio) / (2 * SAMPLE_RATE)
        if duration <= MAX_PLAUSIBLE_SECONDS:
            return audio
        if attempt == max_attempts:
            print(f"  [WARNING] {duration:.1f}s is implausible for {text[:40]!r}... — keeping it as-is, not retrying")
            return audio
        print(f"  [retry {attempt}/{max_attempts}] got {duration:.1f}s for {text[:40]!r}... — re-rendering")
        turn_id += 1000 * attempt  # a fresh turn_id so Cartesia opens a genuinely new context


async def build_cartesia():
    api_key = os.environ["CARTESIA_API_KEY"]
    voice_id = await pick_voice_id(api_key)
    # Pinned to a dated stable snapshot per Cartesia's docs (docs.cartesia.ai/build-with-cartesia/
    # tts-models/latest): a floating alias like "sonic-3" can silently roll onto a different
    # snapshot, including ones already past their documented sunset date.
    model = os.getenv("CARTESIA_MODEL", "sonic-3.6-2026-08-27")
    synth = CartesiaSynthesizer(
        voice=voice_id,
        voice_id=voice_id,
        model=model,
        language="en",
        sampling_rate=str(SAMPLE_RATE),
        use_mulaw=False,
        synthesizer_key=api_key,
        caching=False,
        task_manager_instance=types.SimpleNamespace(is_sequence_id_in_current_ids=lambda sid: True),
    )
    ws = await synth.establish_connection()
    if ws is None:
        raise RuntimeError("Could not connect to Cartesia — check CARTESIA_API_KEY in bolna/.env")
    synth.websocket = ws
    synth.websocket_ready.set()
    return synth


async def build_deepgram():
    synth = DeepgramSynthesizer(
        voice="Thalia",
        voice_id="thalia-en",
        model="aura-2",
        audio_format="linear16",
        sampling_rate=str(SAMPLE_RATE),
        use_mulaw=False,
        stream=True,
        synthesizer_key=os.environ["DEEPGRAM_AUTH_TOKEN"],
        caching=False,
        task_manager_instance=types.SimpleNamespace(is_sequence_id_in_current_ids=lambda sid: True),
    )
    ws = await synth.establish_connection()
    if ws is None:
        raise RuntimeError("Could not connect to Deepgram — check DEEPGRAM_AUTH_TOKEN in bolna/.env")
    synth.websocket = ws
    synth.websocket_ready.set()
    return synth


async def main():
    synths = {"cartesia": await build_cartesia(), "deepgram": await build_deepgram()}
    gens = {name: synth.generate() for name, synth in synths.items()}

    turn_id = 0
    for moment in MOMENTS:
        print(f"\n=== {moment['label']} (provider={moment['provider']}) ===")
        synth, gen = synths[moment["provider"]], gens[moment["provider"]]
        caller_line = moment["caller_line"]
        directive = detect_moment(caller_line)
        print(f"Caller: {caller_line!r} -> detect_moment() = {directive.mode}")

        # max_attempts=1: this run is a single, bounded verification (credits are limited) — no
        # automatic retries. A too-long render is reported, not silently re-tried.
        turn_id += 1
        before_audio = await render_turn(synth, gen, moment["before_text"], turn_id, directive=None, max_attempts=1)
        write_wav(OUT_DIR / f"{moment['label']}_before.wav", before_audio)
        print(f"before: {moment['before_text']!r} -> {len(before_audio)} bytes = {len(before_audio)/48000:.2f}s")

        # Mirrors task_manager.TaskManager._TaskManager__trigger_delivery_speed_adjustment:
        # triggered as soon as the caller's moment is detected, before any reply text exists, so a
        # provider that needs to reconnect for a new speed (Deepgram) overlaps that reconnect with
        # the LLM's own generation time instead of adding to the caller's first-word wait. A no-op
        # for Cartesia, which has no such method (its rate change applies per-message instead).
        ensure_speed = getattr(synth, "ensure_speed_for_directive", None)
        if ensure_speed:
            await ensure_speed(directive.to_dict())
            await asyncio.sleep(0.3)  # simulated LLM generation time the reconnect overlaps with

        turn_id += 1
        after_audio = await render_turn(synth, gen, moment["after_text"], turn_id, directive=directive, max_attempts=1)
        write_wav(OUT_DIR / f"{moment['label']}_after.wav", after_audio)
        print(
            f"after:  {moment['after_text']!r} -> {len(after_audio)} bytes = {len(after_audio)/48000:.2f}s "
            f"(directive={directive.to_dict()})"
        )

        if ensure_speed:
            await ensure_speed(None)  # revert to baseline for whatever comes next

    for name, gen in gens.items():
        await gen.aclose()
        await synths[name].cleanup()
    print(f"\nWrote WAV files to {OUT_DIR}")


if __name__ == "__main__":
    asyncio.run(main())

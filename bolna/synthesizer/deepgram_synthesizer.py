import asyncio
import copy
import json
import os
import time
import traceback
from collections import deque

import aiohttp
import websockets
from dotenv import load_dotenv

from .stream_synthesizer import StreamSynthesizer
from bolna.constants import DEEPGRAM_AURA_2_SPEED_MAX, DEEPGRAM_AURA_2_SPEED_MIN
from bolna.helpers.logger_config import configure_logger
from bolna.helpers.ssl_context import get_ssl_context
from bolna.helpers.utils import convert_audio_to_wav, create_ws_data_packet, resolve_deepgram_mip_opt_out
from bolna.memory.cache.inmemory_scalar_cache import InmemoryScalarCache

logger = configure_logger(__name__)
load_dotenv()
DEEPGRAM_HOST = os.getenv("DEEPGRAM_HOST", "api.deepgram.com")
DEEPGRAM_TTS_URL = f"https://{DEEPGRAM_HOST}/v1/speak"
DEEPGRAM_TTS_WS_URL = f"wss://{DEEPGRAM_HOST}/v1/speak"


class DeepgramSynthesizer(StreamSynthesizer):
    def __init__(
        self,
        voice_id,
        voice,
        audio_format="pcm",
        sampling_rate="8000",
        stream=False,
        buffer_size=400,
        caching=True,
        model="aura-zeus-en",
        speed=1.0,
        **kwargs,
    ):
        super().__init__(
            stream=stream,
            provider_name="deepgram",
            buffer_size=buffer_size,
            **kwargs,
        )
        self.voice = voice
        self.voice_id = voice_id
        self.sample_rate = str(sampling_rate)
        self.model = model
        self.api_key = kwargs.get("synthesizer_key") or os.getenv("DEEPGRAM_AUTH_TOKEN")

        self.use_mulaw = kwargs.get("use_mulaw", False)
        if self.use_mulaw or audio_format in ("pcm", "wav"):
            self.format = "mulaw"
        else:
            self.format = audio_format

        if len(self.model.split("-")) == 2:
            self.model = f"{self.model}-{self.voice_id}"
        self.speed = float(speed)
        self.supports_voice_controls = self.model.startswith("aura-2-")
        if self.supports_voice_controls and not DEEPGRAM_AURA_2_SPEED_MIN <= self.speed <= DEEPGRAM_AURA_2_SPEED_MAX:
            raise ValueError(
                f"Deepgram Aura-2 speed must be between {DEEPGRAM_AURA_2_SPEED_MIN} and {DEEPGRAM_AURA_2_SPEED_MAX}"
            )

        self.caching = caching
        if caching:
            self.cache = InmemoryScalarCache()

        self.run_id = kwargs.get("run_id")
        self.mip_opt_out = resolve_deepgram_mip_opt_out(kwargs.get("mip_opt_out"))
        # The speed this call was configured with; a directive-driven reconnect always has
        # somewhere neutral to return to once the directive's turn is over.
        self._base_speed = self.speed
        # The speed the *live* connection currently reflects — may lag self.speed by one
        # in-flight reconnect; see ensure_speed_for_directive.
        self._connected_speed = self.speed
        self.ws_url = self._build_ws_url()

        # Extra TTFB tracking for WS mode
        self.ws_send_time = None
        self.current_turn_ttfb = None

        # A detected caller-moment delivery directive (see bolna.helpers.delivery), or None.
        self._turn_delivery = None
        # Serializes reconnects (ensure_speed_for_directive and monitor_connection both dial
        # through this) so they cannot race and leak a socket — same pattern as ElevenLabs'
        # _connect_lock.
        self._connect_lock = asyncio.Lock()

    def _build_ws_url(self):
        url = f"{DEEPGRAM_TTS_WS_URL}?encoding={self.format}&sample_rate={self.sample_rate}&model={self.model}"
        if self.supports_voice_controls:
            url += f"&speed={self.speed}"
        if self.run_id:
            url += f"&tag={self.run_id}"
        if self.mip_opt_out:
            url += "&mip_opt_out=true"
        return url

    def get_sleep_time(self):
        return 0.01 if self.stream else super().get_sleep_time()

    # ------------------------------------------------------------------
    # StreamSynthesizer hooks
    # ------------------------------------------------------------------

    def _get_audio_format(self):
        return "mulaw" if self.use_mulaw else self.format

    def _sender_text(self, text):
        """Deepgram joins pieces exactly as sent, so restore the space dropped at each LLM cut."""
        return self.with_cut_space(text)

    def _on_push(self, meta_info, text):
        """Captures a detected caller-moment delivery directive (see bolna.helpers.delivery),
        re-read on every push so it stays current chunk to chunk. Deepgram's speed is a
        connection-level WS query parameter (not a per-message field like Cartesia's); rate_pct is
        rendered via a reconnect, but *not* from here — see ensure_speed_for_directive's docstring
        for why that has to be triggered earlier than this method runs. pitch_pct has no Deepgram
        equivalent and is silently ignored, the same graceful-degradation choice made for every
        provider. lead_pause_ms renders in _leading_silence_chunk below."""
        self._turn_delivery = meta_info.get("delivery")

    def _desired_speed(self, directive):
        """Target connection speed for `directive` (a DeliveryDirective.to_dict(), or None/falsy
        for a neutral turn — returns to this call's own configured baseline). Clamped to Aura-2's
        valid range. Unlike Cartesia, slowing Deepgram down showed no instability once decoupled
        from the (now-fixed) pause-generation bug — see task.md phase 8 — so both directions
        apply here, not just speeding up."""
        rate_pct = directive.get("rate_pct", 0) if directive else 0
        if not rate_pct:
            return self._base_speed
        target = self._base_speed * (1 + rate_pct / 100)
        return round(min(DEEPGRAM_AURA_2_SPEED_MAX, max(DEEPGRAM_AURA_2_SPEED_MIN, target)), 3)

    async def ensure_speed_for_directive(self, directive):
        """Reconnects onto a different speed when `directive` calls for one: rebuilds ws_url and
        closes the current connection, which the per-call monitor_connection() task (already
        running) reopens with the new URL. A no-op when the target speed already matches the live
        connection, or when this model has no speed parameter at all.

        Deliberately meant to be called *early* — at caller-moment detection
        (task_manager._handle_transcriber_output), before the LLM has even started generating a
        response — not from _on_push, which only runs once LLM text starts arriving. Reconnecting
        that late would add the reconnect's own latency to the first word the caller hears, which
        the assignment this was built for treats as a hard constraint; triggering it here instead
        overlaps the reconnect with the LLM's own generation time, so by the time there's text to
        synthesize the connection is normally already on the right speed.
        """
        if not self.supports_voice_controls:
            return
        target = self._desired_speed(directive)
        if target == self._connected_speed:
            return
        self._connected_speed = target
        self.speed = target
        self.ws_url = self._build_ws_url()
        await self.close_connection()
        # Dials back in immediately rather than leaving it to monitor_connection()'s own loop,
        # which only polls once a second — far too coarse for this: measured directly, that gap
        # alone added over a second to first-audio latency, which is exactly the regression this
        # whole feature exists to avoid. monitor_connection() is overridden below to dial through
        # the same lock, so the two can never race and leak a socket.
        await self._ensure_connection()

    async def _ensure_connection(self):
        """Reconnect if down, serialized so an explicit reconnect (ensure_speed_for_directive) and
        the background monitor_connection() loop below can never both dial at once."""
        async with self._connect_lock:
            if self.conversation_ended or self._is_ws_connected():
                return self._is_ws_connected()
            websocket = await self.establish_connection()
            if websocket is None:
                return False
            self.websocket = websocket
            self.websocket_ready.set()
            return True

    async def monitor_connection(self):
        """Overrides StreamSynthesizer's version to dial through _ensure_connection's lock, so it
        can't race ensure_speed_for_directive's own explicit reconnect."""
        consecutive_failures = 0
        while consecutive_failures < 3 and not self.conversation_ended:
            if not self._is_ws_connected():
                logger.info("Re-establishing Deepgram connection...")
                if await self._ensure_connection():
                    consecutive_failures = 0
                else:
                    consecutive_failures += 1
                    logger.warning(f"Deepgram connection failed (attempt {consecutive_failures}/3)")
                    if consecutive_failures >= 3:
                        logger.error("Max connection failures reached for Deepgram")
                        self.connection_error = self.connection_error or "Max connection failures reached"
                        break
            await asyncio.sleep(1)

    def _leading_silence_chunk(self):
        """A directive's lead_pause_ms, as real silence PCM samples. Not sent over this
        synthesizer's own WebSocket, and not yielded from generate(): called instead by
        task_manager.__listen_synthesizer once this synthesizer has already finished producing the
        turn's first real chunk — see cartesia_synthesizer.py's version of this method for the
        full history of why it lives here instead of inside this class's own receive loop. Scoped
        to the non-mulaw path, same as Cartesia."""
        turn_delivery = getattr(self, "_turn_delivery", None)
        if self.use_mulaw or not turn_delivery:
            return None
        pause_ms = turn_delivery.get("lead_pause_ms", 0)
        if not pause_ms:
            return None
        silence_samples = int(int(self.sample_rate) * pause_ms / 1000)
        return b"\x00\x00" * silence_samples

    # ------------------------------------------------------------------
    # Interruption
    # ------------------------------------------------------------------

    async def handle_interruption(self):
        try:
            ws = self.websocket
            if ws is not None and ws.state is websockets.protocol.State.OPEN:
                await ws.send(json.dumps({"type": "Clear"}))
                logger.info("Sent Clear message to Deepgram TTS WebSocket")
        except Exception as e:
            logger.error(f"Error handling interruption: {e}")

    # ------------------------------------------------------------------
    # sender / receiver
    # ------------------------------------------------------------------

    async def sender(self, text, sequence_id, end_of_llm_stream=False):
        try:
            if self.conversation_ended:
                return
            if not self.should_synthesize_response(sequence_id):
                logger.info(f"Not synthesizing: sequence_id {sequence_id} not current")
                await self.flush_synthesizer_stream()
                return

            await self._wait_for_ws()

            if text != "":
                if not self.should_synthesize_response(sequence_id):
                    logger.info(f"Not synthesizing (inner): sequence_id {sequence_id} not current")
                    await self.flush_synthesizer_stream()
                    return
                try:
                    if self.ws_send_time is None:
                        self.ws_send_time = time.perf_counter()
                        logger.info("Deepgram WS send first_text_sent")
                    await self._send_json({"type": "Speak", "text": text})
                except Exception as e:
                    logger.error(f"Error sending chunk to Deepgram: {e}")
                    self.connection_error = str(e)
                    return

            if end_of_llm_stream:
                self.last_text_sent = True
                try:
                    await self._send_json({"type": "Flush"})
                    logger.info("Sent Flush message to Deepgram TTS WebSocket")
                except Exception as e:
                    logger.error(f"Error sending Flush to Deepgram: {e}")
                    self.connection_error = str(e)

        except asyncio.CancelledError:
            logger.info("Deepgram sender task was cancelled.")
        except Exception as e:
            logger.error(f"Unexpected error in Deepgram sender: {e}")

    async def receiver(self):
        audio_chunk_count = 0
        not_connected_since = None
        while True:
            try:
                if self.conversation_ended:
                    return
                if not self._is_ws_connected():
                    if self.connection_error:
                        return
                    now = time.perf_counter()
                    if not_connected_since is None:
                        not_connected_since = now
                    elif now - not_connected_since > 30:
                        logger.error("Deepgram receiver: WebSocket never connected after 30s, giving up.")
                        self.connection_error = self.connection_error or "WebSocket never connected"
                        return
                    logger.info("Deepgram WebSocket is not connected, skipping receive.")
                    await asyncio.sleep(0.10)
                    continue
                else:
                    not_connected_since = None

                response = await self.websocket.recv()

                if isinstance(response, bytes):
                    audio_chunk_count += 1
                    if audio_chunk_count == 1 and self.ws_send_time is not None:
                        time_since_send = (time.perf_counter() - self.ws_send_time) * 1000
                        logger.info(f"Deepgram WS recv FIRST audio chunk time_since_send={time_since_send:.0f}ms")
                    yield response
                else:
                    try:
                        data = json.loads(response)
                        msg_type = data.get("type", "")
                        if msg_type == "Metadata":
                            logger.info(f"Deepgram TTS Metadata: request_id={data.get('request_id')}")
                        elif msg_type == "Flushed":
                            logger.info(f"Deepgram TTS Flushed: sequence_id={data.get('sequence_id')}")
                            audio_chunk_count = 0
                            yield b"\x00"
                        elif msg_type == "Cleared":
                            logger.info(f"Deepgram TTS Cleared: sequence_id={data.get('sequence_id')}")
                            audio_chunk_count = 0
                        elif msg_type == "Warning":
                            logger.info(f"Deepgram TTS Warning: {data.get('description')}")
                        else:
                            logger.info(f"Deepgram TTS response: {data}")
                    except json.JSONDecodeError:
                        logger.warning("Received unexpected non-JSON text response from Deepgram")

            except websockets.exceptions.ConnectionClosed:
                logger.info("Deepgram WebSocket connection closed")
                break
            except Exception as e:
                logger.error(f"Error in Deepgram receiver: {e}")
                traceback.print_exc()

    # ------------------------------------------------------------------
    # Connection
    # ------------------------------------------------------------------

    async def establish_connection(self):
        try:
            start_time = time.perf_counter()
            websocket = await asyncio.wait_for(
                websockets.connect(
                    self.ws_url,
                    additional_headers={"Authorization": f"Token {self.api_key}"},
                    ssl=get_ssl_context(self.ws_url),
                ),
                timeout=10.0,
            )
            if not self.connection_time:
                self.connection_time = round((time.perf_counter() - start_time) * 1000)
            logger.info(f"Connected to Deepgram TTS WebSocket: {self.ws_url}")
            return websocket
        except asyncio.TimeoutError:
            logger.error("Timeout while connecting to Deepgram TTS WebSocket")
            return None
        except websockets.exceptions.InvalidStatusCode as e:
            if e.status_code == 401:
                logger.error("Deepgram authentication failed: Invalid API key")
            elif e.status_code == 403:
                logger.error("Deepgram authentication failed: Access forbidden")
            else:
                logger.error(f"Deepgram WebSocket connection failed with status {e.status_code}: {e}")
            self.connection_error = str(e)
            return None
        except Exception as e:
            logger.error(f"Failed to connect to Deepgram TTS WebSocket: {e}")
            return None

    async def cleanup(self):
        """Send graceful Close before standard cleanup."""
        self.conversation_ended = True
        logger.info("Cleaning up Deepgram synthesizer tasks")

        if self.sender_task:
            try:
                self.sender_task.cancel()
                await self.sender_task
            except asyncio.CancelledError:
                logger.info("Deepgram sender task cancelled during cleanup.")
            except Exception as e:
                logger.warning(f"Error cancelling sender task: {e}")

        ws = self.websocket
        if ws:
            try:
                await ws.send(json.dumps({"type": "Close"}))
                logger.info("Sent Close message to Deepgram TTS WebSocket")
            except Exception as e:
                logger.error(f"Error sending Close message: {e}")
            try:
                await ws.close()
            except Exception as e:
                logger.error(f"Error closing WebSocket: {e}")

        self.websocket = None
        logger.info("Deepgram TTS WebSocket connection closed.")

    # ------------------------------------------------------------------
    # HTTP mode (non-streaming)
    # ------------------------------------------------------------------

    def _http_url(self):
        url = f"{DEEPGRAM_TTS_URL}?container=none&encoding={self.format}&sample_rate={self.sample_rate}&model={self.model}"
        if self.supports_voice_controls:
            url += f"&speed={self.speed}"
        if self.run_id:
            url += f"&tag={self.run_id}"
        if self.mip_opt_out:
            url += "&mip_opt_out=true"
        return url

    async def _generate_http(self, text):
        headers = {"Authorization": f"Token {self.api_key}", "Content-Type": "application/json"}
        url = self._http_url()
        logger.info(f"Sending deepgram request {url}")
        try:
            async with aiohttp.ClientSession() as session:
                async with session.post(url, headers=headers, json={"text": text}) as response:
                    if response.status == 200:
                        return await response.read()
                    else:
                        logger.info(f"Deepgram request status {response.status}")
                        return b"\x00"
        except Exception as e:
            logger.error(f"Deepgram HTTP error: {e}")

    async def synthesize(self, text):
        try:
            audio = await self._generate_http(text)
            if self.format == "mp3":
                audio = convert_audio_to_wav(audio, source_format="mp3")
            return audio
        except Exception as e:
            logger.error(f"Could not synthesize {e}")

    def _process_http_audio(self, audio):
        if self.format == "mp3":
            return convert_audio_to_wav(audio, source_format="mp3")
        return audio

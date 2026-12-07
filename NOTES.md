# NOTES.md

## 1. Scope and Design Decisions

I selected two contrasting scenarios from the assignment:

- **Moment A – Financial distress:** "I lost my job last month. I can't pay this week." The agent responds with a brief pause, slower speech, and a softer delivery.
- **Moment B – Caller in a hurry:** "I'm driving, make it quick." The agent responds with faster, concise speech and minimal pauses.

I prioritised these scenarios because they demonstrate how an agent can adapt its delivery without changing the underlying response-generation logic.

## 2. Architecture

The implementation follows a simple three-stage pipeline:

**Detection → Propagation → Rendering**

- **Detection:** `bolna/helpers/delivery.py` implements `detect_moment(text)`, a lightweight regex-based classifier that identifies caller intent and produces a structured `DeliveryDirective` containing delivery mode, speech rate, pitch, and lead-pause duration. This avoids an additional LLM call and its latency.
- **Propagation:** The directive travels through `meta_info["delivery"]`, attached in `task_manager._handle_llm_output`. This reuses the existing metadata mechanism rather than introducing another communication channel. Delivery instructions never enter LLM prompts, spoken text, or conversation history.
- **Rendering:** Each TTS provider translates the directive into its native audio controls.

**Provider-specific implementation:**
- **Azure:** Uses SSML prosody and a leading break. Implemented but not live-validated due to subscription limitations.
- **Cartesia:** Uses provider speed controls and PCM silence for the lead pause.
- **Deepgram:** Uses PCM silence for the pause and a connection-level speed change for genuine throughout-reply slowdown. Reconnection is triggered during caller-moment detection, overlapping with LLM generation to minimise first-audio latency.

The pause is queued by `task_manager.__listen_synthesizer` as a separate audio packet before the first real chunk, keeping pause generation outside the synthesizer's WebSocket receive loop.

## 3. Engineering Trade-offs and Edge Cases

I deliberately avoided adding another model call, buffering complete LLM responses, or building a generic speech orchestration layer.

| Decision | Reason |
|---|---|
| Regex-based detection | Low latency, predictable behaviour, and easy to test. |
| Existing metadata channel | Minimal changes to the existing pipeline. |
| Provider-specific rendering | Uses native capabilities instead of forcing a common abstraction. |
| First-chunk-only pause | Prevents pauses from repeating across streamed chunks. |
| Early Deepgram reconnect | Overlaps connection changes with LLM generation. |
| Separate PCM silence packet | Avoids destabilising live synthesis when generating silence inside the provider receive loop. |

**Important edge cases considered:**
- Streaming responses split at arbitrary text boundaries.
- Preventing delivery directives from leaking into spoken content or conversation history.
- Avoiding repeated pauses across chunks.
- Barge-in and interrupted turns, including downstream state cleanup.
- Concurrent Deepgram reconnects, serialized against the background connection monitor.
- Providers with different speech-control capabilities.
- Reconnect completion taking longer than LLM generation, which can still affect first-audio latency in unusually fast responses.

Interruption handling reuses the existing `sync_history` and `__cleanup_downstream_tasks` mechanisms. I also verified this using the actual `ConversationHistory` and `TaskManager.update_transcript_for_interruption` implementations rather than mocks.

## 4. Testing and Results

- Both scenarios were verified through live audio generation with Cartesia and Deepgram.
- Moment A produces genuinely slower speech, not just an introductory pause. The recording increased from 6.72s to 8.28s.
- Moment B demonstrates brisk delivery.
- Deepgram's full delivery directive achieved 354ms first-audio latency against a 386ms baseline in the measured comparison.
- Added delivery tests and an interrupted-turn demonstration artifact.
- Azure was implemented but not live-validated.

During testing, generating silence inside the synthesizer receive loop caused anomalous output on Cartesia and Deepgram. Moving silence generation to the task-manager audio queue resolved the issue in repeated live trials. The exact underlying provider behaviour remains unexplained.

## 5. Future Enhancements

- Replace regex detection with a lightweight intent classifier when scenario complexity grows.
- Add confidence thresholds and neutral fallback behaviour for ambiguous or conflicting signals.
- Extend delivery directives to support confusion, positive/negative news, Hinglish, and number-reading scenarios.
- Validate Azure live and investigate Cartesia's throughout-reply slowdown independently.
- Add latency, reconnect, and provider-failure metrics, alongside broader streaming and interruption tests.
- Evaluate adaptive delivery using caller feedback rather than relying exclusively on transcript-based detection.

The current implementation intentionally keeps the scope small: detect once, propagate through existing metadata, and render at the audio boundary. This provides an extensible foundation without adding unnecessary complexity.

## 6. Supporting Artifacts

- `examples/delivery_audio_out/` – before/after audio clips for both moments.
- `examples/delivery_audio_demo.py` – Regenerates the audio clips. Run `python examples/delivery_audio_demo.py` from `bolna/` (needs `CARTESIA_API_KEY` / `CARTESIA_VOICE_ID` / `DEEPGRAM_AUTH_TOKEN` in `.env`).
- `examples/interrupted_turn_artifact.txt` – Interrupted-turn verification.
- `examples/delivery_interrupted_turn_demo.py` – Reproduces the interruption demonstration. Run `python examples/delivery_interrupted_turn_demo.py` from `bolna/` (no credentials needed).
- Tests: Run `pytest -k delivery` from `bolna/`.

**AI assistance:** Claude Code was used for codebase exploration, implementation, and debugging. I reviewed the changes, provider documentation, and test results before accepting the implementation.
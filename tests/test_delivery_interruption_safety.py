"""A barge-in mid-directive-turn must not let bolna.helpers.delivery state outlive the turn it was
detected for.

turn_id only ever increases (InterruptionManager.turn_id is a simple counter), so a later,
unrelated turn can never key into an earlier turn's stale directive entry by accident — but a turn
cancelled by a barge-in before its reply ever reaches end_of_llm_stream (the only other place an
entry is cleared, see _handle_llm_output) would otherwise sit in _delivery_directives unused for
the rest of the call. __cleanup_downstream_tasks clears it outright, the same way it already drops
every other piece of in-flight per-turn state (staged history, regen-settle payload, ...).

Covers: cleanup clears every pending directive; cleanup with nothing pending does not raise; and an
end-to-end sequence — a directive-bearing turn barged into before it ever finishes, followed by a
genuinely new turn — never lets the new turn inherit anything from the interrupted one.
"""

import asyncio

import pytest
from unittest.mock import AsyncMock, MagicMock

from bolna.agent_manager.task_manager import TaskManager
from bolna.helpers.delivery import DeliveryDirective

CALM = DeliveryDirective(mode="calm", rate_pct=-15, pitch_pct=-5, lead_pause_ms=600, reason="caller distress signal")


@pytest.fixture(autouse=True)
def _patch_create_task(monkeypatch):
    # __cleanup_downstream_tasks restarts the output loop via asyncio.create_task, but the stub
    # tools below give it a MagicMock, not a real coroutine, to run; scheduling that would raise.
    # _handle_llm_output's own asyncio.create_task(self._synthesize(...)) call IS a real coroutine
    # (the stub's _synthesize is a real async def), so only a non-coroutine gets the stand-in.
    real_create_task = asyncio.create_task

    def _create_task(coro, *args, **kwargs):
        if asyncio.iscoroutine(coro):
            return real_create_task(coro, *args, **kwargs)
        return MagicMock()

    monkeypatch.setattr(asyncio, "create_task", _create_task)
    yield


def _make_task_manager(delivery_directives=None):
    tm = MagicMock()
    tm.tools = {"input": MagicMock(), "output": MagicMock(), "synthesizer": MagicMock()}
    tm.tools["input"].is_audio_being_played_to_user = MagicMock(return_value=False)
    tm.tools["input"].welcome_message_played = MagicMock(return_value=True)
    tm.tools["output"].handle_interruption = AsyncMock()
    tm.tools["synthesizer"].handle_interruption = AsyncMock()
    tm.tools["synthesizer"].flush_synthesizer_stream = AsyncMock()

    mem = MagicMock()
    mem.fetch_cleared_mark_event_data = MagicMock(return_value={})
    tm.mark_event_meta_data = mem

    tm._hangup_interruptible_window = False
    tm.regen_settle_armed = MagicMock(return_value=False)
    tm.regen_settle_payload = None
    tm.sync_history = AsyncMock()
    tm._drop_all_staged_assistant_history = MagicMock()
    tm.response_in_pipeline = False
    tm._synthesis_awaiting_first_audio = False
    tm.output_task = None
    tm.llm_task = None
    tm.eager_llm_task = None
    tm.first_message_task = None
    tm.synthesizer_tasks = []
    tm.buffered_output_queue = asyncio.Queue()
    tm._turn_audio_flushed = MagicMock()
    tm._delivery_directives = dict(delivery_directives or {})

    tm._TaskManager__cleanup_downstream_tasks = TaskManager._TaskManager__cleanup_downstream_tasks.__get__(
        tm, TaskManager
    )
    return tm


async def test_barge_in_clears_every_pending_delivery_directive():
    tm = _make_task_manager(delivery_directives={7: CALM, 8: CALM})
    await tm._TaskManager__cleanup_downstream_tasks()
    assert tm._delivery_directives == {}


async def test_barge_in_with_nothing_pending_does_not_raise():
    tm = _make_task_manager()
    await tm._TaskManager__cleanup_downstream_tasks()  # must not raise
    assert tm._delivery_directives == {}


async def test_a_turn_interrupted_before_end_of_stream_never_colors_the_next_turn():
    """Merges the __cleanup_downstream_tasks stub above with the attributes the synthesizer branch
    of _handle_llm_output touches (same pattern as test_llm_output_empty_eos.py and
    test_delivery_propagation.py), so both real methods can run against one object."""
    tm = _make_task_manager(delivery_directives={})
    tm.stream = True
    tm.turn_based_conversation = False
    tm._turn_eos_forwarded = False
    tm.turn_audio_flush_claims = 0
    tm.claim_turn_audio_flush = lambda: TaskManager.claim_turn_audio_flush(tm)
    tm.forwarded = []

    async def _synthesize(packet):
        tm.forwarded.append(packet)

    tm._synthesize = _synthesize

    # Turn 7 is detected as a calm moment and starts replying, but never reaches end_of_llm_stream.
    tm._delivery_directives[7] = CALM
    await TaskManager._handle_llm_output(
        tm, "synthesizer", "I'm really sorry to hear", False, {"request_id": "r", "sequence_id": 1, "turn_id": 7}
    )
    await asyncio.gather(*tm.synthesizer_tasks)
    assert tm.forwarded[0]["meta_info"]["delivery"] == CALM.to_dict()

    # The caller barges in before the turn finishes.
    await tm._TaskManager__cleanup_downstream_tasks()
    assert tm._delivery_directives == {}
    tm.synthesizer_tasks = []
    tm.forwarded = []

    # A genuinely new, unrelated turn follows.
    await TaskManager._handle_llm_output(
        tm, "synthesizer", "Your EMI is due on the 15th.", False, {"request_id": "r", "sequence_id": 2, "turn_id": 8}
    )
    await asyncio.gather(*tm.synthesizer_tasks)
    assert "delivery" not in tm.forwarded[0]["meta_info"]

"""_handle_llm_output must carry a detected delivery directive (see bolna.helpers.delivery) to the
synthesizer as meta_info["delivery"], on every chunk of the turn it belongs to, and never anywhere
else: not in the forwarded text itself, not in conversation_history, not in an LLM-bound message.

A neutral/undetected turn must come out byte-identical to today: no "delivery" key added at all.
"""

import asyncio

from bolna.agent_manager.task_manager import TaskManager
from bolna.helpers.delivery import DeliveryDirective
from bolna.llms.message_models import INTERNAL_MESSAGE_KEYS, strip_internal_keys

_CALM = DeliveryDirective(mode="calm", rate_pct=-15, pitch_pct=-5, lead_pause_ms=600, reason="caller distress signal")


class _Stub:
    """Just the attributes the synthesizer branch of _handle_llm_output touches."""


def _handler(directives=None):
    stub = _Stub()
    stub.stream = True
    stub.turn_based_conversation = False
    stub._turn_audio_flushed = asyncio.Event()
    stub.synthesizer_tasks = []
    stub._turn_eos_forwarded = False
    stub.turn_audio_flush_claims = 0
    stub.claim_turn_audio_flush = lambda: TaskManager.claim_turn_audio_flush(stub)
    stub._delivery_directives = dict(directives or {})
    stub.forwarded = []

    async def _synthesize(packet):
        stub.forwarded.append(packet)

    stub._synthesize = _synthesize
    return stub


async def push(stub, text, turn_id, end_of_llm_stream):
    meta = {"request_id": "r", "sequence_id": 1, "turn_id": turn_id}
    if end_of_llm_stream:
        meta["end_of_llm_stream"] = True
    await TaskManager._handle_llm_output(stub, "synthesizer", text, False, meta)
    await asyncio.gather(*stub.synthesizer_tasks)
    stub.synthesizer_tasks.clear()


async def test_a_detected_turn_carries_the_directive_to_the_synthesizer():
    stub = _handler(directives={7: _CALM})
    await push(stub, "I understand.", turn_id=7, end_of_llm_stream=True)
    assert stub.forwarded[0]["meta_info"]["delivery"] == _CALM.to_dict()


async def test_the_directive_rides_every_chunk_of_its_turn_not_just_the_first():
    stub = _handler(directives={7: _CALM})
    await push(stub, "I'm really sorry to hear that.", turn_id=7, end_of_llm_stream=False)
    await push(stub, " There's no pressure to sort it out today.", turn_id=7, end_of_llm_stream=True)
    assert all(p["meta_info"]["delivery"] == _CALM.to_dict() for p in stub.forwarded)
    assert len(stub.forwarded) == 2


async def test_the_directive_is_cleared_once_its_turn_ends():
    stub = _handler(directives={7: _CALM})
    await push(stub, "Okay.", turn_id=7, end_of_llm_stream=True)
    assert 7 not in stub._delivery_directives


async def test_a_later_unrelated_turn_never_inherits_a_prior_directive():
    stub = _handler(directives={7: _CALM})
    await push(stub, "Okay.", turn_id=7, end_of_llm_stream=True)
    await push(stub, "Your EMI is due on the 15th.", turn_id=8, end_of_llm_stream=True)
    assert "delivery" not in stub.forwarded[-1]["meta_info"]


async def test_a_neutral_turn_adds_no_delivery_key_at_all():
    stub = _handler(directives={})
    await push(stub, "Your EMI is due on the 15th.", turn_id=3, end_of_llm_stream=True)
    assert "delivery" not in stub.forwarded[0]["meta_info"]


def test_delivery_is_denylisted_from_llm_bound_messages():
    assert "delivery" in INTERNAL_MESSAGE_KEYS
    messages = [{"role": "assistant", "content": "hi", "delivery": _CALM.to_dict()}]
    assert strip_internal_keys(messages) == [{"role": "assistant", "content": "hi"}]

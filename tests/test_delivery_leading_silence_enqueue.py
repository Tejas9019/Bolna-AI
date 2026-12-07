"""TaskManager.__enqueue_leading_silence_if_any: a detected delivery directive's lead-in pause
(bolna.helpers.delivery) is queued as its own already-complete audio packet, ahead of a turn's
first real chunk, by calling the synthesizer's optional _leading_silence_chunk() hook directly —
never by anything inside the synthesizer's own generate()/WebSocket receive loop (see task.md
phase 7 for why: two earlier in-loop variants each reproducibly destabilized live generation for
some inputs on two unrelated providers).
"""

from unittest.mock import MagicMock

from bolna.agent_manager.task_manager import TaskManager

_METHOD = TaskManager._TaskManager__enqueue_leading_silence_if_any


def _tm():
    tm = MagicMock()
    tm._TaskManager__enqueue_synthesized = MagicMock()
    return tm


def test_a_provider_with_no_leading_silence_hook_is_untouched():
    """Azure, which renders its pause via real SSML, has no _leading_silence_chunk at all."""
    tm = _tm()
    tm.tools = {"synthesizer": object()}  # no _leading_silence_chunk attribute
    meta_info = {"is_first_chunk": True, "turn_id": 7}

    _METHOD(tm, meta_info)

    tm._TaskManager__enqueue_synthesized.assert_not_called()
    assert meta_info["is_first_chunk"] is True


def test_a_neutral_turn_with_no_pause_is_untouched():
    tm = _tm()
    tm.tools = {"synthesizer": MagicMock(_leading_silence_chunk=MagicMock(return_value=None))}
    meta_info = {"is_first_chunk": True, "turn_id": 7}

    _METHOD(tm, meta_info)

    tm._TaskManager__enqueue_synthesized.assert_not_called()
    assert meta_info["is_first_chunk"] is True


def test_a_directive_with_a_pause_is_queued_as_its_own_packet_first():
    tm = _tm()
    tm.tools = {"synthesizer": MagicMock(_leading_silence_chunk=MagicMock(return_value=b"\x00\x00\x00\x00"))}
    meta_info = {"is_first_chunk": True, "turn_id": 7, "text": "hello", "sequence_id": 1}

    _METHOD(tm, meta_info)

    tm._TaskManager__enqueue_synthesized.assert_called_once()
    (queued_message,), _ = tm._TaskManager__enqueue_synthesized.call_args
    assert queued_message["data"] == b"\x00\x00\x00\x00"
    assert queued_message["meta_info"]["text"] == ""
    assert queued_message["meta_info"]["text_synthesized"] == ""
    assert queued_message["meta_info"]["is_leading_silence"] is True
    assert queued_message["meta_info"]["sequence_id"] == 1  # carried over from the real chunk's meta
    assert "mark_id" in queued_message["meta_info"]


def test_the_real_chunks_meta_info_no_longer_claims_is_first_chunk_after_the_pause_is_queued():
    tm = _tm()
    tm.tools = {"synthesizer": MagicMock(_leading_silence_chunk=MagicMock(return_value=b"\x00\x00"))}
    meta_info = {"is_first_chunk": True, "turn_id": 7}

    _METHOD(tm, meta_info)

    assert meta_info["is_first_chunk"] is False


def test_two_calls_get_two_distinct_mark_ids():
    tm = _tm()
    tm.tools = {"synthesizer": MagicMock(_leading_silence_chunk=MagicMock(return_value=b"\x00\x00"))}

    _METHOD(tm, {"is_first_chunk": True, "turn_id": 7})
    _METHOD(tm, {"is_first_chunk": True, "turn_id": 8})

    (first,), _ = tm._TaskManager__enqueue_synthesized.call_args_list[0]
    (second,), _ = tm._TaskManager__enqueue_synthesized.call_args_list[1]
    assert first["meta_info"]["mark_id"] != second["meta_info"]["mark_id"]

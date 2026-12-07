"""Produces the "one interrupted turn, as text" artifact the brief asks for: what the LLM wrote,
what the voice was sent, what history kept, and what the transcript shows — using the real
bolna.helpers.conversation_history.ConversationHistory class and the real (if self-less)
TaskManager.update_transcript_for_interruption, not a hand-written stand-in for either.

No network, no API key: this is pure text/data-structure manipulation. The barge-in cut point
below is chosen for the demo; a real call gets it from telephony playback marks (see
TaskManager.sync_history), which tests/test_delivery_interruption_safety.py already covers.

Run: python examples/delivery_interrupted_turn_demo.py
"""

from bolna.agent_manager.task_manager import TaskManager
from bolna.helpers.conversation_history import ConversationHistory
from bolna.helpers.delivery import detect_moment

CALLER_LINE = "I lost my job last month. I can't pay this week."
LLM_TEXT = (
    "I'm really sorry to hear that. There's no pressure to sort it out today. "
    "I can check whether we can move the date."
)
# The caller barges in partway through synthesis — cut off before the agent finishes.
HEARD_TEXT = "I'm really sorry to hear that. There's no pressure to sort it out"

BUFFER_SIZE = 40  # matches bolna.llms.llm.BaseLLM's default streaming buffer size


def chunk_like_llm_stream(text, buffer_size=BUFFER_SIZE):
    """Mirrors bolna.llms.openai_base's streaming buffer, same helper as delivery_audio_demo.py."""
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


def main():
    directive = detect_moment(CALLER_LINE)
    chunks = chunk_like_llm_stream(LLM_TEXT)

    history = ConversationHistory()
    history.append_user(CALLER_LINE, asr_turn_id=7)
    history.append_assistant(LLM_TEXT, turn_id=7, response_uid="resp-1")

    print("=== What the LLM wrote ===")
    print(repr(LLM_TEXT))

    print("\n=== What the voice was sent (chunks, each tagged with the detected directive) ===")
    for i, chunk in enumerate(chunks):
        tag = f"meta_info['delivery'] = {directive.to_dict()}" if directive.mode != "neutral" else "no directive"
        print(f"  chunk[{i}] = {chunk!r}  ({tag})")
    print(f"\nCaller barges in; actually heard: {HEARD_TEXT!r}")

    # Same call shape as the real TaskManager: conversation_history.sync_response_after_interruption(
    #   response_uid, response_heard, self.update_transcript_for_interruption) — bound here to a
    # throwaway instance since the method body never touches self (verified by reading it).
    update_fn = TaskManager.update_transcript_for_interruption.__get__(object(), TaskManager)
    trimmed = update_fn(LLM_TEXT, HEARD_TEXT)
    history.sync_response_after_interruption("resp-1", trimmed, update_fn)

    print("\n=== What history kept (post-interruption trim) ===")
    for message in history.messages:
        readable = {**message, "role": message["role"].value}
        print(f"  {readable}")

    print("\n=== What the transcript shows ===")
    for message in history.messages:
        print(f"  {message.get('role').value}: {message.get('content')}")

    assert all("delivery" not in m for m in history.messages), "a directive must never reach history"
    print("\n(confirmed: no 'delivery' key anywhere in history or the transcript above)")


if __name__ == "__main__":
    main()

"""TaskManager.__trigger_delivery_speed_adjustment: kicks off a synthesizer's speed reconnect (if
it has one) at caller-moment detection time — before the LLM has even started generating a
response — not later once LLM text arrives, so the reconnect (needed by Deepgram; a no-op for
every other provider) overlaps with LLM generation time instead of adding to the caller's
first-word wait. See DeepgramSynthesizer.ensure_speed_for_directive's docstring for the full
reasoning this depends on.
"""

import asyncio
from unittest.mock import AsyncMock, MagicMock

from bolna.agent_manager.task_manager import TaskManager
from bolna.helpers.delivery import NEUTRAL, DeliveryDirective

_METHOD = TaskManager._TaskManager__trigger_delivery_speed_adjustment

CALM = DeliveryDirective(mode="calm", rate_pct=-15, pitch_pct=-5, lead_pause_ms=600, reason="caller distress signal")


def _tm():
    return MagicMock()


async def test_a_provider_with_no_speed_hook_is_untouched():
    """Azure, Cartesia, and every HTTP-only provider have no ensure_speed_for_directive at all."""
    tm = _tm()
    tm.tools = {"synthesizer": object()}

    _METHOD(tm, CALM)
    await asyncio.sleep(0)  # would surface an AttributeError from a stray scheduled task, if any


async def test_a_directive_schedules_the_synthesizers_reconnect_with_the_right_payload():
    tm = _tm()
    ensure_speed = AsyncMock()
    tm.tools = {"synthesizer": MagicMock(ensure_speed_for_directive=ensure_speed)}

    _METHOD(tm, CALM)
    await asyncio.sleep(0)

    ensure_speed.assert_called_once_with(CALM.to_dict())


async def test_a_neutral_turn_still_triggers_the_hook_so_speed_can_revert():
    tm = _tm()
    ensure_speed = AsyncMock()
    tm.tools = {"synthesizer": MagicMock(ensure_speed_for_directive=ensure_speed)}

    _METHOD(tm, NEUTRAL)
    await asyncio.sleep(0)

    ensure_speed.assert_called_once_with(NEUTRAL.to_dict())

"""Tests for bolna.helpers.delivery.detect_moment: pure classification of a caller's final
transcript into a DeliveryDirective, with no model call and no I/O.

Covers: the two in-scope moments (distress -> calm, hurry -> brisk), the neutral default,
empty/blank input, and distress winning when both patterns match one turn.
"""

from bolna.helpers.delivery import NEUTRAL, detect_moment


def test_financial_distress_is_calm():
    directive = detect_moment("I lost my job last month. I can't pay this week.")
    assert directive.mode == "calm"
    assert directive.rate_pct < 0
    assert directive.lead_pause_ms > 0


def test_hurry_is_brisk():
    directive = detect_moment("I'm driving, make it quick.")
    assert directive.mode == "brisk"
    assert directive.rate_pct > 0
    assert directive.lead_pause_ms == 0


def test_ordinary_turn_is_neutral():
    assert detect_moment("Yes, I'd like to pay by UPI please.") == NEUTRAL


def test_blank_and_empty_input_is_neutral():
    assert detect_moment("") == NEUTRAL
    assert detect_moment("   ") == NEUTRAL
    assert detect_moment(None) == NEUTRAL


def test_distress_wins_when_both_signals_appear_in_one_turn():
    directive = detect_moment("I'm driving and I just lost my job, can't pay this week.")
    assert directive.mode == "calm"


def test_case_and_punctuation_insensitive():
    assert detect_moment("I CAN'T AFFORD this right now!!").mode == "calm"
    assert detect_moment("no time, real quick please").mode == "brisk"

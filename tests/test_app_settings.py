"""The model changes a setting of the phone app itself.

The phone holds no model, so the decision is made on the laptop and handed back inside the
tool step, which the app applies and re-renders. These tests pin the two halves of that
contract: the keys and values the app knows how to apply, and the refusals that keep a model
from inventing a setting that would break the screen.
"""

import importlib.util
import pathlib

ROOT = pathlib.Path(__file__).resolve().parents[1]


def load():
    spec = importlib.util.spec_from_file_location(
        "peacock_bridge_app_setting", ROOT / "bridge" / "peacock_bridge.py"
    )
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_the_allow_list_is_exactly_what_the_app_can_apply():
    m = load()
    assert sorted(m.APP_SETTINGS) == [
        "font_scale",
        "notifications",
        "reply_style",
    ]


def test_a_larger_font_is_accepted_and_normalised():
    m = load()
    ok, value = m.app_setting_value("font_scale", "1.3")
    assert ok, value
    assert value == "1.3"
    ok, value = m.app_setting_value("font_scale", "1")
    assert ok and value == "1"


def test_a_font_outside_the_range_is_refused():
    m = load()
    for bad in ("0.1", "3", "-1", "big", ""):
        ok, why = m.app_setting_value("font_scale", bad)
        assert not ok, bad
        assert "font_scale" in why


def test_the_switches_take_only_their_two_values():
    m = load()
    assert m.app_setting_value("notifications", "off") == (True, "off")
    assert m.app_setting_value("reply_style", "brief") == (True, "brief")
    for key, bad in (("reply_style", "poetic"), ("notifications", "maybe")):
        ok, why = m.app_setting_value(key, bad)
        assert not ok, (key, bad)
        assert key in why


def test_an_unknown_setting_is_refused_with_the_list():
    m = load()
    ok, why = m.app_setting_value("theme", "light")
    assert not ok
    assert "font_scale" in why


def test_the_tool_runs_and_reports_what_it_changed():
    m = load()
    m.agents_stopped = lambda: False
    out = m._agent_run_tool("app_setting", {"set": "font_scale", "value": "1.3"})
    assert out.startswith("done:"), out
    assert "1.3" in out


def test_a_bad_value_comes_back_as_an_error_not_a_change():
    m = load()
    m.agents_stopped = lambda: False
    out = m._agent_run_tool("app_setting", {"set": "font_scale", "value": "9"})
    assert out.startswith("error:"), out


def test_the_sentence_he_would_type_actually_routes():
    """These are the words he uses; the router answers them without the model."""
    m = load()
    cases = {
        "كبر الخط": ("font_scale", "1.3"),
        "صغّر الخط": ("font_scale", "1"),
        "قفل الإشعارات": ("notifications", "off"),
        "افتح الإشعارات": ("notifications", "on"),
        "خلي الردود أقصّر": ("reply_style", "brief"),
        "الردود طويلة تاني": ("reply_style", "normal"),
    }
    for said, (key, value) in cases.items():
        out = m._deterministic_app_setting(said)
        assert out is not None, said
        step = out["steps"][0]
        assert step["tool"] == "app_setting"
        assert step["args"] == {"set": key, "value": value}, (said, step)
        assert out["reply"].strip(), said


def test_an_ordinary_request_is_not_a_setting():
    m = load()
    for said in ("اقرأ الملف ده", "ازيك", "اعمل ملف وورد", ""):
        assert m._deterministic_app_setting(said) is None, said

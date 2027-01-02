"""Model router: fast 7B for simple work, heavy 12B for complex work.

One identity (Peacock Mythos 4.5) either way; the choice is internal.
Pure functions only, so routing is unit-testable without a model.
"""
import re

FAST = "fast"
HEAVY = "heavy"

# Labels that are always heavy: project slices, ecosystem tasks and the
# cognitive runtime's DEEP/EXTENDED planning/repair work.
_HEAVY_LABEL = re.compile(r"^(project|eco|cognitive|deep|extended)[:\-]", re.I)
# Labels that are always fast: short summaries / routing / classification.
_FAST_LABEL = re.compile(r"^(summary|summarize|route|classify|title)[:\-]", re.I)

_HEAVY_WORDS = re.compile(
    r"برمج|كود|تطبيق كامل|موقع كامل|ابني|ابنِ|صمم|معماري|راجع|صلح|أصلح|"
    r"خطط|خطة|بحث عميق|حلل بعمق|هندسة عكسية|فك التطبيق|ديبج|"
    r"\b(code|coding|program|build (an?|the) (app|website|system)|architect|"
    r"refactor|debug|deep research|plan|review|fix the|implement)\b",
    re.I,
)
_FAST_WORDS = re.compile(
    r"افحص|شوف|هات|اعرض|لخص|ملخص|مواعيد|رسائل|ملفات|ريبو|مستودع|"
    r"جيميل|درايف|تقويم|حالة|مين|ايه|إيه|ازاي|إزاي|"
    r"\b(check|show|list|summar|github|gmail|drive|calendar|status|what|who|how)\b",
    re.I,
)


def _last_user_text(messages):
    if not isinstance(messages, list):
        return ""
    for m in reversed(messages):
        if isinstance(m, dict) and m.get("role") == "user":
            c = m.get("content")
            if isinstance(c, str):
                return c
            if isinstance(c, list):
                return " ".join(
                    str(x.get("text", "")) for x in c if isinstance(x, dict)
                )
            return ""
    return ""


def route(messages, max_tokens=0, label=""):
    """Return (FAST|HEAVY, reason). Conservative: doubt goes heavy,
    except plain short chat which is exactly what the fast model is for."""
    label = str(label or "")
    if _HEAVY_LABEL.search(label):
        return HEAVY, "label-heavy"
    if _FAST_LABEL.search(label):
        return FAST, "label-fast"
    text = _last_user_text(messages)
    # Long context / long requested output = heavy model territory.
    total_chars = 0
    if isinstance(messages, list):
        for m in messages:
            if isinstance(m, dict) and isinstance(m.get("content"), str):
                total_chars += len(m["content"])
    if total_chars > 14000:
        return HEAVY, "long-context"
    if max_tokens and int(max_tokens) > 1200:
        return HEAVY, "long-output"
    if _HEAVY_WORDS.search(text):
        return HEAVY, "heavy-request"
    if len(text) > 1200:
        return HEAVY, "long-request"
    if _FAST_WORDS.search(text) or len(text) <= 600:
        return FAST, "simple-request"
    return HEAVY, "default-heavy"

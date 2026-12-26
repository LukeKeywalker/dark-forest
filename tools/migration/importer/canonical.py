"""Canonical JSON encoding with Python-parity to `wire/.../ingest/ProducerJson.scala`.

Contract (ProducerJson doc comment, contract §3.5): every object's keys sorted by code
point; optional parts only when present; numbers via the pinned renderer semantics —
integral doubles render in INTEGER form; fractional doubles via shortest round-trippable
rendering; non-finite and unsafe integers are REFUSED (fail closed), never masked.

Known bounded divergence (documented in importer.md §Risks): ujson's fractional-double
rendering is the shortest round-trippable decimal; Python's `repr(float)` is also the
shortest round-trippable form but may choose scientific notation at extreme magnitudes
that the synthetic fixture range (Unix-second epoch clocks) never reaches. The importer
FAILS CLOSED instead of guessing when a fractional value would render with an exponent.
"""

import json
import math

from errors import ImporterError

# StrictJson.UnsafeWholeDoubleBound parity: integral doubles with |d| >= 2^53 are unsafe.
_UNSAFE = 2 ** 53


def num(value) -> str:
    """Render a number the canonical way. Accepts int or float only (bool refused)."""
    if isinstance(value, bool):
        raise ImporterError("transform-error", "boolean is not a number")
    if isinstance(value, int):
        if abs(value) >= _UNSAFE:
            raise ImporterError("transform-error", "unsafe integral value in canonical encode")
        return str(value)
    if not isinstance(value, float):
        raise ImporterError("transform-error", "non-numeric value in canonical encode")
    if math.isnan(value) or math.isinf(value):
        raise ImporterError("transform-error", "non-finite number in canonical encode")
    if value.is_integer():  # integral double -> INTEGER form (ujson parity)
        if abs(value) >= _UNSAFE:
            raise ImporterError("transform-error", "unsafe integral value in canonical encode")
        return str(int(value))
    text = repr(value)
    if "e" in text or "E" in text or "n" in text:  # exponent/inf/nan forms are out of range
        raise ImporterError("transform-error", "fractional value outside the canonical render range")
    return text


def _esc(s: str) -> str:
    """JSON-escape a string the canonical way (compact, raw UTF-8, control chars escaped).

    json.dumps with ensure_ascii=False matches ujson for the ASCII + BMP synthetic range;
    ujson escapes the same C0 control set. Surrogates are refused (fail closed).
    """
    if any(0xD800 <= ord(ch) <= 0xDFFF for ch in s):
        raise ImporterError("transform-error", "surrogate code point in canonical encode")
    return json.dumps(s, ensure_ascii=False)


def dumps(obj) -> str:
    """Canonical compact JSON: sorted keys, compact separators, raw UTF-8 strings.

    Containers must already contain canonical primitives (str/int/float via num()/bool/
    None/list/dict). Numbers embedded as raw int/float are rendered through `num`.
    """
    return json.dumps(
        _canon(obj),
        ensure_ascii=False,
        separators=(",", ":"),
        sort_keys=True,
    )


def _canon(obj):
    if obj is None or isinstance(obj, bool) or isinstance(obj, str):
        return obj
    if isinstance(obj, int):
        # Bound-check integrals; floats go through num() rendering below.
        if abs(obj) >= _UNSAFE:
            raise ImporterError("transform-error", "unsafe integral value in canonical encode")
        return obj
    if isinstance(obj, float):
        # Render via num() by round-tripping the canonical text (json cannot hold custom
        # number renderings, so fractional floats are pre-validated and re-parsed).
        text = num(obj)
        return json.loads(text)
    if isinstance(obj, list):
        return [_canon(v) for v in obj]
    if isinstance(obj, dict):
        return {_canon(k): _canon(v) for k, v in obj.items()}
    raise ImporterError("transform-error", "unrepresentable value in canonical encode")


def dumps_sorted_pairs(pairs) -> str:
    """Encode an iterable of (key, already-encoded-json-string) pairs with sorted keys.

    Used where a value must keep its exact pre-encoded rendering (e.g. num() output).
    Mirrors ProducerJson.sortedPairs + ujson render.
    """
    items = sorted(pairs, key=lambda kv: kv[0])
    parts = []
    for key, encoded in items:
        parts.append(_esc(key) + ":" + encoded)
    return "{" + ",".join(parts) + "}"

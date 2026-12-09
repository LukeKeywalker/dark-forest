"""Translate terminal runtime errors into the dashboard's bounded public vocabulary."""

import json
import re
from datetime import datetime, timedelta, timezone

REASONS = {
    "five_hour_limit": "The provider’s five-hour usage limit was reached.",
    "weekly_limit": "The provider’s weekly usage limit was reached.",
    "usage_limit": "The provider’s usage quota or credit balance was exhausted.",
    "rate_limit": "The provider rate-limited the request.",
    "billing": "The provider reported a billing issue.",
    "account_on_hold": "The provider has placed the account on hold.",
    "budget": "The run reached its configured spending limit.",
    "iteration_limit": "The run reached its configured iteration limit.",
    "context_limit": "The request exceeded the model’s context window.",
    "output_limit": "The model reached its output token limit.",
    "timeout": "The request timed out.",
    "startup_timeout": "The agent timed out during startup.",
    "idle_timeout": "The agent timed out while waiting for activity.",
    "connection": "The agent connection closed before the turn finished.",
    "connection_error": "The agent could not connect to the service.",
    "auth": "Authentication or access to the provider failed.",
    "policy": "The provider declined the request under its usage policy.",
    "config": "The agent or provider reported a configuration error.",
    "provider": "The provider reported a service error.",
    "transient": "The service reported a temporary failure.",
    "internal": "OpenHands reported an internal error.",
    "process_exit": "The agent process exited before the turn finished.",
    "process_terminated": "The agent process was terminated before the turn finished.",
    "prompt_error": "The agent reported an error while processing the prompt.",
    "unknown": "OpenHands reported a failure without a specific cause.",
}
PROVIDER_LIMITS = {"five_hour_limit", "weekly_limit", "usage_limit", "rate_limit"}

# SDK codes apply even if an exception message mentions a different error.
NATIVE = {
    "MaxBudgetReached": "budget",
    "MaxIterationsReached": "iteration_limit",
    "LLMContextWindowExceedError": "context_limit",
    "LLMRateLimitError": "rate_limit",
    "ACPStartupTimeout": "startup_timeout",
    "LLMTimeoutError": "timeout",
    "MCPTimeoutError": "timeout",
    "TimeoutError": "timeout",
    "ConnectTimeout": "timeout",
    "ReadTimeout": "timeout",
    "APITimeoutError": "timeout",
    "ConnectionError": "connection_error",
    "ConnectionRefusedError": "connection_error",
    "ConnectError": "connection_error",
    "APIConnectionError": "connection_error",
    "ConnectionResetError": "connection",
    "BrokenPipeError": "connection",
    "LLMAuthenticationError": "auth",
    "ACPAuthRequired": "auth",
    "UsagePolicyRefusal": "policy",
    "ACPSpawnError": "config",
    "LLMServiceUnavailableError": "provider",
}
PROVIDER = {
    "usage_limit_reached": "usage_limit", "quota_exhausted": "usage_limit",
    "insufficient_quota": "usage_limit", "billing_error": "billing",
    "rate_limit": "rate_limit", "rate_limited": "rate_limit",
    "rate_limit_error": "rate_limit", "rate_limit_exceeded": "rate_limit",
    "budget_exhausted": "budget", "error_max_budget_usd": "budget",
    "error_max_turns": "iteration_limit", "max_output_tokens": "output_limit",
    "context_length_exceeded": "context_limit", "context_window_exceeded": "context_limit",
    "request_timeout": "timeout", "upstream_timeout": "timeout", "timeout": "timeout",
    "transport_lost": "connection", "connection_error": "connection_error",
    "econnreset": "connection", "econnrefused": "connection_error",
    "etimedout": "timeout", "worker_shutdown": "process_terminated",
    "authentication_failed": "auth", "invalid_api_key": "auth",
    "oauth_org_not_allowed": "auth", "account_on_hold": "account_on_hold",
    "model_not_found": "config", "invalid_request": "config",
    "bad_gateway": "provider", "overloaded": "provider", "overloaded_error": "provider",
    "server_error": "provider", "api_error": "provider",
}
CLASSIFICATION = {
    "quota": "usage_limit", "rate_limit": "rate_limit", "auth": "auth",
    "config": "config", "internal": "internal", "transient": "transient",
}

IDLE_TIMEOUT = re.compile(
    r"ACP prompt timed out after [0-9]+s with no activity from the agent\. "
    r"The agent may have stalled, or it may have completed its work but the response was not received\."
)
USAGE_WINDOW = re.compile(
    r"\b(?:you(?:['’]ve| have) (?:hit|reached) your|you (?:hit|reached) your|"
    r"(?:exceeded|reached) (?:your|the)) "
    r"(?:(?:plan|account|session|claude) )?"
    r"(?:(5[- ]hour|five[- ]hour|weekly|daily|session) (?:usage )?limit|usage limit|limit(?=\s*(?:[.·•]|$)))\b",
    re.I,
)
RESET_CLOCK = re.compile(
    r"\bresets? (?:at )?(\d{1,2}):(\d{2})\s*(am|pm)\s*\(UTC\)", re.I
)


def _result(code):
    return {"failure_code": code, "failure_reason": REASONS[code]}


def _usage(text, t):
    match = USAGE_WINDOW.search(text)
    if not match:
        return None
    window = (match[1] or "").lower()
    code = "five_hour_limit" if window.startswith(("5", "five")) else (
        "weekly_limit" if window == "weekly" else "usage_limit"
    )
    result = _result(code)
    # A clock with no date is unambiguous inside a rolling five-hour window.
    # Longer windows may reset days later, so require a date to present those.
    clock = RESET_CLOCK.match(text[match.end():].lstrip(" .·•—-,;:")) if code == "five_hour_limit" else None
    if clock and 1 <= int(clock[1]) <= 12 and int(clock[2]) < 60:
        try:
            observed = datetime.fromtimestamp(t, timezone.utc)
        except (OverflowError, OSError, TypeError, ValueError):
            return result
        hour = int(clock[1]) % 12 + (12 if clock[3].lower() == "pm" else 0)
        reset = observed.replace(hour=hour, minute=int(clock[2]), second=0, microsecond=0)
        if reset < observed.replace(second=0, microsecond=0):
            reset += timedelta(days=1)
        if observed <= reset <= observed + timedelta(hours=5, minutes=1):
            result["reset_at"] = int(reset.timestamp())
    return result


def _text_code(text):
    clean = " ".join(text.casefold().split()).removesuffix(".")
    if clean == "limit reached":
        return "usage_limit"
    if re.fullmatch(r"(?:the )?connection (?:(?:is|was|has|has been) )?closed", clean):
        return "connection"
    if re.search(r"""["'](?:type|code)["']\s*:\s*["']insufficient_quota["']""", clean):
        return "usage_limit"
    if re.search(r"\b(?:insufficient (?:quota|credits|balance)|out of (?:extra )?usage credits|"
                 r"you exceeded your current quota|"
                 r"usage limit (?:has been )?(?:reached|exceeded)|quota (?:has been )?(?:exceeded|exhausted))\b", clean):
        return "usage_limit"
    if re.fullmatch(r"(?:(?:api |request |connection |upstream )?(?:timed out|timeout)|"
                    r"(?:request|connection) timed out after [0-9.]+(?:s| seconds))", clean):
        return "timeout"
    if re.fullmatch(r"(?:connection (?:error|refused)|(?:could not|cannot|failed to) connect|"
                    r"network error|socket hang up)", clean):
        return "connection_error"
    if re.match(r"^(?:rate limit(?:ed| exceeded| reached| error)?|too many requests)(?:[.:]|$)", clean):
        return "rate_limit"
    if re.match(r"^(?:(?:api error|http(?: error)?|error code|status code):?\s*)?429(?:\s|$|:)", clean):
        return "rate_limit"
    return PROVIDER.get(clean)


def _decode_detail(value):
    """Recover the SDK's '[-32603] message: {JSON data}' representation."""
    if not isinstance(value, str):
        return None
    value = value[:8192].strip()
    match = re.match(r"^\[(-?\d{1,8})\]\s*", value)
    if not match:
        return {"message": value}
    message = value[match.end():]
    result = {"code": int(match[1]), "message": message}
    if ": {" in message:
        start = message.index(": {")
        try:
            data = json.loads(message[start + 2:])
        except (ValueError, RecursionError):
            pass
        else:
            result.update(message=message[:start], data=data)
    return result


def _parts(value, depth=0):
    """Read only error-envelope fields. Request params and tool output are private."""
    if not isinstance(value, dict) or depth > 3:
        return
    for name in ("errorKind", "codex_error_info", "code", "type", "subtype", "status", "status_code"):
        item = value.get(name)
        if isinstance(item, str):
            yield "code", item[:128].casefold()
        elif type(item) is int:
            yield "code", str(item)
    for name in ("message", "details", "detail", "error", "data"):
        item = value.get(name)
        if isinstance(item, str):
            yield "text", item[:8192]
        elif isinstance(item, dict):
            yield from _parts(item, depth + 1)


def _classified(value, t):
    parts = list(_parts(value))
    codes = [item for kind, item in parts if kind == "code"]
    messages = [item for kind, item in parts if kind == "text"]
    if "-32000" in codes:
        return _result("auth")
    known_codes = [PROVIDER[item] for item in codes if item in PROVIDER]
    # The Claude SDK reports both quota exhaustion and throttling as rate_limit.
    # Refine it only from an explicit provider limit statement.
    for message in messages:
        usage = _usage(message, t)
        if usage and (not known_codes or known_codes[0] in {"rate_limit", "usage_limit", "billing"}):
            return usage
    message_codes = [candidate for message in messages if (candidate := _text_code(message))]
    if known_codes:
        if known_codes[0] in {"rate_limit", "billing"} and "usage_limit" in (message_codes + known_codes):
            return _result("usage_limit")
        return _result(known_codes[0])
    if message_codes:
        return _result(message_codes[0])
    http_codes = {"401": "auth", "403": "auth", "429": "rate_limit", "408": "timeout",
                  "504": "timeout", "502": "provider", "503": "provider"}
    return next((_result(http_codes[item]) for item in codes if item in http_codes), None)


def acp_failure(error, t):
    if not isinstance(error, dict):
        return None
    result = _classified(error, t) or _result("prompt_error")
    if result["failure_code"] in PROVIDER_LIMITS:
        reset = _reported_reset(error, t)
        if reset is not None:
            result["reset_at"] = reset
    return result


def _reported_reset(error, t, depth=0):
    """Read deadlines only from provider error envelopes, in Unix seconds."""
    if not isinstance(error, dict) or depth > 4:
        return None
    for key in ("resetsAt", "resets_at", "reset_at", "resets_in_seconds", "retry_after"):
        value = error.get(key)
        if type(value) not in (int, float):
            continue
        if key in {"resets_in_seconds", "retry_after"}:
            value += t
        if t < value < 253402300800:
            return value
    for key in ("rateLimit", "error", "data", "details"):
        reset = _reported_reset(error.get(key), t, depth + 1)
        if reset is not None:
            return reset
    return None


def canvas_failure(event, t):
    if not isinstance(event, dict):
        return None
    if event.get("kind") == "MessageEvent" and event.get("source") == "agent":
        message = event.get("llm_message")
        if isinstance(message, dict) and message.get("role") == "assistant":
            blocks = message.get("content")
            if isinstance(blocks, list) and len(blocks) == 1 and isinstance(blocks[0], dict):
                block = blocks[0]
                text = block.get("text")
                if block.get("type") == "text" and isinstance(text, str) and IDLE_TIMEOUT.fullmatch(text):
                    return _result("idle_timeout")
    if event.get("kind") != "ConversationErrorEvent":
        return None
    code = event.get("code")
    if not isinstance(code, str):
        return _result("unknown")
    if code in NATIVE and code != "LLMRateLimitError":
        return _result(NATIVE[code])
    result = _classified(_decode_detail(event.get("detail")), t)
    if code == "LLMRateLimitError" and (
        not result or result["failure_code"] not in {"usage_limit", "five_hour_limit", "weekly_limit"}
    ):
        return _result("rate_limit")
    if result:
        return result
    classification = event.get("classification")
    if isinstance(classification, dict):
        kind = classification.get("kind")
        # OpenHands defaults opaque ACP prompt/handshake errors to config.
        if isinstance(kind, str) and kind in CLASSIFICATION and not (
            kind == "config" and code in {"ACPPromptError", "ACPInitError"}
        ):
            return _result(CLASSIFICATION[kind])
    return _result("prompt_error" if code == "ACPPromptError" else "unknown")


def child_failure(result, t):
    if not isinstance(result, dict) or result.get("status") != "failed":
        return None
    return _classified(result, t)

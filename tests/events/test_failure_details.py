import json
import unittest
from datetime import datetime, timezone

from darkforest.events.failure_details import REASONS, acp_failure, canvas_failure, child_failure

T = datetime(2026, 12, 2, 19, 0, tzinfo=timezone.utc).timestamp()
LIMIT = "You've hit your 5-hour limit · resets 8:10pm (UTC)"
IDLE = (
    "ACP prompt timed out after 300s with no activity from the agent. "
    "The agent may have stalled, or it may have completed its work but the response was not received."
)


def canvas(code, detail, **extra):
    return {"kind": "ConversationErrorEvent", "code": code, "detail": detail, **extra}


class FailureDetailsTest(unittest.TestCase):
    def assert_code(self, value, code):
        self.assertEqual(value, {"failure_code": code, "failure_reason": REASONS[code]})

    def test_acp_quota_and_reported_reset(self):
        expected = {"failure_code": "five_hour_limit", "failure_reason": REASONS["five_hour_limit"],
                    "reset_at": T + 70 * 60}
        for data in ({"errorKind": "rate_limit", "details": LIMIT},
                     {"errorKind": "rate_limit", "message": LIMIT}):
            self.assertEqual(acp_failure({"code": -32603, "message": "Internal error", "data": data}, T),
                             expected)
            detail = "[-32603] Internal error: " + json.dumps(data)
            self.assertEqual(canvas_failure(canvas("ACPPromptError", detail, classification={"kind": "config"}), T),
                             expected)
        self.assertEqual(canvas_failure(canvas("ACPPromptError", "[-32603] " + LIMIT + ': {"errorKind":"rate_limit"}'), T),
                         expected)
        self.assertEqual(canvas_failure(canvas("LLMRateLimitError", LIMIT), T), expected)

    def test_distinguishes_rate_limits_billing_quota_and_auth(self):
        for error, code in [
            ({"code": 429}, "rate_limit"),
            ({"message": "Too many requests"}, "rate_limit"),
            ({"data": {"errorKind": "rate_limit"}}, "rate_limit"),
            ({"data": {"errorKind": "billing_error"}}, "billing"),
            ({"data": {"errorKind": "account_on_hold"}}, "account_on_hold"),
            ({"data": {"errorKind": "rate_limit", "message": "You're out of usage credits"}}, "usage_limit"),
            ({"data": {"errorKind": "billing_error", "message": "Insufficient balance"}}, "usage_limit"),
            ({"data": {"errorKind": "rate_limit", "error": {"code": "insufficient_quota"}}}, "usage_limit"),
            ({"code": 429, "error": {"code": "insufficient_quota"}}, "usage_limit"),
            ({"data": {"errorKind": "rate_limit", "message": "You've reached your weekly limit"}}, "weekly_limit"),
            ({"data": {"code": "authentication_failed", "message": LIMIT}}, "auth"),
            ({"code": -32000, "message": LIMIT}, "auth"),
        ]:
            with self.subTest(error=error):
                self.assert_code(acp_failure(error, T), code)
        for detail, code in [
            ("Error code: 429 - {'error': {'code': 'insufficient_quota'}}", "usage_limit"),
            ("Error code: 429", "rate_limit"),
            ("An unrelated failure", "rate_limit"),
        ]:
            self.assert_code(canvas_failure(canvas("LLMRateLimitError", detail), T), code)

    def test_no_invented_reset(self):
        for suffix in ("", " · resets 8:10pm", " · resets 8:10pm (PST)",
                       " · resets 8:89pm (UTC)", " · resets 16:00pm (UTC)",
                       " · resets 2:10pm (UTC)", " · resets Thursday at 8:10pm (UTC)"):
            self.assert_code(acp_failure({"message": "You've hit your 5-hour limit" + suffix}, T),
                             "five_hour_limit")
        self.assert_code(acp_failure({"message": LIMIT.replace("5-hour", "weekly")}, T), "weekly_limit")
        late = datetime(2026, 12, 31, 23, 55, tzinfo=timezone.utc).timestamp()
        self.assertEqual(acp_failure({"message": LIMIT.replace("8:10pm", "12:10am")}, late)["reset_at"], late + 900)

    def test_only_limit_errors_supply_retry_deadlines(self):
        error = {"data": {"errorKind": "rate_limit", "rateLimit": {"resetsAt": T + 3600}}}
        self.assertEqual(acp_failure(error, T)["reset_at"], T + 3600)
        for key, value in (("resets_at", T + 120), ("retry_after", 120), ("resets_in_seconds", 120)):
            self.assertEqual(acp_failure({"error": {"code": "usage_limit_reached", key: value}}, T)["reset_at"],
                             T + 120)
        for value in (True, T - 10, "tomorrow", float("inf")):
            self.assertNotIn("reset_at", acp_failure({"code": 429, "resets_at": value}, T))
        self.assertNotIn("reset_at", acp_failure({"code": "authentication_failed", "resets_at": T + 60}, T))
        self.assertNotIn("reset_at", acp_failure({"code": 429, "params": {"resets_at": T + 60}}, T))

    def test_closed_connection_versus_timeout_and_provider_error(self):
        self.assert_code(canvas_failure(canvas("ACPPromptError", "  The CONNECTION   was CLOSED.  "), T), "connection")
        for code, expected in [("transport_lost", "connection"), ("econnrefused", "connection_error"),
                               ("upstream_timeout", "timeout"), ("worker_shutdown", "process_terminated"),
                               ("server_error", "provider"), ("error_max_budget_usd", "budget"),
                               ("error_max_turns", "iteration_limit")]:
            detail = "[-32603] Internal error: " + json.dumps({"errorKind": code})
            self.assert_code(canvas_failure(canvas("ACPPromptError", detail), T), expected)
        self.assert_code(acp_failure({"message": "Too many requests"}, T), "rate_limit")

    def test_native_codes_and_classification(self):
        for code, expected in [
            ("ACPStartupTimeout", "startup_timeout"), ("LLMTimeoutError", "timeout"),
            ("MaxBudgetReached", "budget"), ("MaxIterationsReached", "iteration_limit"),
            ("ConnectionRefusedError", "connection_error"), ("UsagePolicyRefusal", "policy"),
            ("LLMContextWindowExceedError", "context_limit"),
        ]:
            with self.subTest(code=code):
                self.assert_code(canvas_failure(canvas(code, LIMIT), T), expected)
        self.assert_code(canvas_failure(canvas("Wrapper", "details", classification={"kind": "quota"}), T), "usage_limit")
        self.assert_code(canvas_failure(canvas("Wrapper", "details", classification={"kind": "transient"}), T), "transient")
        self.assert_code(canvas_failure(canvas("ACPPromptError", "Private details", classification={"kind": "config"}), T),
                         "prompt_error")

    def test_sdk_idle_timeout_requires_exact_synthetic_message(self):
        def message(source="agent", role="assistant", text=IDLE):
            return {"kind": "MessageEvent", "source": source, "llm_message": {
                "role": role, "content": [{"type": "text", "text": text}]}}
        self.assert_code(canvas_failure(message(), T), "idle_timeout")
        for event in [message("user"), message(role="user"), message(text=IDLE + " Private"),
                      message(text="ACP prompt timed out"), message(text=LIMIT),
                      {**canvas("ACPPromptError", LIMIT), "kind": "AgentErrorEvent"}]:
            self.assertIsNone(canvas_failure(event, T))

    def test_failed_child_requires_error_evidence(self):
        self.assert_code(child_failure({"status": "failed", "error": {"code": "transport_lost"}}, T), "connection")
        for value in (None, {}, {"status": "completed", "error": "timeout"},
                      {"status": "failed", "output": LIMIT, "content": [{"text": LIMIT}]},
                      {"status": "failed", "error": {"params": {"message": LIMIT}}}):
            self.assertIsNone(child_failure(value, T))

    def test_privacy_and_malformed_envelopes(self):
        for detail in ["connection closed and a private command", "a private command",
                       "[-32603] internal error: {broken", "[" + "9" * 8000 + "]"]:
            self.assert_code(canvas_failure(canvas("ACPPromptError", detail), T), "prompt_error")
        self.assert_code(canvas_failure(canvas("OtherError", {"secret": 1}, classification={"kind": []}), T), "unknown")
        self.assert_code(acp_failure({"code": [], "message": [1], "data": {"type": {}, "params": {"message": LIMIT}}}, T),
                         "prompt_error")
        self.assertIsNone(acp_failure(None, T))


if __name__ == "__main__":
    unittest.main()

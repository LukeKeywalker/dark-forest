"""Closed vocabularies ported EXACTLY from the new-system sources (read-only ports;
the Scala sources remain authoritative):

  * kinds / step / coordination / state / activity / failure codes / tool names+reasons:
    `core/src/main/scala/darkforest/core/ingest/Model.scala` and `IngestProjection.scala`.
  * field keys and value-kind contract: `wire/.../ingest/ProducerJson.scala`
    (FieldKeyToWire + valueKindAllowed).
  * legacy producer vocabularies: `darkforest/web/ingestion.py`, `darkforest/events/*`.

Nothing here imports or shells out to the live Python dashboard; the tables are static
copies for validation and canonical encoding only.
"""

import re

# --- event kinds (the 14 producer kinds; ingestion.py == wire) -------------------------------
EVENT_KINDS = {
    "step", "create", "turn", "outcome", "activity", "coordination", "wait timing",
    "heartbeat", "usage", "tool error", "tool diagnostic", "link", "metadata", "diagnostic",
}
# Kinds recorded in history but never applied to a node row (EventKind.isHistoryOnly).
HISTORY_ONLY_KINDS = {"step", "diagnostic", "tool diagnostic", "wait timing"}

STEP_KINDS = {"user message", "agent response", "tool action", "tool result"}
COORD_OPERATIONS = {"wait", "started", "interacted"}
COORD_PHASES = {"in_progress", "completed", "failed"}
RUN_STATES = {"running", "waiting", "finished", "failed", "idle", "paused"}
RUN_ACTIVITIES = {"thinking", "tool", "writing", "reading", "web search", "waiting", "idle"}
CALL_SCOPES = {"tool", "helper"}
TRANSCRIPT_WHERES = {"input", "output"}

# --- failure vocabulary (core FailureCode: wire snake_case key -> exact reason text) ----------
FAILURE_CODES = {
    "five_hour_limit": "The provider\u2019s five-hour usage limit was reached.",
    "weekly_limit": "The provider\u2019s weekly usage limit was reached.",
    "usage_limit": "The provider\u2019s usage quota or credit balance was exhausted.",
    "rate_limit": "The provider rate-limited the request.",
    "billing": "The provider reported a billing issue.",
    "account_on_hold": "The provider has placed the account on hold.",
    "budget": "The run reached its configured spending limit.",
    "iteration_limit": "The run reached its configured iteration limit.",
    "context_limit": "The request exceeded the model\u2019s context window.",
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
# The two {failure_reason}-only strings (ingestion.py failure_reasons).
BARE_FAILURE_REASONS = {
    FAILURE_CODES["connection"],
    FAILURE_CODES["prompt_error"],
}

TOOL_NAMES = {
    "Agent", "Task", "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep",
    "WebFetch", "WebSearch", "NotebookEdit", "TodoWrite", "TaskCreate", "TaskUpdate",
    "TaskList", "TaskGet", "TaskOutput", "TaskStop", "ToolSearch", "Skill",
    "EnterPlanMode", "ExitPlanMode", "AskUserQuestion", "ReportFindings",
    "Terminal", "File editor", "Task tracker", "Browser", "Delegate",
    "Delete", "Move", "Search", "Fetch", "Think", "Switch mode",
    "MCP tool", "Unknown tool",
}
TOOL_REASONS = {
    "Permission denied.",
    "The file was not found.",
    "The command was not found.",
    "The tool timed out.",
    "The tool was interrupted.",
    "The tool rejected its input.",
    "The user declined the tool call.",
    "The tool could not connect to the service.",
    "The command returned a nonzero exit code.",
    "The shell wildcard matched no files.",
    "The final command redirected its error output to /dev/null.",
}

# --- node field keys (ProducerJson FieldKeyToWire; the 24 internal keys) ----------------------
FIELD_KEY_WIRE = {
    "parent": "parent",
    "conversation": "conversation",
    "archived": "archived",
    "state": "state",
    "activity": "activity",
    "contact": "contact",
    "progress": "progress",
    "input": "input",
    "output": "output",
    "used": "used",
    "capacity": "capacity",
    "read_seconds": "read_seconds",
    "tokens_per_second": "tokens_per_second",
    "profile": "profile",
    "assignment": "assignment",
    "model": "model",
    "workspace": "workspace",
    "branch": "branch",
    "worktree": "worktree",
    "revision": "revision",
    "git_observed_at": "git_observed_at",
    "summary": "summary",
    "_failed": "_failed",
    "_turn": "_turn",
}
# Field-value kind allowed per field key (ProducerJson.valueKindAllowed contract).
FIELD_VALUE_KIND = {
    "parent": "node",
    "conversation": "text",
    "state": "text",
    "activity": "text",
    "profile": "text",
    "assignment": "text",
    "model": "text",
    "workspace": "text",
    "branch": "text",
    "worktree": "text",
    "revision": "text",
    "git_observed_at": "text",
    "summary": "text",
    "archived": "flag",
    "_turn": "flag",
    "input": "amount",
    "output": "amount",
    "used": "amount",
    "capacity": "amount",
    "progress": "amount",
    "contact": "amount",
    "read_seconds": "amount",
    "tokens_per_second": "amount",
    # "_failed" is Text("failed") OR Flag (checked separately).
}
METADATA_FIELDS = {"model", "workspace", "branch", "worktree", "revision", "git_observed_at", "summary"}
AMOUNT_FIELDS = {"input", "output", "used", "capacity", "progress", "contact", "read_seconds", "tokens_per_second"}
# Event-data field keys (ProducerJson DataFieldKeys) + public history labels.
DATA_FIELD_KEYS = set(FIELD_KEY_WIRE) - {"_failed", "_turn"}
LABEL_KEYS = {"activity_summary", "tool_label"}
# Kinds whose fields data may carry history labels (ProducerJson LabelFieldsKinds; the legacy
# validator applies the label strip to {activity, step, turn, tool error}).
LABEL_FIELDS_KINDS = {"activity", "turn", "tool error"}
LEGACY_LABEL_STRIP_KINDS = {"activity", "step", "turn", "tool error"}

# --- explicit synthetic workspace mapping (IngestProjection.SyntheticWorkspaceAliases) --------
WORKSPACE_PASS_THROUGH = {"oak", "maple"}
WORKSPACE_ALIASES = {"/synthetic/oak": "oak", "/synthetic/maple": "maple"}

# --- shapes ------------------------------------------------------------------------------------
NODE_ID_RE = re.compile(r"(canvas|session|agent):[a-zA-Z0-9._:-]{1,180}\Z")
CANVAS_PREFIX = "canvas:"
# Validate.isCanonicalUuid: lowercase canonical 8-4-4-4-12 hex UUID.
CANONICAL_UUID_RE = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\Z")
SOURCE_ID_RE = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")
DIGEST_RE = re.compile(r"[a-f0-9]{64}\Z")
COORD_TARGET_RE = re.compile(r"[a-zA-Z0-9/., _:\u2013-]{1,1040}\Z")
TRANSCRIPT_LABEL_RE = re.compile(r"[a-z_]{1,32}\Z")

# Managed actions (ingest_managed CHECK; lowercase wire strings).
MANAGED_ACTIONS = {"archive", "active", "delete"}

# Legacy explanations job statuses (darkforest/web/history_explanations.py). Non-terminal
# statuses are QUARANTINED (never dispatched into the new worker); 'ready' is a terminal
# cached report (counted only, never imported as a job).
EXPLANATION_STATUSES = {"pending", "ready", "failed"}
EXPLANATION_IN_FLIGHT = {"pending", "failed"}  # pending = queued; failed = retry-eligible

# Store grant vocabulary (core Policy.StoreGrant, M4-A2).
STORE_GRANTS = {"Read", "Claim", "Plant", "Manage"}

# Conversation status wire strings (ConversationStatus.toString in PgStore writes).
CONVERSATION_STATUSES = {"Growing", "Failed", "Settled"}

# --- bounded limits (fail closed; synthetic rehearsal sizes) ----------------------------------
MAX_BACKUP_BYTES = 512 * 1024 * 1024        # 512 MiB source cap
MAX_EVENTS = 200_000
MAX_NODES = 100_000
MAX_MANAGED = 50_000
MAX_EVENT_ID_CP = 256
MAX_CLOCK_KEY_CP = 258                       # event id, or "z:" + event id
MAX_LABEL_LEN = 240
MAX_METADATA_LEN = 4096
MAX_PROFILE_ASSIGNMENT_LEN = 500
MAX_TRANSCRIPT_INPUT = 1800
MAX_TRANSCRIPT_OUTPUT = 1800
MAX_TRANSCRIPT_TOOL = 100
MAX_TRANSCRIPT_FINDINGS = 32
MAX_CLOSURE_DEPTH = 512                      # IngestProjection.MaxClosureDepth

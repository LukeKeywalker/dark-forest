"""Public details for a single failed tool call; raw inputs and output stay local."""

import re
import shlex

_CLAUDE_NAMES = (
    "Agent", "Task", "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep",
    "WebFetch", "WebSearch", "NotebookEdit", "TodoWrite", "TaskCreate", "TaskUpdate",
    "TaskList", "TaskGet", "TaskOutput", "TaskStop", "ToolSearch", "Skill",
    "EnterPlanMode", "ExitPlanMode", "AskUserQuestion", "ReportFindings",
)
_KIND_NAMES = {
    "execute": "Terminal", "read": "Read", "edit": "Edit", "delete": "Delete",
    "move": "Move", "search": "Search", "fetch": "Fetch", "think": "Think",
    "switch_mode": "Switch mode",
}
_KNOWN_NAMES = {name.casefold(): name for name in _CLAUDE_NAMES}
_KNOWN_NAMES.update({
    "terminal": "Terminal", "file_editor": "File editor", "task_tracker": "Task tracker",
    "web_search": "WebSearch", "browser": "Browser", "delegate": "Delegate",
})
UNKNOWN = "Unknown tool"
TOOL_NAMES = frozenset([*_KNOWN_NAMES.values(), *_KIND_NAMES.values(), "MCP tool", UNKNOWN])

PERMISSION = "Permission denied."
MISSING_FILE = "The file was not found."
MISSING_COMMAND = "The command was not found."
TIMEOUT = "The tool timed out."
INTERRUPTED = "The tool was interrupted."
INVALID_INPUT = "The tool rejected its input."
REJECTED = "The user declined the tool call."
CONNECTION = "The tool could not connect to the service."
EXIT = "The command returned a nonzero exit code."
NO_GLOB_MATCH = "The shell wildcard matched no files."
STDERR_DISCARDED = "The final command redirected its error output to /dev/null."
TOOL_REASONS = frozenset({PERMISSION, MISSING_FILE, MISSING_COMMAND, TIMEOUT, INTERRUPTED,
                          INVALID_INPUT, REJECTED, CONNECTION, EXIT, NO_GLOB_MATCH, STDERR_DISCARDED})

_CODES = {
    "eacces": PERMISSION, "eperm": PERMISSION, "permission_denied": PERMISSION,
    "enoent": MISSING_FILE, "file_not_found": MISSING_FILE, "command_not_found": MISSING_COMMAND,
    "etimedout": TIMEOUT, "request_timeout": TIMEOUT, "timeout": TIMEOUT,
    "ecanceled": INTERRUPTED, "interrupted": INTERRUPTED, "user-rejected": REJECTED,
    "invalid_params": INVALID_INPUT, "invalid_argument": INVALID_INPUT,
    "econnrefused": CONNECTION, "econnreset": CONNECTION,
}
_EXIT_FIELDS = ("exit_code", "exitCode", "return_code", "returnCode", "returncode")
_EXIT_LINE = re.compile(r"(?:exit code(?:\s*[:=])?|(?:command|process) (?:failed|exited) with (?:exit )?code) +(-?[0-9]{1,3})[.]?", re.I)


def _mapping(value):
    return value if isinstance(value, dict) else {}


def normalize_tool(name=None, kind=None):
    if isinstance(name, str):
        if name in TOOL_NAMES:
            return name
        label = _KNOWN_NAMES.get(name.casefold())
        if label:
            return label
        if re.fullmatch(r"mcp__[a-zA-Z0-9_-]+__[a-zA-Z0-9_-]+", name):
            return "MCP tool"
    return _KIND_NAMES.get(kind, UNKNOWN) if isinstance(kind, str) else UNKNOWN


def _name(explicit, cached_name, title, kind):
    for name in explicit:
        label = normalize_tool(name)
        if label != UNKNOWN:
            return label
    # ACP titles can contain commands and paths. Only accept literal tool labels.
    if isinstance(title, str) and title in _CLAUDE_NAMES:
        return title
    if isinstance(cached_name, str) and cached_name in TOOL_NAMES and cached_name != UNKNOWN:
        return cached_name
    return normalize_tool(kind=kind)


def canvas_tool_name(event, cached_name=None):
    event = _mapping(event)
    return _name((event.get("tool_name"), event.get("name")), cached_name, event.get("title"), event.get("tool_kind"))


def acp_tool_name(update, cached_name=None):
    update = _mapping(update)
    meta = _mapping(update.get("_meta"))
    claude = _mapping(meta.get("claudeCode"))
    return _name((update.get("name"), claude.get("toolName"), update.get("toolName")), cached_name,
                 update.get("title"), update.get("kind"))


def _text_diagnostic(text):
    """Recognize tool/result error conventions without returning their text."""
    if not isinstance(text, str):
        return None, None
    text = text[:8192].strip()
    if text.startswith("<tool_use_error>") and text.endswith("</tool_use_error>"):
        text = text[len("<tool_use_error>"):-len("</tool_use_error>")].strip()
    if not text:
        return None, None
    lines = text.splitlines()
    # Claude's Bash result starts with 'Exit code N'; stdout may follow it.
    match = _EXIT_LINE.fullmatch(lines[0].strip())
    code = int(match[1]) if match and -255 <= int(match[1]) <= 255 else None
    remaining = lines[1:] if match else lines
    line = next((line.strip() for line in remaining if line.strip()), "").casefold()
    if re.fullmatch(r"(?:error:\s*)?(?:file (?:does not exist|not found)|no such file or directory)[.!]?", line):
        return MISSING_FILE, code
    if line.startswith("file does not exist."):
        return MISSING_FILE, code
    if re.fullmatch(r"(?:(?:permissionerror|error): )?(?:\[errno (?:1|13)\] )?(?:permission denied|operation not permitted)(?:: .+)?[.!]?", line):
        return PERMISSION, code
    if re.fullmatch(r"(?:command|tool|request) timed out(?: after [0-9.]+\s*(?:ms|s|seconds|milliseconds))?[.!]?", line):
        return TIMEOUT, code
    if re.fullmatch(r"(?:/bin/)?zsh:(?:\s*(?:line )?[0-9]+:)?\s*no matches found: .+", line):
        return NO_GLOB_MATCH, code
    if line == "the command returned a nonzero exit code.":
        return EXIT, code
    if line == "[command was aborted before completion]":
        return INTERRUPTED, code
    if re.fullmatch(r"(?:/[^:]+/)?(?:ba|z|da)?sh:(?:\s*(?:line )?[0-9]+:)?\s*(?:[^:\n]+: command not found|command not found: .+)", line):
        return MISSING_COMMAND, code
    if re.fullmatch(r"(?:filenotfounderror: \[errno 2\] |(?:cat|ls|stat|grep|head|tail): .+: )no such file or directory(?:: .+)?", line):
        return MISSING_FILE, code
    if re.fullmatch(r"(?:cat|ls|stat|grep|head|tail): .+: permission denied", line):
        return PERMISSION, code
    if line in {"connection refused", "connection reset by peer", "network is unreachable"}:
        return CONNECTION, code
    return None, code


def _output(value, depth=0):
    """Read only typed errors, result text blocks and process exit metadata."""
    if depth > 3:
        return None, None
    if isinstance(value, str):
        return _text_diagnostic(value)
    if isinstance(value, list):
        # ACP content holds terminal references, diffs, images and text blocks.
        for item in value[:8]:
            if isinstance(item, dict) and item.get("type") in ("text", "content"):
                result = _output(item, depth + 1)
                if result != (None, None):
                    return result
        return None, None
    if not isinstance(value, dict):
        return None, None
    code = next((value[k] for k in _EXIT_FIELDS if type(value.get(k)) is int
                 and -255 <= value[k] <= 255), None)
    if value.get("interrupted") is True:
        return INTERRUPTED, code
    for key in ("errorCode", "error_code", "code", "nonExecutionKind"):
        item = value.get(key)
        if isinstance(item, str) and item.casefold() in _CODES:
            return _CODES[item.casefold()], code
    for key in ("error", "message", "stderr", "content", "text"):
        # Arbitrary stdout, echoed commands, tool inputs and tool-specific object
        # trees cannot establish why a call failed.
        reason, nested_code = _output(value.get(key), depth + 1)
        if code is None:
            code = nested_code
        if reason:
            return reason, code
    return None, code


def _details(name, *outputs):
    reason = code = None
    for output in outputs:
        item_reason, item_code = _output(output)
        if reason is None:
            reason = item_reason
        if code is None:
            code = item_code
    result = {"tool_name": name}
    if code is not None:
        result["exit_code"] = code
    if reason:
        result["tool_reason"] = reason
    return result


def canvas_tool(event, cached_name=None):
    event = _mapping(event)
    name = canvas_tool_name(event, cached_name)
    if event.get("kind") == "ACPToolCallEvent" and (event.get("is_error") is True or event.get("status") == "failed"):
        return _details(name, event.get("raw_output"), event.get("content"))
    if event.get("kind") == "AgentErrorEvent":
        return _details(name, event.get("error"))
    if event.get("kind") == "ObservationEvent":
        observation = _mapping(event.get("observation"))
        if observation.get("is_error") is True:
            return _details(name, observation)
    return None


def acp_tool(update, cached_name=None):
    update = _mapping(update)
    if update.get("status") != "failed" or update.get("sessionUpdate") not in ("tool_call", "tool_call_update"):
        return None
    meta = _mapping(update.get("_meta"))
    return _details(acp_tool_name(update, cached_name), meta.get("claudeCode"), update.get("rawOutput"),
                    update.get("content"), meta.get("terminal_exit"))


def claude_tool(block, cached_name=None, result=None):
    block = _mapping(block)
    if block.get("type") != "tool_result" or block.get("is_error") is not True:
        return None
    return _details(normalize_tool(cached_name), result, block.get("content"))


def _last_ls_discards_stderr(argv):
    # This narrow convention is common in the Codex replay logs. Require an
    # actual shell redirection in a simple final ls, never an example in a quote.
    if not isinstance(argv, list) or len(argv) != 3 or not all(isinstance(s, str) for s in argv):
        return False
    shell, options, script = argv
    if (shell.rsplit("/", 1)[-1] not in {"bash", "zsh", "sh", "dash"}
            or options not in {"-c", "-lc"} or len(script) > 16384
            or not re.search(r"[ \t]2>[ \t]*/dev/null[ \t\n]*$", script)
            or "<<" in script or "`" in script):
        return False
    lexer = shlex.shlex(script.rstrip(), posix=True, punctuation_chars=";&|()<>\n")
    lexer.whitespace = " \t\r"
    lexer.whitespace_split = True
    args = []
    try:
        for token in lexer:
            if re.fullmatch(r"[;\n]+", token):
                args.clear()
            else:
                args.append(token)
    except ValueError:
        return False
    return (len(args) >= 4 and args[0] in {"ls", "/bin/ls", "/usr/bin/ls"}
            and args[-3:] == ["2", ">", "/dev/null"]
            and all(re.fullmatch(r"[a-zA-Z0-9_./~*?+@=,:{}\[\]$ -]+", arg) for arg in args[1:-3]))


def codex_tool(item):
    if not isinstance(item, dict) or item.get("type") != "CommandExecution" or item.get("status") != "failed":
        return None
    # Codex persists the subprocess's real exit_code next to its combined output.
    # Select an allowlisted shell diagnostic independently of its private arguments.
    data = {"tool_name": "Terminal"}
    code = item.get("exit_code")
    if type(code) is int and -255 <= code <= 255:
        data["exit_code"] = code
    text = item.get("aggregated_output")
    if isinstance(text, str):
        for line in text[:8192].splitlines()[:32]:
            reason, _ = _text_diagnostic(line)
            if reason:
                data["tool_reason"] = reason
                break
    if data.get("exit_code") and "tool_reason" not in data and _last_ls_discards_stderr(item.get("command")):
        data["tool_reason"] = STDERR_DISCARDED
    return data

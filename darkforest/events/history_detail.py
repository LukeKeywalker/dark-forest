"""Bounded public activity descriptions for the event history."""

import re

PATTERNS = [
    ("private_key", re.compile(r"-----BEGIN ([A-Z0-9 ]*PRIVATE KEY)-----[\s\S]*?(?:-----END \1-----|\Z)")),
    ("access_token", re.compile(r"(?i)\bBearer\s+[A-Za-z0-9_.=+/~-]{6,}")),
    ("api_key", re.compile(r"\b(?:sk-[A-Za-z0-9_-]{10,}|AKIA[A-Z\d]{16}|AIza[\w-]{25,}|gh[pousr]_[\w]{12,}|github_pat_[\w]{15,}|xox[baprs]-[\w-]{10,})\b")),
    ("email_address", re.compile(r"(?i)\b[\w.%+-]+@[\w.-]+\.[a-z]{2,}\b")),
    ("phone_number", re.compile(r"(?<!\w)(?:\+\d{1,3}[- .]?)?(?:\(\d{3}\)[ -]?\d{3}[ -]?\d{4}|\d{3}[- ]\d{3}[- ]\d{3,4})(?!\w)")),
]
SECRET_FIELD = re.compile(r"(?i)(?:api[_-]?key|session[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret|password|authorization)")
ASSIGNMENT = re.compile(r"""(?ix)\b(api[_-]?key|access[_-]?token|client[_-]?secret|password)\s*["']?\s*[:=]\s*["']?([^\s,;"'{}\]]{4,})""")
PERSONAL_FIELDS = {"full_name":"name", "first_name":"name", "last_name":"name", "phone":"phone_number",
                   "phone_number":"phone_number", "street_address":"address", "home_address":"address",
                   "ssn":"personal_identifier", "pesel":"personal_identifier", "passport_number":"personal_identifier"}


def scrub(value, location, findings):
    def marker(kind):
        findings.add((kind, location))
        return "[redacted " + kind + "]"
    if isinstance(value, dict):
        cleaned = {}
        for key, item in value.items():
            field = key.lower().replace("-", "_")
            kind = PERSONAL_FIELDS.get(field)
            if SECRET_FIELD.search(field):
                kind = "access_token" if "token" in field or "authorization" in field else "api_key"
            cleaned[scrub(key, location, findings)] = marker(kind) if kind and item else scrub(item, location, findings)
        return cleaned
    if isinstance(value, list):
        return [scrub(x, location, findings) for x in value]
    if isinstance(value, str):
        for kind, pattern in PATTERNS:
            value = pattern.sub(lambda m: marker(kind), value)
        return ASSIGNMENT.sub(lambda m: m[1] + "=" + marker("api_key"), value)
    return value


def excerpt(value):
    """Use one sentence or line of public text and mask before truncating."""
    if not isinstance(value, str) or not value.strip():
        return ""
    clean = scrub(value[:4096], "activity", set()).strip()
    first = re.split(r"\n|(?<=[.!?])\s+", clean, maxsplit=1)[0]
    return " ".join(first.split())[:180]


def activity_tool_name(explicit, title, known):
    if explicit:
        return explicit
    if known and known != "Unknown tool":
        return known
    # Some adapters expose the tool identifier as the entire title.
    if isinstance(title, str) and re.fullmatch(r"[A-Za-z][A-Za-z0-9_.:-]{0,99}", title):
        return title


def tool_detail(name, inputs, fallback=None):
    data = inputs if isinstance(inputs, dict) else {}
    label = name if isinstance(name, str) and re.fullmatch(r"[\w.:-]{1,100}", name) else fallback
    detail = {}
    if label and label != "Unknown tool":
        detail["tool_label"] = label
    path = data.get("file_path") or data.get("path") or data.get("notebook_path")
    subject = excerpt(path)
    if subject:
        start, end = data.get("old_string"), data.get("new_string")
        if isinstance(start, str) and isinstance(end, str):
            old_count = len(start.splitlines())
            unit = "line" if old_count == 1 else "lines"
            subject += f" · replacing {old_count} {unit} with {len(end.splitlines())}"
            symbol = re.search(r"(?m)^\s*(?:class|def|function|interface|struct)\s+([A-Za-z_]\w*)", end or start)
            if symbol:
                subject += " in " + symbol[1]
        elif isinstance(data.get("content"), str):
            subject += f" · {len(data['content'].splitlines())} lines"
            heading = re.search(r"(?m)^#{1,6}\s+(.+)$", data["content"][:4096])
            if heading:
                subject += " · " + excerpt(heading[1])
        elif type(data.get("offset")) is int:
            subject += f" · from line {data['offset']}"
    else:
        subject = excerpt(data.get("description") or data.get("query") or data.get("pattern"))
        if not subject:
            command = data.get("command") or data.get("cmd")
            if isinstance(command, list) and command:
                command = command[0]
            match = re.match(r"[\w./-]+", command) if isinstance(command, str) else None
            if match:
                subject = "Command: " + match[0]
    if subject:
        detail["activity_summary"] = subject[:240]
    return detail

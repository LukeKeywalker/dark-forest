"""M2 materialization bridge port (m3-store.md §4 + PgStore.materializeIngestPG decisions).

Produces the runtime-readable rows the fresh staging database needs:

  conversations  one row per materializable canvas root (owner NULL, claim_rev 0 —
                 auth/claims are UNAFFECTED by the import; no receipts/audit/journal rows
                 are ever fabricated).
  nodes          Root rows (parent NULL) + Run rows projected under their nearest
                 materializable canvas ancestor (root-down: every member's parent is the
                 element CLOSER TO THE ROOT); runs inherit conversation + workspace.
  node_events    one bounded-safe PUBLIC history row per event on a PROJECTED node
                 (dedup via ingest_event_id; full-precision clocks stay in ingest_*).

Fail-closed rules honoured here (identical decisions to the Scala bridge):
  * canvas:<u> materializable iff u is a canonical lowercase UUID, the record carries a
    `conversation` clock whose Text EQUALS u, and the `workspace` metadata resolves
    through the EXPLICIT synthetic mapping to a REGISTERED workspace (no default grant);
  * managed archive/delete => archived + hidden (delete is terminal); active/none => visible;
  * a run whose parent chain (bounded 512, visited-set) does not terminate at a
    materializable canvas root is STORED ONLY (never projected);
  * hidden conversations hide their whole subtree (chain_hidden in the projection);
  * node ids containing '/' can never enter the projection (V5 storage-boundary guard).
"""

import json
import math

from errors import ImporterError
from ingest_rows import canvas_uuid, parent_of
from public_data import public_data
from vocab import (
    CANVAS_PREFIX, MAX_CLOSURE_DEPTH, WORKSPACE_ALIASES, WORKSPACE_PASS_THROUGH,
)


def millis_of(t) -> int:
    """IngestProjection.millisOf parity: producer Unix seconds (Double) -> BIGINT millis.

    Scala `math.round(d)` is `math.floor(d + 0.5)` (half UP toward positive infinity) —
    NOT Python's banker's rounding. The same IEEE operations are performed here so the
    millis are bit-identical to the Scala bridge. Integral-second producers are exact;
    fractional clocks round to the nearest millis (documented limit — m3-store.md §7.2).
    """
    if isinstance(t, bool) or not isinstance(t, (int, float)) or not math.isfinite(t) or t <= 0:
        raise ImporterError("transform-error", "millis conversion input out of range")
    value = math.floor(t * 1000.0 + 0.5)
    if value > 2 ** 63 - 1 or value < -(2 ** 63):
        raise ImporterError("transform-error", "millis conversion exceeds the BIGINT range")
    return int(value)


def workspace_from_raw(raw):
    """IngestProjection.workspaceFromRaw: explicit mapping only (no default grant)."""
    if raw in WORKSPACE_PASS_THROUGH:
        return raw
    return WORKSPACE_ALIASES.get(raw)


def status_for_state(state):
    """IngestProjection.statusForState (ConversationStatus wire strings)."""
    if state == "failed":
        return "Failed"
    if state == "finished":
        return "Settled"
    return "Growing"


def hides_managed(action) -> bool:
    return action in ("archive", "delete")


class Bridge:
    def __init__(self, forest_id: str, legacy: dict, registered_workspaces: set):
        self.forest_id = forest_id
        self.registered = set(registered_workspaces)
        self.records = {}       # node_id -> {born, fields}
        self.parents = {}       # node_id -> parent id or None
        self.managed = {}       # bare uuid -> managed row
        self.events_by_node = {}  # node_id -> [validated event dicts, source order]
        for n in legacy["nodes"]:
            self.records[n["node"]] = n
            self.parents[n["node"]] = parent_of(n["fields"])
        for m in legacy["managed"]:
            self.managed[m["conversation"]] = m
        for e in legacy["events"]:
            self.events_by_node.setdefault(e["node"], []).append(e)
        self._root_state = {}   # canvas node id -> ("ready", ws, hidden, archived, status) | ("unmat",)
        self.conversations = []
        self.nodes = []
        self.node_events = []
        self.projected = set()  # node ids projected in this forest

    # -- chain walk (IngestProjection.nearestCanvas / canvasChain; bounded + visited-set)

    def canvas_chain(self, start: str):
        """[start, ..., nearest canvas ancestor] or None when missing/corrupt/too deep.
        A repeated ancestor ends the walk as None (fail closed)."""
        visited = set()
        chain = []
        current = start
        while current is not None:
            if current in visited or len(chain) >= MAX_CLOSURE_DEPTH:
                return None
            visited.add(current)
            chain.append(current)
            if current.startswith(CANVAS_PREFIX):
                break
            current = self.parents.get(current)
        if chain and chain[-1].startswith(CANVAS_PREFIX):
            return chain
        return None

    # -- root decision (ensureRoot port; a FRESH stage has no foreign rows: Foreign is
    #    unreachable by construction and asserted anyway)

    def root_state(self, node_id: str):
        if node_id in self._root_state:
            return self._root_state[node_id]
        result = self._compute_root_state(node_id)
        self._root_state[node_id] = result
        return result

    def _compute_root_state(self, node_id: str):
        uuid = canvas_uuid(node_id)
        rec = self.records.get(node_id)
        if uuid is None or rec is None:
            return ("unmat",)
        fields = rec["fields"]
        conv_clock = fields.get("conversation")
        if conv_clock is None or conv_clock[2] != uuid:
            return ("unmat",)
        ws_clock = fields.get("workspace")
        ws = workspace_from_raw(ws_clock[2]) if ws_clock is not None else None
        if ws is None or ws not in self.registered:
            return ("unmat",)
        managed = self.managed.get(uuid)
        action = managed["action"] if managed else None
        hidden = hides_managed(action)
        archived = action in ("archive", "delete")
        state_clock = fields.get("state")
        status = status_for_state(state_clock[2] if state_clock is not None else None)
        return ("ready", ws, hidden, archived, status)

    # -- projection

    def run(self):
        # Roots first (canvas nodes), deterministically.
        for node_id in sorted(self.records):
            if not node_id.startswith(CANVAS_PREFIX):
                continue
            state = self.root_state(node_id)
            if state[0] != "ready":
                continue
            _, ws, hidden, archived, status = state
            rec = self.records[node_id]
            self.conversations.append((
                node_id, self.forest_id, ws, status, archived, hidden, None, 0,
            ))
            self.nodes.append((
                node_id, self.forest_id, ws, node_id, "Root", None,
                status, archived, hidden, millis_of(rec["born"]), 0,
            ))
            self.projected.add(node_id)
        # Runs: project iff the chain terminates at a materializable root; root-down.
        for node_id in sorted(self.records):
            if node_id.startswith(CANVAS_PREFIX) or node_id in self.projected:
                continue
            chain = self.canvas_chain(node_id)
            if chain is None:
                continue  # stored only (unresolved / corrupt / too deep)
            root = chain[-1]
            state = self.root_state(root)
            if state[0] != "ready":
                continue  # unmaterializable root: runs stay stored-only
            _, ws, hidden, _archived, _root_status = state
            # Root-down: chain is [child, ..., root]; the parent of each member is the
            # element CLOSER TO THE ROOT (the next element, or None for the root).
            for idx in range(len(chain) - 2, -1, -1):
                member = chain[idx]
                if member in self.projected:
                    continue
                parent = chain[idx + 1]
                rec = self.records[member]
                state_clock = rec["fields"].get("state")
                status = status_for_state(state_clock[2] if state_clock is not None else None)
                self.nodes.append((
                    member, self.forest_id, ws, root, "Run", parent,
                    status, False, hidden, millis_of(rec["born"]), 0,
                ))
                self.projected.add(member)
        # History bridge: one bounded-safe public row per event on a PROJECTED node,
        # deterministic (node_id, source_time, event_id) order; dedup key = event id.
        for node_id in sorted(self.projected):
            for e in sorted(self.events_by_node.get(node_id, []),
                            key=lambda e: (e["t"], e["id"])):
                d = json.loads(e["data"]) if isinstance(e["data"], str) else e["data"]
                ev = dict(e)
                ev["_data"] = d
                data = public_data(ev)
                self.node_events.append((
                    node_id, millis_of(e["t"]), e["kind"], data, e["id"],
                ))
        return self

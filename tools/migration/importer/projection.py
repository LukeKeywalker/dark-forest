"""Port of `ProjectionOps.rebuild` (postgres/src/main/scala/darkforest/postgres/
ProjectionOps.scala) — the bulk-import node_flat computation, run ONCE after all node/event
rows are emitted (the harness entry point; no per-read work).

Ordering mirrors are the ReadPolicy total orders:
  roots:    birth DESC, node_id ASC        (root_sort_key = -birth)
  children: severity DESC, birth ASC, node_id ASC
Hidden resolution: node flag OR belonging conversation hidden. Aggregates (reverse BFS):
  vdc = visible descendants count; latest_activity = max own event max (if not hidden)
  over the visible subtree (hidden subtrees contribute nothing).
Paths: root path '' / path_ids = node id; child path = parent + '.' + %09d rank;
path_ids joined with '/'.
"""


def pad(rank: int) -> str:
    return "{:09d}".format(rank)


class _Acc:
    __slots__ = ("root_id", "root_sort_key", "depth", "rank", "path", "path_ids",
                 "hidden", "chain_hidden", "vdc", "act")

    def __init__(self, root_id, root_sort_key, depth, rank, path, path_ids, hidden, chain_hidden):
        self.root_id = root_id
        self.root_sort_key = root_sort_key
        self.depth = depth
        self.rank = rank
        self.path = path
        self.path_ids = path_ids
        self.hidden = hidden
        self.chain_hidden = chain_hidden
        self.vdc = 0
        self.act = 0


def rebuild_flat(forest_id: str, node_rows: list, conv_hidden: set, event_max: dict) -> list:
    """node_rows: emitted `nodes` rows (node_id, forest, ws, conv, kind, parent, status,
    archived, hidden, birth, severity). event_max: node_id -> max millis source_time.
    Returns node_flat rows in deterministic DFS order (roots order, then BFS children)."""
    nodes = {}
    for row in node_rows:
        (node_id, _forest, ws, conv, kind, parent, status, archived, hidden, birth, severity) = row
        nodes[node_id] = {
            "id": node_id, "conversation_id": conv, "workspace_id": ws, "kind": kind,
            "parent_id": parent, "birth": birth, "severity": severity,
            "hidden": hidden, "status": status, "archived": archived,
        }

    def resolved_hidden(n):
        return n["hidden"] or n["conversation_id"] in conv_hidden

    roots = [n for n in nodes.values() if n["kind"] == "Root"]
    roots.sort(key=lambda n: (-n["birth"], n["id"]))
    children = {}
    for n in nodes.values():
        if n["kind"] == "Run":
            children.setdefault(n["parent_id"], []).append(n)
    for kids in children.values():
        kids.sort(key=lambda n: (-n["severity"], n["birth"], n["id"]))

    acc = {}
    order = []
    for r in roots:
        h = resolved_hidden(r)
        acc[r["id"]] = _Acc(r["id"], -r["birth"], 0, 1, "", r["id"], h, h)
        order.append(r["id"])
    i = 0
    while i < len(order):
        pid = order[i]
        i += 1
        pa = acc[pid]
        rank = 1
        for c in children.get(pid, []):
            h = resolved_hidden(c)
            child_path = pad(rank) if pa.path == "" else pa.path + "." + pad(rank)
            acc[c["id"]] = _Acc(
                pa.root_id, pa.root_sort_key, pa.depth + 1, rank, child_path,
                pa.path_ids + "/" + c["id"], h, pa.chain_hidden or h,
            )
            order.append(c["id"])
            rank += 1
    # Hidden-aware aggregates in reverse BFS order (children before parents).
    for j in range(len(order) - 1, -1, -1):
        n_id = order[j]
        a = acc[n_id]
        v = 0
        act = 0 if a.hidden else event_max.get(n_id, 0)
        for c in children.get(n_id, []):
            ca = acc[c["id"]]
            if not ca.hidden:
                v += 1 + ca.vdc
                if ca.act > act:
                    act = ca.act
        a.vdc = v
        a.act = act

    rows = []
    for n_id in order:
        a = acc[n_id]
        rec = nodes[n_id]
        rows.append((
            forest_id, n_id, a.root_id, a.root_sort_key, rec["workspace_id"],
            rec["conversation_id"], rec["kind"], rec["parent_id"], a.depth, a.rank,
            a.path, a.path_ids, a.hidden, a.chain_hidden, rec["birth"], rec["severity"],
            rec["status"], rec["archived"], a.vdc, a.act,
        ))
    return rows


def event_max_from(node_events_rows: list) -> dict:
    """node_id -> MAX(source_time) over the emitted bridge rows (millis)."""
    maxima = {}
    for row in node_events_rows:
        node_id, source_time = row[0], row[1]
        if source_time > maxima.get(node_id, 0):
            maxima[node_id] = source_time
    return maxima

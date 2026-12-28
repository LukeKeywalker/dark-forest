# M7 Open conversation — operator bootstrap contract

Read-only handoff contract for wiring the DarkForest surface's
"Open conversation" links through trusted bootstrap attributes. No test
results are claimed. Every example value is a FAKE placeholder
(`.invalid` host, demo ids). Use the operator's REAL values only in their
own loader deployment — never in this repo. Never embed credentials or
keys.

## Bootstrap — set attributes BEFORE mount

The surface reads `#dark-forest-root` attributes EXACTLY ONCE, before
mount. Set them inside the served loader before `mountAll()` — no inline
script is required (CSP-safe). The root element is static page markup, so
HMR dispose/remount cycles preserve the attributes; the served loader's
HMR boundary is unchanged.

```js
// Served loader, before mountAll() — FAKE placeholder values only.
const root = document.getElementById("dark-forest-root");
if (root) {
  root.setAttribute("data-canvas-origin", "https://canvas.example.invalid");
  root.setAttribute(
    "data-canvas-links",
    JSON.stringify({ "conv-source-a": "canvas-demo-1" })
  );
}
```

## `data-canvas-origin` (required for any link)

- Absolute HTTP(S) **ORIGIN only**: scheme + host (+ optional port); a bare
  trailing slash is tolerated. Hostname or IPv6 literal; port 1..65535.
- NEVER: path content, query, fragment, credentials (`@`), backslash,
  control/whitespace characters, or percent-encoded tricks.
- **Missing or invalid origin fails closed: NO link in ANY mode.**

## `data-canvas-links` (optional JSON object)

- Maps trusted **source conversation** ids to target ids. Explicitly
  supplied malformed JSON, a non-object, or an invalid key/value DISABLES
  linking for the ENTIRE configuration — it never falls back to direct
  resolution.
- **Keys** are the exact trusted conversation: safe ids `[A-Za-z0-9_-]+`
  (including UUIDs), with strict namespace normalization — the canonical
  M2 wire form `canvas:<canonical-lowercase-uuid>` normalizes strictly to
  the bare UUID. Keys are NEVER derived from any run or node id.
  Conflicting aliases are invalid.
- **Targets** are always safe bare ids (`[A-Za-z0-9_-]+`).
- **Precedence:** an explicit matching map entry takes precedence EVEN
  OUTSIDE demo. Non-demo resolution is direct (trusted source id
  unchanged) ONLY when no matching explicit mapping exists. **Demo:** the
  explicit map is required per source; see below.
- Resolved links open `<origin>/conversations/<id>` in a new tab.

## Synthetic demo

- Requires an **individual exact mapping per source, including identity** —
  a miss fails closed (no link) for that source; an identity mapping
  (target == source) is allowed.
- A resolved target that DIFFERS from the source is displayed as
  **"Linked demo example"**.

## Security rules

- Auth happens via the user's **browser session** at the target (new tab,
  `noopener noreferrer`). The operator never embeds credentials, tokens or
  keys in attributes or URLs.
- The operator exposes **only authorized, safe, non-secret mappings**. The
  map is **publicly visible** — treat every entry as public information,
  not as a permission or access grant.
- **Never guess a link from a run or node id**; only explicit trusted
  conversation mappings resolve.
- A **fake linked example is NOT evidence of a live identity.**

## Server side (M2)

The existing Scala M2 server delivers root/child rows through authorized
resolution. A new **optional `linkConversation` label** carries a distinct
child's conversation id when it differs from the root's; it is never a
claim requirement and never a claim redirect.

## Boundaries

- Read-only handoff: the operator acts on their own served page. Loader
  settings require **no server reconfiguration**; the feature is
  compatible with ordinary root and resolved descendants on earlier
  servers.
- The per-tab synthetic demo remains NOT authentication; private runtime
  stays fail-closed.

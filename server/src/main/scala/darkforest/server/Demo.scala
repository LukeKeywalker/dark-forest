package darkforest.server

import cats.effect.IO
import darkforest.core.{ActorId, SyntheticSeed}

import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.FiniteDuration

/**
 * M5 ISOLATED DEMO MODE (server/m5-demo.md; [M5-DEMO-CREATOR-20261224-0859] decision 1)
 * — worker L1.
 *
 * A dCFO-style demo account picker for the Dark Forest demo ONLY. EXTERNAL IdP IS
 * DEFERRED; this is NOT authentication. Everything here is:
 *
 *  - gated by the explicit `DF_DEMO_MODE=synthetic` mode ([[ServerConfig.demoModeEnabled]];
 *    absent = disabled fail-closed, unknown values refuse startup) AND the ABSENCE of a
 *    private runtime (the private table never reaches these paths; `PrivateMain` rejects
 *    the `DF_DEMO_MODE` key itself via its inherited-control gate);
 *  - loopback-only and synthetic-only: the frozen bind-host validation is unchanged;
 *  - allowlist-only: the server session actor is derived from the allowlisted account
 *    choice ONLY — never from a raw request actor, header, cookie or client role field;
 *  - storage-free on the server: synthetic bindings live IN MEMORY ONLY (no PG table, no
 *    cookie, no log); a binding token is returned ONLY in the exchange response body —
 *    never in a URL, never printed.
 *
 * The role label below is a DISPLAY string for the picker UI. Real permissions come from
 * the normal server Membership/permissions path (the frozen store policy); the demo adds
 * NO grant logic and performs NO Canvas integration/action (Canvas-side enforcement is
 * the independent, BLOCKED [M5-CANVAS-OWNER-20261224-0901] workstream).
 */

/** The predefined demo accounts: choice → display name + role label + server actor. */
object DemoAccounts:

  /** One allowlisted demo account. `actor` is the SyntheticSeed identity the server
   *  derives from the choice; `roleLabel` is display-only (never a grant source). */
  final case class DemoAccount(
      choice: String,
      displayName: String,
      roleLabel: String,
      actor: ActorId,
  ):
    /** The strict JSON choice value (exact, case-sensitive). */
    def jsonChoice: String = choice

  val Ana: DemoAccount =
    DemoAccount("ana", "Ana", "worker", SyntheticSeed.ana)
  val Ben: DemoAccount =
    DemoAccount("ben", "Ben", "worker", SyntheticSeed.ben)
  val Rae: DemoAccount =
    DemoAccount("rae", "Rae", "read-only", SyntheticSeed.rae)

  val All: List[DemoAccount] = List(Ana, Ben, Rae)

  /** STRICT allowlist resolution: exact, case-sensitive choice match or None. There is
   *  NO normalization, NO case folding, NO prefix matching — an unknown input can never
   *  become an account (and no field other than `choice` exists to inject). */
  def resolve(choice: String): Option[DemoAccount] =
    All.find(_.choice == choice)

/**
 * The ephemeral demo binding: a server-issued, in-memory-only, OPAQUE synthetic token in
 * a DISTINCT demo namespace (`dfdemo-` prefix) bound to ONE allowlisted account, with a
 * MANDATORY expiry. Multi-use within the TTL (reconnects of the same tab's socket); a
 * fresh exchange always issues a FRESH, distinct binding (no reuse across exchanges).
 * The raw token is returned ONLY in the exchange response body and read ONLY from the
 * `Sec-WebSocket-Protocol` request header on the demo upgrade — never logged, never in
 * a URL, never in a cookie, never in browser storage.
 */
final case class DemoBinding(
    rawToken: String,
    account: DemoAccounts.DemoAccount,
    expiresAt: Instant,
):
  /** The WS subprotocol value the browser offers / the server echoes. */
  def subprotocol: String = rawToken

  def ttlSecondsRemaining: Long =
    math.max(0L, expiresAt.getEpochSecond - Instant.now().getEpochSecond)

object DemoBinding:

  private val random = new SecureRandom()

  /** The distinct demo namespace prefix (also the subprotocol prefix). */
  val Prefix: String = "dfdemo-"

  /** 32 lowercase hex characters (16 bytes) — the bounded opaque token body. */
  private val TokenBodyLength = 32

  private val HexDigits = "0123456789abcdef"

  def newToken(): String =
    val bytes = new Array[Byte](TokenBodyLength / 2)
    random.nextBytes(bytes)
    val sb = new StringBuilder(Prefix)
    bytes.foreach(b => sb.append(HexDigits((b >> 4) & 0xf)).append(HexDigits(b & 0xf)))
    sb.toString

  /** STRICT grammar: exactly `dfdemo-` + 32 lowercase hex characters. Anything else
   *  (including a bare token without the prefix, upper-case hex, extra characters) is
   *  malformed — the raw value is never echoed. */
  def parseSubprotocol(value: String): Option[String] =
    if value.startsWith(Prefix) then
      val body = value.drop(Prefix.length)
      if body.length == TokenBodyLength && body.forall(HexDigits.contains(_)) then Some(body)
      else None
    else None

/**
 * The bounded, in-memory demo binding registry. Synthetic tickets ONLY (no PG, no
 * cookies); entries are purged when expired and the oldest entry is evicted at capacity
 * (never a refusal under load — the demo bound stays bounded). Issue NEVER invalidates
 * another tab's binding: two tabs (same or different accounts) are independent
 * (server/m5-demo.md §3.4).
 */
final class DemoBindingRegistry(
    maxBindings: Int = DemoBindingRegistry.DefaultMaxBindings,
    ttl: FiniteDuration = DemoBindingRegistry.DefaultTtl,
):
  import DemoBindingRegistry.*

  private val entries = new ConcurrentHashMap[String, DemoBinding]()
  private val clock: () => Instant = () => Instant.now()

  /** The mutation critical section: purge + capacity eviction + insert happen under
   *  ONE lock, so the live size can NEVER transiently exceed the bound under
   *  concurrent issuance (a size-check/evict/insert sequence without the lock could
   *  let N concurrent issuers overshoot the bound by N-1). Demo issuance is rare and
   *  bounded; the lock is never held across any effect beyond the in-memory map. */
  private val mutationLock = new Object

  def issue(account: DemoAccounts.DemoAccount): IO[DemoBinding] = IO {
    mutationLock.synchronized {
      purgeExpired()
      // Guard: capacity is always at least ONE entry (a zero/negative bound would spin).
      val capacity = math.max(1, maxBindings)
      while entries.size() >= capacity do evictOldest()
      val raw = DemoBinding.newToken()
      val binding = DemoBinding(raw, account, clock().plusNanos(ttl.toNanos))
      entries.put(rawTokenKey(raw), binding)
      binding
    }
  }

  /** Resolve the RAW token strictly: unknown / malformed / expired ⇒ None (fail closed;
   *  nothing is echoed). The demo upgrade consumes this result as the SOLE actor source. */
  def resolve(rawToken: String): IO[Option[DemoBinding]] = IO {
    if rawToken.isEmpty || rawToken.length > MaxRawTokenLength then None
    else
      Option(entries.get(rawTokenKey(rawToken))).flatMap { binding =>
        if binding.expiresAt.isAfter(clock()) then Some(binding) else None
      }
  }

  /** Test/harness seam: the CURRENT live entry count (bounded-registry invariant
   *  checks; never a production surface). */
  def size: IO[Int] = IO(entries.size)

  /** Test/harness seam: purge hook (bounded; also exercised by issue). */
  private[server] def purgeExpired(): Unit =
    val now = clock()
    entries.values().asScala
      .filter(b => !b.expiresAt.isAfter(now))
      .foreach(b => entries.remove(rawTokenKey(b.rawToken)))

  private def evictOldest(): Unit =
    val oldest = entries.values().asScala.minByOption(_.expiresAt)
    oldest.foreach(b => entries.remove(rawTokenKey(b.rawToken)))

  private def rawTokenKey(raw: String): String = SessionTokens.sha256Hex(raw)

object DemoBindingRegistry:
  /** Bounded capacity (refuse-free: oldest evicted at capacity). */
  val DefaultMaxBindings: Int = 1024

  /** Mandatory binding expiry (server/m5-demo.md §3.2): 30 minutes. */
  val DefaultTtl: FiniteDuration = FiniteDuration(1800, "seconds")

  /** Bound for an incoming raw token before any map lookup. */
  private val MaxRawTokenLength: Int = 64

/** The strict exchange bound (server/m5-demo.md §3.2): the demo session body is tiny;
 *  anything beyond this is a broken/malicious client and answers 413. */
object DemoSessionExchange:
  val MaxBodyBytes: Int = 512

/**
 * Duplicate-object-key refusal (server/m5-demo.md §3.2, L2 hardening): ujson COLLAPSES
 * duplicate member names silently (the last/first occurrence wins), so a body like
 * `{"account":"ana","account":"ben"}` would pass the exact-keySet check while
 * smuggling a second `account` value. This scanner walks the RAW text string-aware
 * (escapes respected) and reports whether ANY member name occurs more than once at
 * object level. The demo contract is a FLAT one-key object, so a GLOBAL duplicate
 * report is exactly right (anything more complex is already invalid); the scanner is
 * bounded by the caller's body bound and never accumulates the body.
 */
object DemoBodyGuard:

  def hasDuplicateObjectKeys(text: String): Boolean =
    val seen = scala.collection.mutable.Set.empty[String]
    var duplicate = false
    var inString = false
    var escaped = false
    val current = new StringBuilder
    var i = 0
    val n = text.length
    while i < n && !duplicate do
      val c = text.charAt(i)
      if inString then
        if escaped then
          current.append(c)
          escaped = false
        else if c == '\\' then
          current.append(c)
          escaped = true
        else if c == '"' then
          // A closed string is a KEY only when the next non-whitespace character is
          // ':' (a value is followed by ',' / '}' / ']' / end).
          val isKey =
            {
              var j = i + 1
              while j < n && text.charAt(j).isWhitespace do j += 1
              j < n && text.charAt(j) == ':'
            }
          if isKey then
            val name = current.toString
            if seen.contains(name) then duplicate = true
            else seen.add(name)
          current.setLength(0)
          inString = false
        else current.append(c)
      else if c == '"' then
        inString = true
        current.setLength(0)
      else ()
      i += 1
    duplicate

/**
 * The server-rendered demo shell (server/m5-demo.md §3.1). Deliberately self-contained:
 * the ONLY same-origin assets are the frozen `/dark-forest/` bundle (`style.css`,
 * `main.js` → `./dist/main.js`). The `darkforest-demo-mode` meta marker is the mount
 * gate: the browser module consumes it and WITHOUT it (normal index, private index, Vite
 * dev shell) no picker, no demo request and no subprotocol ever runs.
 */
object DemoShellHtml:

  def render(): String =
    s"""<!doctype html>
       |<html lang="en">
       |<head>
       |<meta charset="utf-8" />
       |<meta name="viewport" content="width=device-width, initial-scale=1" />
       |<meta name="darkforest-demo-mode" content="synthetic" />
       |<title>DarkForest — isolated demo (not authentication)</title>
       |<link rel="stylesheet" href="/dark-forest/style.css" />
       |</head>
       |<body>
       |<div id="dark-forest-root"></div>
       |<noscript>
       |<p class="df-demo-note">demo only / not authentication</p>
       |</noscript>
       |<script type="module" src="/dark-forest/main.js"></script>
       |</body>
       |</html>""".stripMargin

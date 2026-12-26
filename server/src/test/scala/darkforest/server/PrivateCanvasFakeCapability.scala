package darkforest.server

import cats.effect.IO
import cats.syntax.all.*

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable
import scala.concurrent.duration.*

/**
 * The ONLY synthetic [[PrivateCanvasCapability]] transport — TEST SCOPE ONLY (contract:
 * "synthetic transport only implemented in tests"). Purely in-process: no sockets, no files,
 * no environment, no clock beyond test-instructed bounded sleeps.
 *
 * Behaviours:
 *   - HEALTHY default: the two registry reads answer the injected synthetic registration sets;
 *     `postConversation` RECORDS the request binding (when `recordPosts`) and answers a full
 *     matching witness; `fetchConversation` answers Found(recorded binding) / Missing.
 *   - SCRIPTED seams (test threads set them before driving; consumed once): `postScript` /
 *     `lookupScript` queues of `Either[Throwable, outcome]` override the answer (or raise);
 *     `workspacesScript` / `profilesScript` override/raise the registry reads. Scripted
 *     outcomes do NOT record — recording is controlled independently by `recordPosts`, so a
 *     test can have "remote recorded, answer withheld/corrupted" and "conflict but recorded".
 *   - `postDelayMs` records FIRST, then sleeps the bounded delay before answering — the
 *     timeout-after-recorded-success fixture (the worker's ambiguous path then finds the
 *     record via the same-id lookup; the cancelled sleep cannot erase it).
 *   - Call ledger: exact per-method counts + recorded request bodies / lookup uuids, so tests
 *     verify the EXACT closed method/body set and at-most-once effects. ATTEMPTS and EFFECTS
 *     are counted SEPARATELY: `posts`/`lookups` are the outbound call ledgers (attempts),
 *     `recordedEffects` counts lookup-visible conversation records the fake actually holds —
 *     a remote reply implies ONE attempted POST with ZERO effects on a definite refusal.
 */
final class PrivateCanvasFakeCapability(
    registeredPaths: Set[String] = PrivateCanvasFakeCapability.SyntheticPaths,
    registeredProfiles: Set[String] = PrivateCanvasFakeCapability.SyntheticProfiles,
) extends PrivateCanvasCapability:

  // ---- call ledger (bounded; tests assert exact counts/bodies) ----
  val workspacesCalls = new AtomicInteger(0)
  val profilesCalls = new AtomicInteger(0)
  val posts = new ConcurrentLinkedQueue[PrivateConversationRequest]()
  val lookups = new ConcurrentLinkedQueue[String]()
  /** Lookup-visible conversation records actually held (EFFECTS) — counted separately from
   *  POST ATTEMPTS (`posts`): a definite refusal records no effect; a recorded create does. */
  val recordedEffects = new AtomicInteger(0)

  // ---- test-only scripting seams ----
  /** Default true: a post records its binding (lookup-visible) even when a script overrides
   *  the ANSWER. Set false for "ambiguous ack, nothing recorded" fixtures. */
  var recordPosts: Boolean = true
  var postScript = mutable.Queue.empty[Either[Throwable, PrivateCreateOutcome]]
  var lookupScript = mutable.Queue.empty[Either[Throwable, PrivateConversationOutcome]]
  var workspacesScript: Option[Either[Throwable, PrivateWorkspaceRegistry]] = None
  var profilesScript: Option[Either[Throwable, PrivateProfileRegistry]] = None
  /** Bounded post-answer delay (records first, then sleeps) — timeout fixtures only. */
  var postDelayMs: Long = 0L

  // ---- recorded conversations (uuid -> witness); insertion-ordered, synthetic bound ----
  private val records = mutable.LinkedHashMap.empty[String, PrivateCreateWitness]
  require(PrivateCanvasFakeCapability.MaxRecords >= 1, "record bound must be >= 1")
  private def record(binding: PrivateCreateWitness): Unit = records.synchronized {
    if records.size >= PrivateCanvasFakeCapability.MaxRecords && !records.contains(binding.id.getOrElse("")) then
      records.remove(records.head._1) // oldest evicted (synthetic bound only)
    records.put(binding.id.getOrElse(""), binding)
    recordedEffects.incrementAndGet()
    ()
  }

  def fetchWorkspaces(): IO[PrivateWorkspaceRegistry] =
    workspacesCalls.incrementAndGet()
    IO {
      workspacesScript.synchronized {
        workspacesScript match
          case Some(Left(error)) => throw error
          case Some(Right(registry)) => workspacesScript = None; registry
          case None => PrivateWorkspaceRegistry(registeredPaths)
      }
    }

  def fetchAgentProfiles(): IO[PrivateProfileRegistry] =
    profilesCalls.incrementAndGet()
    IO {
      profilesScript.synchronized {
        profilesScript match
          case Some(Left(error)) => throw error
          case Some(Right(registry)) => profilesScript = None; registry
          case None => PrivateProfileRegistry(registeredProfiles)
      }
    }

  def postConversation(request: PrivateConversationRequest): IO[PrivateCreateOutcome] =
    posts.add(request)
    val binding = PrivateCreateWitness(
      Some(request.conversationId), Some(request.workspaceKind),
      Some(request.workingDir), Some(request.agentProfileId))
    val scripted = postScript.synchronized {
      if postScript.nonEmpty then Some(postScript.dequeue()) else None
    }
    if recordPosts then record(binding)
    val delay = postDelayMs
    val answer = scripted match
      case Some(Left(error)) => IO.raiseError(error)
      case Some(Right(outcome)) => IO.pure(outcome)
      case None => IO.pure(PrivateCreateOutcome.Acked(binding))
    // RECORD (synchronously, above) THEN delay THEN answer — the timeout-after-recorded
    // success fixture: `IO.sleep(...) *> answer` keeps the outcome type (answer is never
    // dropped); the cancelled sleep cannot erase the already-synchronous record.
    if delay > 0L then IO.sleep(delay.millis) *> answer else answer

  def fetchConversation(uuid: String): IO[PrivateConversationOutcome] =
    lookups.add(uuid)
    val scripted = lookupScript.synchronized {
      if lookupScript.nonEmpty then Some(lookupScript.dequeue()) else None
    }
    scripted match
      case Some(Left(error)) => IO.raiseError(error)
      case Some(Right(outcome)) => IO.pure(outcome)
      case None =>
        // `records.get` ALREADY returns Option — no extra Option(...) wrapping (that would
        // nest Option[Option[...]] and break the match below).
        val witness = records.synchronized(records.get(uuid))
        IO.pure(witness match
          case Some(binding) => PrivateConversationOutcome.Found(binding)
          case None => PrivateConversationOutcome.Missing)

object PrivateCanvasFakeCapability:
  /** Synthetic trusted registration (mirrors the injected adapter mapping in the spec). */
  val SyntheticPaths: Set[String] = Set("/synthetic/oak", "/synthetic/maple")
  val SyntheticProfiles: Set[String] = Set("scout", "gardener")
  /** Capped synthetic record bound (oldest evicted; never unbounded). */
  val MaxRecords: Int = 1024
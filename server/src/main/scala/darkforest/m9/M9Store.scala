package darkforest.server

import darkforest.core.*
import darkforest.core.ingest.*
import darkforest.postgres.PgStore
import java.sql.{Connection, DriverManager}
import scala.util.Using

/** M3 receipt/dispatch rules with a nonterminal, lookup-only uncertain state.
  * The V7 job stays dispatched (never requeued); moving its recovery timestamp
  * to the back of the queue prevents unresolved jobs starving newer lookups.
  * SQL triggers bind the original individual inside plant and require the
  * native creation receipt inside confirm. No observer can settle a job. */
private[server] final class M9Creations(pg: PgStore, settings: M9Settings) extends CreationStore:
  require(pg.verifiedBindings && pg.mirrorWorkspace.contains(settings.workspace))
  private def jdbc[A](f: Connection => A): A =
    Using.resource(DriverManager.getConnection(pg.url, pg.user, pg.password))(f)

  def plantChoices(actor: ActorId, forest: ForestId): List[(WorkspaceId, String)] =
    if forest.value != "main" then Nil
    else
      val current = jdbc(c => M9Authority.query(c,
        "SELECT alias FROM m9.allowed WHERE actor=? AND scope_id::text=? AND workspace=? AND canvas_origin=?",
        List(actor.value, settings.scope, settings.workspace, settings.canvas.origin))(_.getString(1)).toSet)
      pg.plantChoices(actor, forest).filter { case (w,p) => w.value == M9Settings.Workspace && current(p) }

  private def visible(actor: ActorId, view: CreationView): Option[CreationView] =
    Option.when(plantChoices(actor, view.forestId).contains(view.workspaceId -> view.profile)) {
      if view.phase == CreationPhase.Pending && view.reason.contains(CanvasReasons.LookupUnresolved) then
        view.copy(phase = CreationPhase.Uncertain)
      else view
    }

  def plant(p: Plant, uuid: String, nowMillis: Long): PlantOutcome =
    if !plantChoices(p.actor, p.forestId).contains(p.workspaceId -> p.profile) then PlantOutcome.Unavailable
    else
      val result = pg.plant(p, uuid, nowMillis)
      result.copy(view = result.view.flatMap(visible(p.actor, _)))

  def status(actor: ActorId, forest: ForestId, key: CommandId) =
    pg.status(actor, forest, key).flatMap(visible(actor, _))
  def reconcile(forest: ForestId, uuid: String) = pg.reconcile(forest, uuid)
  def takeWork(forest: ForestId, limit: Int, now: Long) = pg.takeWork(forest, limit, now)
  def abandoned(forest: ForestId, through: Long, limit: Int) =
    pg.abandoned(forest, through - 10000L, limit)

  def settle(forest: ForestId, uuid: String, attempt: Long, outcome: SettleOutcome, now: Long): SettleReply =
    outcome match
      case SettleOutcome.Uncertain(_) => jdbc { c =>
        val changed = M9Authority.query(c, """UPDATE creations SET settle_reason='lookupUnresolved',
          dispatched_at=GREATEST(dispatched_at,?::bigint) WHERE forest_id=? AND uuid=? AND attempts=?::bigint
          AND dispatch_state='dispatched' AND phase='pending' RETURNING 1""",
          List(now.toString, forest.value, uuid, attempt.toString))(_.getInt(1))
        if changed == List(1) then SettleReply.Settled(CreationPhase.Uncertain) else SettleReply.Stale
      }
      case _ => pg.settle(forest, uuid, attempt, outcome, now)
  def close(): Unit = ()

/** A producer can supply lifecycle metadata but cannot submit messages,
  * history labels, other workspaces, profile mappings or ownership data. */
private[server] final class M9Metadata(pg: PgStore, settings: M9Settings) extends IngestStore:
  private def canvas(n: NodeId): Boolean =
    n.value.startsWith("canvas:") && Validate.isCanonicalUuid(n.value.drop(7))

  private[server] def allowed(e: IngestEvent): Boolean =
    canvas(e.node) && e.transcript.isEmpty && e.source.isEmpty && (e.data match
      case EventData.Fields(f, HistoryLabels(None,None)) =>
        val blank = FieldsData()
        e.kind match
          case EventKind.Create => f.conversation.contains(e.node.value.drop(7)) && f.parent.forall(canvas) &&
            f == FieldsData(parent=f.parent, conversation=f.conversation, state=f.state, activity=f.activity)
          case EventKind.Link => f.parent.exists(canvas) && f == blank.copy(parent=f.parent)
          case EventKind.Metadata => (f.archived.isDefined && f == blank.copy(archived=f.archived)) ||
            f == blank.copy(metadata=Map(MetadataField.Workspace -> settings.workspace))
          case EventKind.Turn | EventKind.Outcome => f.state.isDefined && f.progress.contains(e.t) &&
            f == blank.copy(state=f.state, activity=f.activity, progress=f.progress)
          case _ => false
      case _ => false)

  // A metadata credential alone is not a discovery authority. Both ends of
  // every edge must already be witnessed by the scoped native enumerator.
  private def witnessed(batch: List[IngestEvent]): Boolean =
    val ids = batch.flatMap { event =>
      val parents = event.data match
        case EventData.Fields(f, _) => f.parent.toList
        case _ => Nil
      (event.node :: parents).map(_.value.drop(7))
    }.distinct
    val params = List.fill(ids.length)("?").mkString(",")
    val sql = s"""SELECT uuid FROM (
        SELECT uuid FROM m9.native_receipts JOIN m9.reservations USING(uuid)
        JOIN m9.scope d USING(scope_id) WHERE d.enabled AND scope_id::text=? AND d.workspace=?
        UNION SELECT uuid FROM m9.descendants JOIN m9.scope d USING(scope_id)
        WHERE d.enabled AND scope_id::text=? AND d.workspace=?) visible WHERE uuid IN ($params)"""
    val scope = List(settings.scope, settings.workspace)
    Using.resource(DriverManager.getConnection(pg.url, pg.user, pg.password)) { c =>
      M9Authority.query(c,sql,scope ++ scope ++ ids)(_.getString(1)).toSet == ids.toSet
    }

  def accept(forestId: ForestId, batch: List[IngestEvent]): Either[IngestError, IngestResult] =
    if forestId.value != "main" || batch.isEmpty || batch.size > 100 || !batch.forall(allowed) || !witnessed(batch) then
      Left(IngestError.UnavailableScope)
    else pg.accept(forestId, batch)
  def ingestEvent(forestId: ForestId, id: EventId) = pg.ingestEvent(forestId, id)
  def ingestNode(forestId: ForestId, node: NodeId) = pg.ingestNode(forestId, node)
  def ingestManaged(forestId: ForestId, conversation: ConversationId) = pg.ingestManaged(forestId, conversation)

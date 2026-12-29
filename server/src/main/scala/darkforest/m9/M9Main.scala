package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Ref, Resource}
import cats.effect.std.Semaphore
import cats.syntax.all.*
import darkforest.core.*
import darkforest.core.ingest.Validate.isCanonicalUuid
import darkforest.postgres.{Migrations, PgStore}
import fs2.concurrent.SignallingRef
import java.nio.file.Paths
import java.sql.Connection
import scala.util.Using

private[server] final case class M9Settings(config: PrivateConfig, scope: String):
  val workspace = config.mirrorWorkspace.get
  val canvas = config.canvasOrigin.get
  require(config.mode == PrivateMode.Plant && config.forestId == "main" && isCanonicalUuid(scope))
  require(canvas != config.authority && config.bindHost == "127.0.0.1")

private[server] object M9Settings:
  val Workspace = PgStore.MirrorWorkspaceId
  private val Keys = Set("DF_M9_ENABLE", "DF_M9_ORIGIN", "DF_M9_CANVAS_ORIGIN", "DF_M9_SCOPE", "DF_M9_WORKSPACE")
  def parse(env: Map[String, String]): Option[M9Settings] =
    if env.keySet.filter(_.startsWith("DF_")) != Keys || env("DF_M9_ENABLE") != "live-create" then None
    else for
      site <- PrivateAuthority.parse(env("DF_M9_ORIGIN"))
      canvas <- PrivateAuthority.parse(env("DF_M9_CANVAS_ORIGIN"))
      scope = env("DF_M9_SCOPE")
      workspace = env("DF_M9_WORKSPACE")
      if site != canvas && isCanonicalUuid(scope) && workspace.length <= 1024 &&
        workspace.matches("(/[A-Za-z0-9._-]+)+") && !workspace.split('/').exists(s => s == "." || s == "..")
    yield M9Settings(PrivateConfig(PrivateMode.Plant, site,
      "jdbc:postgresql://m9-db:5432/darkforest_m9", "darkforest_m9_app",
      "/run/secrets/m9_pg_password", "/run/secrets/m9_ingest_token", Paths.get("/app/m9-web"),
      "127.0.0.1", 8099, "main", 4, 3600, 250, Some(workspace), Some(canvas)), scope)

/** A separate entry point. Never runs migrations, seeds a user, issues a
  * session, enables management or attempts to promote a read-only database. */
object M9Main extends IOApp:
  def run(args: List[String]): IO[ExitCode] =
    val refused = IO(Console.err.println("M9 private runtime refused" )).as(ExitCode.Error)
    if args.nonEmpty then refused
    else M9Settings.parse(sys.env) match
      case None => refused
      case Some(s) => (for
        password <- PrivateSecrets.readRequired(s.config.pgPasswordPath)
        ingest <- PrivateSecrets.readRequired(s.config.ingestTokenPath)
        _ <- IO(require(ingest.length >= 32 && ingest != password))
        code <- resources(s, password, ingest, new M9Https(s.canvas)).use(_ => IO.never[ExitCode])
      yield code).handleErrorWith(_ => refused)

  private[server] def resources(s: M9Settings, password: String, ingest: String,
      transport: M9Transport): Resource[IO, Int] =
    val cfg = s.config.toServerConfig(password, Some(ingest))
    val forest = ForestId(cfg.forestId)
    for
      pool <- JdbcPool.make(cfg.dbConcurrency, cfg.pgUrl, cfg.pgUser, password)
      access = new M9Authority(s, pool)
      _ <- Resource.eval(access.ready.flatMap(ok => IO(require(ok))))
      profiles <- Resource.eval(access.profiles)
      pg <- Resource.make(IO.blocking(new PgStore(cfg.pgUrl, cfg.pgUser, password,
        liveWindowLanes = cfg.dbConcurrency, plantConfig = profiles,
        mirrorWorkspace = Some(s.workspace), verifiedBindings = true)))(p => IO.blocking(p.close()))
      creation = new M9Creations(pg, s)
      store = new PrivatePlantFence(pg, Some(new M9Metadata(pg, s)), creation)
      hub <- Hub.resource
      permits <- Resource.eval(Semaphore[IO](cfg.dbConcurrency.toLong))
      changes <- Resource.eval(SignallingRef.of[IO, Long](0L))
      ready <- Resource.eval(Ref.of[IO, Boolean](false))
      peers <- Resource.eval(PeerBucketRegistry.create(4096))
      runtime = PrivateRuntime(PrivateMode.Plant, s.config.authority, access.ready, Some(s.canvas))
      reads = new M9Reads(JdbcForestReads(pool, forest))
      deps = ServerDeps(store, reads, access.sessions, cfg, permits, changes, ready, hub, peers,
        privateRuntime = Some(runtime))
      adapter = new M9Canvas(s, access.resolve, transport)
      _ <- CreationWorker.resource(CreationWorker.WorkerContext(forest, creation, adapter, permits,
        pollMs = 250, backoffMaxMs = 2000, recoverMs = 15000, callTimeoutMs = 2000,
        plantConfig = profiles))
      port <- ServerApp.start(deps, hub)
    yield port

private final class M9Reads(base: ForestReads) extends ForestReads:
  def workspacesFor(actor: ActorId) = base.workspacesFor(actor).map(_.filter(_ == M9Settings.Workspace))
  def grantsFor(actor: ActorId) = base.grantsFor(actor).map(_.filter(Set("Read", "Claim", "Plant")))
  def snapshot(actor: ActorId, rowLimit: Int) = IO.pure(WindowSnapshot(0L, Nil))

/** Gateway and Canvas use the same individually provisioned row. M9 never
  * authenticates a session by actor alone. Ambiguous results are refusals. */
private[server] final class M9Authority(s: M9Settings, pool: JdbcPool):
  private val scope = List(s.scope, s.workspace, s.canvas.origin)
  private val scoped = "scope_id::text=? AND workspace=? AND canvas_origin=?"
  private def rows[A](sql: String, values: List[String])(read: java.sql.ResultSet => A): IO[List[A]] =
    pool.use(conn => IO.blocking(M9Authority.query(conn, sql, values)(read)))

  val sessions = new PrivateGatewaySessionResolver(digest =>
    rows(s"SELECT actor,expires_at FROM m9.active WHERE $scoped AND token_digest=? LIMIT 2", scope :+ digest)(
      r => (r.getString(1), r.getTimestamp(2).toInstant)).map {
        case one :: Nil => Some(one)
        case _ => None
      })

  def resolve(uuid: String, alias: String): IO[Option[M9Target]] =
    rows(s"SELECT identity_ref::text,profile_id FROM m9.dispatch WHERE $scoped AND uuid=? AND profile=? LIMIT 2",
      scope ++ List(uuid, alias))(r => M9Target(r.getString(1), r.getString(2))).map {
      case target :: Nil => Some(target)
      case _ => None
    }

  def ready: IO[Boolean] = pool.use(c => IO.blocking {
    Migrations.applied(c) == Migrations.M9LiveVersions.toSet &&
      M9Authority.query(c, s"""SELECT enabled FROM m9.scope WHERE $scoped AND enabled
        AND EXISTS (SELECT FROM public.workspaces WHERE workspace_id='mirror' AND forest_id='main')
        AND NOT EXISTS (SELECT FROM public.workspaces WHERE workspace_id<>'mirror' OR forest_id<>'main')
        AND (SELECT count(*) FROM pg_trigger WHERE tgrelid='public.creations'::regclass
          AND tgname IN ('m9_bind','m9_check_confirmation') AND tgenabled IN ('O','A'))=2""", scope)(_.getBoolean(1)) == List(true)
  }).handleError(_ => false)

  // This is a startup upper bound only. SQL checks the current profile grant at
  // every choice, reservation and execution. New grants require a config reload.
  def profiles: IO[CreationConfig] =
    rows("SELECT actor,alias FROM m9.profile_access ORDER BY actor,alias LIMIT 4097", Nil)(
      r => ActorId(r.getString(1)) -> r.getString(2)).map { pairs =>
        require(pairs.size <= 4096)
        val ws = WorkspaceId(M9Settings.Workspace)
        val grants = pairs.groupMap(_._1)(_._2).map { case (actor, profiles) =>
          require(profiles.size <= 16)
          actor -> Map(ws -> profiles.toSet)
        }
        CreationConfig(Set(ws), pairs.map(_._2).toSet, grants)
      }

private[server] object M9Authority:
  def query[A](conn: Connection, sql: String, values: List[String])(read: java.sql.ResultSet => A): List[A] =
    Using.resource(conn.prepareStatement(sql)) { st =>
      st.setQueryTimeout(5)
      values.zipWithIndex.foreach { case (value, n) => st.setString(n + 1, value) }
      Using.resource(st.executeQuery()) { rs =>
        val result = List.newBuilder[A]
        while rs.next() do result += read(rs)
        result.result()
      }
    }

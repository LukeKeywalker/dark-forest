package darkforest.server

import cats.effect.{ExitCode, IO, IOApp, Resource}
import cats.syntax.all.*
import darkforest.core.*
import darkforest.postgres.{Migrations, PgStore, PgTestEnv}
import darkforest.wire.M9Receipt
import java.nio.file.{Files, Paths}
import java.sql.{Connection, DriverManager}
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import scala.util.Using

/** Foreground guarded synthetic fixture only. Real M9 entry, private routing,
  * gateway digests, PG, worker, wire and Scala.js. Only Canvas and login
  * issuance are fixtures. No request goes to an actual Canvas server. */
object M9Scenario extends IOApp.Simple:
  private val scope = UUID.randomUUID().toString
  private val childId = UUID.randomUUID().toString
  private val actor = ActorId("first")
  private val other = ActorId("second")
  private val forest = ForestId("main")
  private val ws = WorkspaceId("mirror")
  private val path = "/synthetic/m9"
  private val users = List(actor, other, ActorId("reader"))
  private val cookies = users.map(_ => SessionTokens.newToken())
  private val refs = users.map(_ => UUID.randomUUID().toString)
  private val posts = new AtomicInteger(0)
  private val gets = new AtomicInteger(0)
  private var stage = "setup"
  private def jdbc[A](f: Connection => A): A =
    val db = PgTestEnv.get
    Using.resource(DriverManager.getConnection(db.url, db.user, db.password))(f)
  private def sql(text: String): Unit = jdbc(c => Using.resource(c.createStatement())(_.execute(text)))
  private def count(text: String): Int = jdbc(c => M9Authority.query(c,text,Nil)(_.getInt(1)).head)
  private def setup(): Unit =
    jdbc { c => c.setAutoCommit(false); Migrations.migrate(c, Migrations.M9LiveVersions) }
    sql("""CREATE SCHEMA private_auth;
      CREATE TABLE private_auth.sessions(token_digest text PRIMARY KEY, actor text NOT NULL,
        expires_at timestamptz NOT NULL, revoked_at timestamptz);
      INSERT INTO forests(forest_id) VALUES ('main');
      INSERT INTO workspaces VALUES ('main','mirror');""")
    stage = "authority"
    sql(Files.readString(Paths.get("tools/m9/authority.sql")))
    sql(s"""INSERT INTO m9.scope VALUES(true,'$scope','$path','https://canvas.invalid',true);
       INSERT INTO m9.profiles VALUES ('studio','test-profile');""")
    users.indices.foreach { i =>
      val name = users(i).value
      val digest = SessionTokens.sha256Hex(cookies(i))
      sql(s"""INSERT INTO private_auth.sessions VALUES ('$digest','$name',now()+interval '20 minutes',NULL);
        INSERT INTO m9.individuals VALUES ('$name','individual-$i','${refs(i)}','$digest',true);
        INSERT INTO membership_grants VALUES ('main','$name','mirror','Read');""")
      if i < 2 then sql(s"""INSERT INTO membership_grants VALUES ('main','$name','mirror','Claim'),('main','$name','mirror','Plant');
        INSERT INTO m9.profile_access VALUES ('$name','studio');""")
    }

  private def receipt(uuid: String): String = ujson.Obj("id" -> uuid,"parent" -> ujson.Null,
    "created" -> true, "scope" -> scope, "workspace" -> path, "profile_id" -> "test-profile").render()
  private def record(uuid: String): Unit =
    sql(s"INSERT INTO m9.native_attempts VALUES('$uuid'); INSERT INTO m9.native_receipts(uuid) VALUES('$uuid')")

  private object LostResponse extends M9Transport:
    def exchange(create: Boolean, uuid: String, identityRef: String): IO[Option[String]] = IO.blocking {
      require(identityRef == refs.head && UUID.fromString(uuid).toString == uuid)
      if create then
        require(posts.incrementAndGet() == 1)
        record(uuid)
        sql(s"INSERT INTO m9.descendants(uuid,scope_id) VALUES('$childId','$scope')")
        throw new CanvasIoError("synthetic response lost")
      gets.incrementAndGet()
      require(count(s"SELECT count(*) FROM m9.native_receipts WHERE uuid='$uuid'") == 1)
      Some(receipt(uuid))
    }

  private def databaseChecks(s: M9Settings): IO[Unit] =
    val db = PgTestEnv.get
    val cfg = CreationConfig(Set(ws), Set("studio"), Map(actor -> Map(ws -> Set("studio"))))
    def open = Resource.make(IO.blocking(new PgStore(db.url, db.user, db.password,
      plantConfig=cfg, mirrorWorkspace=Some(path), verifiedBindings=true)))(pg => IO(pg.close()))
    val p = Plant(forest, actor, CommandId("same-intent"), ws, "studio")
    val clock = System.currentTimeMillis()
    def random = UUID.randomUUID().toString
    for
      _ <- IO { stage = "race" }
      job <- open.use { pg =>
        val store = new M9Creations(pg,s)
        List.fill(4)(IO.blocking(store.plant(p,random,clock))).parSequence.flatMap { replies => IO.blocking {
          require(replies.count(!_.replayed) == 1 && replies.flatMap(_.view.map(_.uuid)).distinct.size == 1)
          require(store.status(other,forest,p.commandId).isEmpty)
          require(store.plant(p.copy(profile="unregistered"),random,clock).view.isEmpty)
          require(store.plant(p.copy(workspaceId=WorkspaceId("elsewhere")),random,clock).view.isEmpty)
          require(store.plant(p.copy(actor=users.last),random,clock).view.isEmpty)
          val work = store.takeWork(forest,1,clock).head
          require(store.takeWork(forest,1,clock).isEmpty && pg.lookup(actor,work.conversationId).isEmpty)
          require(pg.verifiedBinding(forest,work.uuid).exists(_.identityRef == refs.head))
          stage = "receipt-fence"
          require(scala.util.Try(store.settle(forest,work.uuid,work.attempt,SettleOutcome.Confirmed,clock)).isFailure)
          require(pg.lookup(actor,work.conversationId).isEmpty)
          store.settle(forest,work.uuid,work.attempt,SettleOutcome.Uncertain("lookupUnresolved"),clock)
          require(store.status(actor,forest,p.commandId).exists(_.phase == CreationPhase.Uncertain))
          record(work.uuid)
          work
        }}
      }
      _ <- IO { stage = "restart" }
      _ <- open.use { pg => IO.blocking {
        val store = new M9Creations(pg,s)
        require(store.abandoned(forest,clock+20000L,1) == List(job))
        require(store.settle(forest,job.uuid,job.attempt,SettleOutcome.Confirmed,clock+1) == SettleReply.Settled(CreationPhase.Confirmed))
        val cid = job.conversationId
        def own = pg.lookup(other,cid).get
        require(own.ownership == Ownership.Owned(actor) && own.claimRev == 1L)
        stage = "release"
        def command(a: ActorId, intent: Intent) = pg.submit(Command(forest,a,CommandId(random),cid,intent)).reply
        require(command(other,Intent.Release(1)) != Reply.Released(2))
        require(command(actor,Intent.Release(1)) == Reply.Released(2))
        require(store.plant(p,random,clock).replayed)
        require(store.settle(forest,job.uuid,job.attempt,SettleOutcome.Confirmed,clock+2) == SettleReply.Stale)
        require(own.ownership == Ownership.Unowned && own.claimRev == 2)
        require(command(other,Intent.Claim(2)) == Reply.Claimed(3))
        command(actor,Intent.Release(1))
        require(own.ownership == Ownership.Owned(other) && own.claimRev == 3)
        require(store.abandoned(forest,clock+50000L,5).isEmpty)
        stage = "witness"
        val body = receipt(job.uuid)
        require(M9Receipt.matches(body,job.uuid,scope,path,"test-profile"))
        require(!M9Receipt.matches(body,random,scope,path,"test-profile"))
        require(!M9Receipt.matches(body,job.uuid,scope,path,"wrong"))
        require(!M9Receipt.matches(body.dropRight(1)+",\"created\":true}",job.uuid,scope,path,"test-profile"))
      }}
    yield ()

  private def browser(port: Int, ingest: String): IO[Unit] = IO.blocking {
    val child = new ProcessBuilder("node", "tools/m9/browser.mjs")
    child.redirectError(ProcessBuilder.Redirect.DISCARD)
    child.environment().keySet().removeIf(k => !Set("HOME","PATH","TMPDIR","M9_GUARDED_WEB").contains(k))
    val proc = child.start()
    try
      val body = ujson.Obj("port" -> port, "child" -> childId, "scope" -> scope, "tokens" -> ujson.Arr.from(cookies.map(ujson.Str(_))), "ingest" -> ingest)
      Using.resource(proc.getOutputStream)(_.write(body.render().getBytes("UTF-8")))
      require(proc.waitFor(150,java.util.concurrent.TimeUnit.SECONDS))
      val out = new String(proc.getInputStream.readNBytes(128), "UTF-8").trim
      if out.matches("[a-z-]{1,48}") then stage = out
      require(proc.exitValue() == 0 && out == "complete")
    finally
      if proc.isAlive then proc.destroyForcibly().waitFor()
  }

  def run: IO[Unit] = (for
    settings <- IO.blocking {
      val db = PgTestEnv.get
      require(db.url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/darkforest") && db.user == "darkforest")
      val web = Paths.get(sys.env("M9_GUARDED_WEB"))
      require(web.toRealPath() == web && web.getParent.getFileName.toString.startsWith("m4-M9-synthetic-"))
      val config = M9Settings.parse(Map("DF_M9_ENABLE" -> "live-create","DF_M9_SCOPE" -> scope,
        "DF_M9_ORIGIN" -> "https://forest.invalid", "DF_M9_CANVAS_ORIGIN" -> "https://canvas.invalid",
        "DF_M9_WORKSPACE" -> path)).get
      setup()
      config.copy(config=config.config.copy(port=0, pgUrl=db.url, pgUser=db.user, assetRoot=web))
    }
    _ <- databaseChecks(settings)
    _ <- IO { stage = "runtime" }
    ingest = SessionTokens.newToken()
    _ <- M9Main.resources(settings,PgTestEnv.get.password,ingest,LostResponse).use { port =>
      IO { stage = "browser" } *> browser(port,ingest)
    }
    _ <- IO.blocking {
      stage = "audit"
      require(posts.get == 1 && gets.get == 1)
      require(count("SELECT count(*) FROM creations WHERE phase='confirmed' AND attempts=1") == 2)
      require(count("SELECT count(*) FROM conversations WHERE owner_id='first' AND claim_rev=1") == 1)
      require(count("SELECT count(*) FROM conversations WHERE owner_id='second' AND claim_rev=3") == 1)
      require(count(s"SELECT count(*) FROM conversations WHERE conversation_id='canvas:$childId' AND owner_id IS NULL AND claim_rev=0 AND NOT hidden") == 1)
      require(count("SELECT count(*) FROM conversations") == 3)
      println("m9-result:complete")
    }
  yield ()).handleErrorWith(_ => IO(println("m9-result:" + stage)) *> IO.raiseError(new IllegalStateException("synthetic gate failed")))

package darkforest.server

import cats.effect.{IO, IOApp}
import darkforest.postgres.{Migrations, PgTestEnv}
import java.nio.file.{Files, Paths}
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.sql.DriverManager
import javax.net.ssl.{SSLContext, TrustManagerFactory}
import scala.util.Using

/** Foreground guard-owned child. Real M9Main and HTTPS dispatcher. Test inputs
  * are a single localhost certificate and individually issued credentials
  * passed through an anonymous pipe. Nothing is printed except closed IPC. */
object M9Isolated extends IOApp.Simple:
  private def line = IO.blocking(Option(scala.io.StdIn.readLine()).getOrElse(""))
  private def tell(value: String) = IO { println("df-m9:" + value); System.out.flush() }

  private def init(): Unit =
    val db = PgTestEnv.get
    Using.resource(DriverManager.getConnection(db.url,db.user,db.password)) { c =>
      c.setAutoCommit(false)
      Migrations.migrate(c, Migrations.M9LiveVersions)
      Using.resource(c.createStatement()) { st =>
        st.execute("""CREATE SCHEMA private_auth;
          CREATE TABLE private_auth.sessions(token_digest text PRIMARY KEY, actor text NOT NULL,
            expires_at timestamptz NOT NULL, revoked_at timestamptz);""")
        st.execute(Files.readString(Paths.get("tools/m9/authority.sql")))
        // Independent, append-only observation of every owner transition in this
        // disposable fixture. Never supply or correct ownership in the probe.
        st.execute("""CREATE TABLE m9.observed(seq bigserial PRIMARY KEY, cid text, actor text, rev bigint);
          CREATE FUNCTION m9.capture() RETURNS trigger LANGUAGE plpgsql AS $$
          BEGIN
            IF TG_OP='INSERT' OR OLD.claim_rev IS DISTINCT FROM NEW.claim_rev THEN
              INSERT INTO m9.observed(cid,actor,rev) VALUES(NEW.conversation_id,NEW.owner_id,NEW.claim_rev);
            END IF;
            RETURN NEW;
          END $$;
          CREATE TRIGGER observed AFTER INSERT OR UPDATE ON conversations
            FOR EACH ROW EXECUTE FUNCTION m9.capture();""")
      }
      c.commit()
    }

  private def runtime(input: String): IO[Unit] =
    val j = ujson.read(input)
    val s = M9Settings.parse(Map("DF_M9_ENABLE" -> "live-create", "DF_M9_SCOPE" -> j("scope").str,
      "DF_M9_ORIGIN" -> j("forest").str,"DF_M9_CANVAS_ORIGIN" -> j("canvas").str,
      "DF_M9_WORKSPACE" -> j("workspace").str)).get
    val db = PgTestEnv.get
    val web = Paths.get(sys.env("M9_GUARDED_WEB"))
    require(s.canvas.host == "127.0.0.1" && s.config.authority.host == "127.0.0.1")
    val workspace = Paths.get(s.workspace)
    require(workspace.toRealPath() == workspace && workspace.startsWith(web.getParent))
    val cfg = s.copy(config=s.config.copy(port=0, pgUrl=db.url, pgUser=db.user, assetRoot=web))
    val ca = Paths.get(j("ca").str)
    require(ca.toRealPath() == ca && ca.startsWith(web.getParent))
    val cert = Using.resource(Files.newInputStream(ca))(in => CertificateFactory.getInstance("X.509").generateCertificate(in))
    val trust = KeyStore.getInstance(KeyStore.getDefaultType)
    trust.load(null,null)
    trust.setCertificateEntry("isolated",cert)
    val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tm.init(trust)
    val context = SSLContext.getInstance("TLS")
    context.init(null,tm.getTrustManagers,null)
    val https = new M9Https(s.canvas, ref => IO(j("delegates")(ref).str), Some(context.getSocketFactory))
    M9Main.resources(cfg,db.password,j("ingest").str,https).use { port =>
      tell("ready:" + port) *> line.flatMap(msg => IO(require(msg == "stop" || msg.isEmpty)))
    }

  def run: IO[Unit] = for
    _ <- IO.blocking {
      val db = PgTestEnv.get
      require(db.url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/darkforest") && db.user == "darkforest")
      val web = Paths.get(sys.env("M9_GUARDED_WEB"))
      require(web.toRealPath() == web && web.getParent.getFileName.toString.startsWith("m4-M9-isolated-"))
    }
    action <- line
    _ <- action match
      case "migrate" => IO.blocking(init()) *> tell("migrated")
      case "start" => line.flatMap(runtime)
      case _ => IO.raiseError(new IllegalArgumentException("unexpected mode"))
    _ <- tell("closed")
  yield ()

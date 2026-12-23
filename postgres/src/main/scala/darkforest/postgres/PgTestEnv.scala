package darkforest.postgres

import java.io.File
import scala.io.Source
import scala.util.Using

/**
 * Connection settings for the isolated PostgreSQL test lifecycle (contract.md §4). Reads
 * `DF_PG_URL`/`DF_PG_USER`/`DF_PG_PASSWORD` from the environment (set by `./verify laws` or the
 * gate), falling back to the gitignored `target/verification/pg.env` written by
 * `tools/engine/pg-lifecycle.sh start` (searched upwards from the working directory). Fails with a
 * clear message when neither is available — never silently skips.
 *
 * Lives in postgres main sources so the `laws` module (which depends on postgres) can reuse it.
 */
object PgTestEnv:

  final case class Config(url: String, user: String, password: String)

  def get: Config =
    val fromEnv =
      for
        u <- sys.env.get("DF_PG_URL")
        usr <- sys.env.get("DF_PG_USER")
        p <- sys.env.get("DF_PG_PASSWORD")
      yield Config(u, usr, p)
    fromEnv
      .orElse(readPgEnvFile())
      .getOrElse(
        throw new IllegalStateException(
          "PostgreSQL test environment missing: set DF_PG_URL/DF_PG_USER/DF_PG_PASSWORD or run " +
            "`./verify laws` (or `tools/engine/pg-lifecycle.sh start`) before PostgreSQL tests."))

  private def readPgEnvFile(): Option[Config] =
    findPgEnv().flatMap { file =>
      val props =
        Using(Source.fromFile(file)) { src =>
          src.getLines().flatMap { line =>
            val idx = line.indexOf('=')
            if idx <= 0 then None else Some(line.take(idx).trim -> line.drop(idx + 1).trim)
          }.toMap
        }.getOrElse(Map.empty)
      for
        u <- props.get("DF_PG_URL")
        usr <- props.get("DF_PG_USER")
        p <- props.get("DF_PG_PASSWORD")
      yield Config(u, usr, p)
    }

  private def findPgEnv(): Option[File] =
    @annotation.tailrec
    def loop(dir: File): Option[File] =
      if dir == null then None
      else
        val candidate = new File(dir, "target/verification/pg.env")
        if candidate.isFile then Some(candidate) else loop(dir.getParentFile)
    loop(new File(sys.props.getOrElse("user.dir", ".")).getAbsoluteFile)
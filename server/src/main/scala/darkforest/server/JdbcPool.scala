package darkforest.server

import cats.effect.{IO, Resource}

import java.sql.Connection
import java.util.Properties
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A small, bounded JDBC connection pool (rewrite plan §1: "a small JDBC pool with the
 * PostgreSQL driver"). Size is fixed at construction (= `DF_DB_CONCURRENCY`), so blocking DB
 * IO is bounded by construction; every borrow/run/return happens on the CE blocking executor.
 *
 * Used by the server-side reads (`JdbcForestReads`, `JdbcSessionStore`). A's `PgStore` owns
 * its own connection handling for the store algebra; this pool never shares connections
 * with it.
 */
final class JdbcPool private (
    size: Int,
    url: String,
    user: String,
    password: String,
    queue: ArrayBlockingQueue[Connection],
):

  /** Borrow a connection, run `f`, always return it (dead connections are replaced). */
  def use[A](f: Connection => IO[A]): IO[A] =
    borrow.bracket(connection => f(connection))(connection => returnConnection(connection))

  /** Run `f` in a transaction (autoCommit off; commit on success, rollback on failure). */
  def inTransaction[A](f: Connection => IO[A]): IO[A] =
    use { connection =>
      IO(connection.setAutoCommit(false)) *>
        f(connection).attempt.flatMap {
          case Right(value) => IO(connection.commit()).as(value)
          case Left(error) => IO(connection.rollback()).attempt *> IO.raiseError[A](error)
        }.guarantee(IO(connection.setAutoCommit(true)))
    }

  def close(): IO[Unit] = IO.blocking {
    var remaining = size
    while remaining > 0 do
      Option(queue.poll(0, TimeUnit.MILLISECONDS)).foreach(JdbcPool.closeQuietly)
      remaining -= 1
  }

  private def borrow: IO[Connection] = IO.blocking {
    val connection = queue.poll(5, TimeUnit.SECONDS)
    if connection == null then throw java.sql.SQLException("JDBC pool borrow timeout")
    else if !connection.isValid(2) then
      JdbcPool.closeQuietly(connection)
      JdbcPool.open(url, user, password)
    else connection
  }

  private def returnConnection(connection: Connection): IO[Unit] = IO.blocking {
    val usable = if connection.isValid(1) then connection else JdbcPool.open(url, user, password)
    queue.put(usable)
    ()
  }

object JdbcPool:

  /**
   * Create the pool eagerly (fail-fast on an unreachable database) and close everything on
   * release. Targets are loopback-only by configuration (see [[ServerConfig]]).
   */
  def make(size: Int, url: String, user: String, password: String): Resource[IO, JdbcPool] =
    Resource.make(
      IO blocking {
        val queue = new ArrayBlockingQueue[Connection](size)
        var opened = 0
        try
          while opened < size do
            queue.put(open(url, user, password))
            opened += 1
        catch
          case scala.util.control.NonFatal(error) =>
            // Do not leak the connections opened so far.
            var drained = queue.size()
            while drained > 0 do
              Option(queue.poll()).foreach(closeQuietly)
              drained -= 1
            throw error
        new JdbcPool(size, url, user, password, queue)
      }
    )(pool => pool.close())

  private def open(url: String, user: String, password: String): Connection =
    val properties = new Properties()
    if user.nonEmpty then properties.put("user", user)
    if password.nonEmpty then properties.put("password", password)
    val connection = java.sql.DriverManager.getConnection(url, properties)
    connection.setAutoCommit(true)
    connection

  private[server] def closeQuietly(connection: Connection): Unit =
    try connection.close() catch case _: Throwable => ()

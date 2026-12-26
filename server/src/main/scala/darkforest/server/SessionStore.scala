package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*

/**
 * Synthetic individual test sessions (M0 assumption: production IdP unresolved;
 * browser/contract.md §6, server/contract.md §3).
 *
 * A session binds an opaque server-issued token to one seed actor (`ana`/`ben`/`rae`). The
 * raw token is only ever returned to the caller (the cookie); stores keep the SHA-256 hash.
 * Sessions expire (TTL) and the backing store is bounded.
 */
final case class IssuedSession(rawToken: String, actor: String, expiresAt: Instant):
  def ttlSeconds: Long = math.max(0, expiresAt.getEpochSecond - Instant.now().getEpochSecond)

object SessionTokens:
  private val random = new SecureRandom()
  private val encoder = Base64.getUrlEncoder.withoutPadding()

  def newToken(): String =
    val bytes = new Array[Byte](32)
    random.nextBytes(bytes)
    encoder.encodeToString(bytes)

  def sha256Hex(raw: String): String =
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes("UTF-8"))
    digest.map(byte => f"${byte & 0xff}%02x").mkString

trait SessionStore:
  /** Issue a session for `actor`; returns the raw token (cookie value) and expiry. */
  def issue(actor: String, ttl: FiniteDuration): IO[IssuedSession]

  /** Resolve a raw token to its actor, or None when unknown/expired. */
  def resolve(rawToken: String): IO[Option[String]]

  /**
   * Expiry of a live session token, or None when unknown/expired. Used by progressive
   * sockets for bounded re-authentication (reauth session expiry); M1 sockets never call
   * it, so M1 behaviour is unchanged.
   */
  def expiresAt(rawToken: String): IO[Option[Instant]]

  /** Current live session count (bounded-store health). */
  def liveCount: IO[Int]

/**
 * Test/harness session store: in-memory, bounded, deterministic. Used by server tests and by
 * harnesses that want "restart keeps cookie" (same instance) or "restart loses cookie"
 * (fresh instance ⇒ re-login) semantics without PG.
 */
final class InMemorySessionStore(maxSessions: Int = 4096) extends SessionStore:
  private val entries = new ConcurrentHashMap[String, (String, Instant)]()

  def issue(actor: String, ttl: FiniteDuration): IO[IssuedSession] = IO {
    purgeExpired()
    while entries.size() >= maxSessions do evictOldest()
    val raw = SessionTokens.newToken()
    val expiresAt = Instant.now().plusNanos(ttl.toNanos)
    entries.put(SessionTokens.sha256Hex(raw), (actor, expiresAt))
    IssuedSession(raw, actor, expiresAt)
  }

  def resolve(rawToken: String): IO[Option[String]] = IO {
    if rawToken.isEmpty || rawToken.length > 256 then None
    else
      Option(entries.get(SessionTokens.sha256Hex(rawToken))).flatMap { case (actor, expiresAt) =>
        if expiresAt.isAfter(Instant.now()) then Some(actor) else None
      }
  }

  def expiresAt(rawToken: String): IO[Option[Instant]] = IO {
    if rawToken.isEmpty || rawToken.length > 256 then None
    else
      Option(entries.get(SessionTokens.sha256Hex(rawToken))).flatMap { case (_, expiresAt) =>
        if expiresAt.isAfter(Instant.now()) then Some(expiresAt) else None
      }
  }

  def liveCount: IO[Int] = IO {
    purgeExpired()
    entries.size()
  }

  private def purgeExpired(): Unit =
    val now = Instant.now()
    entries.values().asScala.filter(_._2.isBefore(now)).foreach(entry => entries.remove(entry._1))

  private def evictOldest(): Unit =
    val oldestKey = entries.asScala.minByOption(_._2._2).map(_._1)
    oldestKey.foreach(entries.remove)

/**
 * PG-backed session store: sessions survive app restarts against the same disposable DB
 * (server/contract.md §3.4). The table is server-owned (`df_server_test_sessions`),
 * synthetic-only, created idempotently (`CREATE TABLE IF NOT EXISTS`).
 */
final class JdbcSessionStore(pool: JdbcPool, maxSessions: Int = 4096) extends SessionStore:

  private val Table = "df_server_test_sessions"

  def init: IO[Unit] =
    pool.use { connection =>
      IO.blocking {
        val statement = connection.createStatement()
        try
          statement.execute(
            s"""CREATE TABLE IF NOT EXISTS $Table (
               |  token_hash CHAR(64) PRIMARY KEY,
               |  actor VARCHAR(64) NOT NULL,
               |  created_at TIMESTAMPTZ NOT NULL,
               |  expires_at TIMESTAMPTZ NOT NULL
               |)""".stripMargin)
          statement.execute(s"CREATE INDEX IF NOT EXISTS ${Table}_expires ON $Table (expires_at)")
        finally statement.close()
      }
    }

  def issue(actor: String, ttl: FiniteDuration): IO[IssuedSession] =
    pool.inTransaction { connection =>
      IO {
        val now = Instant.now()
        val expiresAt = now.plusNanos(ttl.toNanos)
        val raw = SessionTokens.newToken()
        val hash = SessionTokens.sha256Hex(raw)
        // Bounded: purge expired, then refuse to grow beyond the cap (evict oldest live).
        update(connection, s"DELETE FROM $Table WHERE expires_at < ?", List(now))
        val count = queryLong(connection, s"SELECT count(*) FROM $Table")
        if count >= maxSessions then
          update(connection,
            s"""DELETE FROM $Table WHERE token_hash IN (
               |  SELECT token_hash FROM $Table ORDER BY created_at ASC LIMIT ?)""".stripMargin,
            List(math.max(1, count - maxSessions + 1).toInt))
        update(connection,
          s"INSERT INTO $Table (token_hash, actor, created_at, expires_at) VALUES (?, ?, ?, ?)",
          List(hash, actor, now, expiresAt))
        IssuedSession(raw, actor, expiresAt)
      }
    }

  def resolve(rawToken: String): IO[Option[String]] =
    if rawToken.isEmpty || rawToken.length > 256 then IO.pure(None)
    else
      pool.use { connection =>
        IO.blocking {
          val statement = connection.prepareStatement(
            s"SELECT actor FROM $Table WHERE token_hash = ? AND expires_at > ?")
          try
            statement.setString(1, SessionTokens.sha256Hex(rawToken))
            statement.setObject(2, java.sql.Timestamp.from(Instant.now()))
            val result = statement.executeQuery()
            try if result.next() then Some(result.getString(1)) else None
            finally result.close()
          finally statement.close()
        }
      }

  def expiresAt(rawToken: String): IO[Option[Instant]] =
    if rawToken.isEmpty || rawToken.length > 256 then IO.pure(None)
    else
      pool.use { connection =>
        IO.blocking {
          val statement = connection.prepareStatement(
            s"SELECT expires_at FROM $Table WHERE token_hash = ? AND expires_at > ?")
          try
            statement.setString(1, SessionTokens.sha256Hex(rawToken))
            statement.setObject(2, java.sql.Timestamp.from(Instant.now()))
            val result = statement.executeQuery()
            try
              if result.next() then Some(result.getTimestamp(1).toInstant) else None
            finally result.close()
          finally statement.close()
        }
      }

  def liveCount: IO[Int] =
    pool.use { connection =>
      IO.blocking {
        val statement = connection.prepareStatement(
          s"SELECT count(*) FROM $Table WHERE expires_at > ?")
        try
          statement.setObject(1, java.sql.Timestamp.from(Instant.now()))
          val result = statement.executeQuery()
          try if result.next() then result.getInt(1) else 0
          finally result.close()
        finally statement.close()
      }
    }

  private def update(connection: java.sql.Connection, sql: String, params: List[Any]): Unit =
    val statement = connection.prepareStatement(sql)
    try
      params.zipWithIndex.foreach { case (value, index) =>
        // pgjdbc 42.7.7's setObject has no java.time.Instant branch ("Can't infer the SQL type"),
        // so timestamps are bound as java.sql.Timestamp at the JDBC boundary (e2e/diagnosis-500.md).
        statement.setObject(index + 1, value match
          case instant: Instant => java.sql.Timestamp.from(instant)
          case other            => other)
      }
      statement.executeUpdate()
    finally statement.close()

  private def queryLong(connection: java.sql.Connection, sql: String): Long =
    val statement = connection.prepareStatement(sql)
    try
      val result = statement.executeQuery()
      try if result.next() then result.getLong(1) else 0L
      finally result.close()
    finally statement.close()

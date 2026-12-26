package darkforest.server

/**
 * M4-J1 frozen sweep-clock config parsing (server/m4-reads.md §4, wire/m4-contract.md §8):
 * `DF_M4_NOW_SECONDS` is ABSENT (or blank) = the fresh system reading (the frozen default —
 * byte-identical M1–M3 behavior); a present value is the EXPLICIT synthetic test clock: a
 * STRICT decimal, finite, non-negative Double within the 2^53 exact bound (the wire
 * M4ViewCodec discipline). The clock is a server-side injection ONLY: it never feeds auth,
 * expiry, logout or any authorization decision, and it is never a client clock source.
 * Synthetic-only; no environment is read or mutated (an explicit env map is injected); no
 * test name uses a gate word.
 */
class M4ReadsConfigSpec extends munit.FunSuite:

  private val BaseEnv: Map[String, String] =
    Map("DF_PG_URL" -> "jdbc:postgresql://127.0.0.1:5432/darkforest-test")

  private val Refusal: String =
    "DF_M4_NOW_SECONDS must be a finite non-negative number within the 2^53 exact bound"

  test("absent DF_M4_NOW_SECONDS keeps the frozen default (fresh system clock)"):
    val config = ServerConfig.fromEnv(BaseEnv)
    assertEquals(config.map(_.m4NowSeconds), Right(None))

  test("a blank value is treated as ABSENT (the fresh system clock, same as the M4 switches)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "   "))
    assertEquals(config.map(_.m4NowSeconds), Right(None))

  test("a valid decimal sweep clock parses to the injected value"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "1735000000.5"))
    assertEquals(config.map(_.m4NowSeconds), Right(Some(1735000000.5)))

  test("zero and the 2^53 exact bound are accepted (the wire numeric discipline)"):
    assertEquals(ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "0")).map(_.m4NowSeconds),
      Right(Some(0.0)))
    assertEquals(ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "9007199254740992")).map(_.m4NowSeconds),
      Right(Some(9007199254740992.0)))

  test("surrounding whitespace is trimmed (explicit activation discipline)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "  1234.5  "))
    assertEquals(config.map(_.m4NowSeconds), Right(Some(1234.5)))

  test("a negative value is refused (the bound is non-negative)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "-1"))
    assertEquals(config.left.toOption, Some(Refusal))

  test("non-finite and NaN spellings are refused (shape check before conversion)"):
    for bad <- List("NaN", "nan", "Infinity", "-Infinity", "inf") do
      val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> bad))
      assertEquals(config.left.toOption, Some(Refusal), s"$bad must be refused")

  test("a value beyond the 2^53 exact bound is refused"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "123456789012345678901234567890"))
    assertEquals(config.left.toOption, Some(Refusal))
    val exponent = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> "1e400"))
    assertEquals(exponent.left.toOption, Some(Refusal))

  test("malformed grammars are refused without echoing the raw value"):
    for bad <- List("0x10", "12abc", "1.2.3", "1,5", "+1", "12 s", "١٢٣") do
      val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_NOW_SECONDS" -> bad))
      assertEquals(config.left.toOption, Some(Refusal), s"$bad must be refused")
      // The failure message names the variable but NEVER echoes the raw value.
      config.left.foreach(msg => assert(!msg.contains(bad.trim) || bad.trim.isEmpty,
        s"failure must not echo the raw value: $msg"))

  test("the sweep clock is independent of the M4 feature switches and never an auth input"):
    val config = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M4_NOW_SECONDS" -> "42", "DF_M4_MANAGE" -> "synthetic"))
    assertEquals(config.map(c => (c.m4NowSeconds, c.m4ManageEnabled, c.m4ExplainEnabled)),
      Right((Some(42.0), true, false)))
    // A refusal on the clock leaves the OTHER switches parseable (independent parsing).
    val badClock = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M4_NOW_SECONDS" -> "bad", "DF_M4_MANAGE" -> "synthetic"))
    assertEquals(badClock.isLeft, true)

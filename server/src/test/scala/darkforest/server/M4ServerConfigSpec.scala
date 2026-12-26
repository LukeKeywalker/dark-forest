package darkforest.server

/**
 * M4 config-switch parsing tests (server/m4-contract.md §2): `DF_M4_MANAGE` /
 * `DF_M4_EXPLAIN` are ABSENT = disabled (the fail-closed default), exactly `synthetic` =
 * the explicit synthetic injection, anything else is a configuration error. The two
 * switches parse INDEPENDENTLY (neither enables the other) and neither is ever a grant
 * source. Synthetic-only; no environment is read or mutated (an explicit env map is
 * injected); no test name uses a gate word.
 */
class M4ServerConfigSpec extends munit.FunSuite:

  private val BaseEnv: Map[String, String] =
    Map("DF_PG_URL" -> "jdbc:postgresql://127.0.0.1:5432/darkforest-test")

  test("absent M4 switches DISABLE both families (fail-closed default)"):
    val config = ServerConfig.fromEnv(BaseEnv)
    assert(config.isRight, s"base config must parse: $config")
    assertEquals(config.map(_.m4ManageEnabled), Right(false))
    assertEquals(config.map(_.m4ExplainEnabled), Right(false))

  test("DF_M4_MANAGE=synthetic enables ONLY management (independent switch)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_MANAGE" -> "synthetic"))
    assertEquals(config.map(_.m4ManageEnabled), Right(true))
    assertEquals(config.map(_.m4ExplainEnabled), Right(false))

  test("DF_M4_EXPLAIN=synthetic enables ONLY explanation (independent switch)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_EXPLAIN" -> "synthetic"))
    assertEquals(config.map(_.m4ManageEnabled), Right(false))
    assertEquals(config.map(_.m4ExplainEnabled), Right(true))

  test("both switches together enable both families (still never a grant source)"):
    val config = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M4_MANAGE" -> "synthetic", "DF_M4_EXPLAIN" -> "synthetic"))
    assertEquals(config.map(_.m4ManageEnabled), Right(true))
    assertEquals(config.map(_.m4ExplainEnabled), Right(true))

  test("any non-synthetic value is a configuration error (fail-fast, no echo)"):
    for bad <- List("true", "1", "enabled", "SYNTHETIC", " yes ", "production") do
      val manage = ServerConfig.fromEnv(BaseEnv + ("DF_M4_MANAGE" -> bad))
      assert(manage.isLeft, s"DF_M4_MANAGE=$bad must be refused")
      val explain = ServerConfig.fromEnv(BaseEnv + ("DF_M4_EXPLAIN" -> bad))
      assert(explain.isLeft, s"DF_M4_EXPLAIN=$bad must be refused")
      // The failure message names the variable but NEVER echoes the raw value.
      manage.left.foreach(msg => assert(!msg.contains(bad.trim) || bad.trim.isEmpty,
        s"failure must not echo the raw value: $msg"))

  test("a blank value is treated as ABSENT (disabled, same as the M3 mode discipline)"):
    val config = ServerConfig.fromEnv(BaseEnv ++ Map(
      "DF_M4_MANAGE" -> "  ", "DF_M4_EXPLAIN" -> ""))
    assertEquals(config.map(_.m4ManageEnabled), Right(false))
    assertEquals(config.map(_.m4ExplainEnabled), Right(false))

  test("surrounding whitespace around 'synthetic' is trimmed (explicit activation)"):
    val config = ServerConfig.fromEnv(BaseEnv + ("DF_M4_MANAGE" -> "  synthetic  "))
    assertEquals(config.map(_.m4ManageEnabled), Right(true))

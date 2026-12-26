package darkforest.server

import munit.FunSuite

/**
 * M5 ISOLATED DEMO mode gate (server/m5-demo.md §1) — worker L1. The `DF_DEMO_MODE`
 * parsing (absent = disabled fail-closed, exactly `synthetic` = enabled, ANY other value
 * refuses startup) and the PRIVATE runtime's refusal of the key (inherited-control gate;
 * the private runtime never serves demo APIs and never falls back to a picker).
 *
 * The route-level behavior of the gate (demo routes exist ONLY under the explicit mode
 * AND the wired registry; the private table never serves them) is exercised over real
 * HTTP/WS in DemoRoutesSpec/DemoWsSpec.
 */
class DemoConfigSpec extends FunSuite:

  private val BaseEnv: Map[String, String] =
    Map("DF_PG_URL" -> "jdbc:postgresql://127.0.0.1:5432/darkforest")

  test("DF_DEMO_MODE absent (or blank) => demo DISABLED (the frozen fail-closed default)") {
    assertEquals(ServerConfig.fromEnv(BaseEnv).map(_.demoModeEnabled), Right(false))
    assertEquals(
      ServerConfig.fromEnv(BaseEnv + ("DF_DEMO_MODE" -> "")).map(_.demoModeEnabled),
      Right(false),
      "blank counts as absent",
    )
    assertEquals(
      ServerConfig.fromEnv(BaseEnv + ("DF_DEMO_MODE" -> "   ")).map(_.demoModeEnabled),
      Right(false),
      "whitespace-only counts as absent",
    )
  }

  test("DF_DEMO_MODE=synthetic => demo ENABLED") {
    assertEquals(
      ServerConfig.fromEnv(BaseEnv + ("DF_DEMO_MODE" -> "synthetic")).map(_.demoModeEnabled),
      Right(true),
    )
  }

  test("unknown DF_DEMO_MODE values REFUSE startup (raw value never echoed)") {
    for bad <- List("demo", "Demo", "SYNTHETIC", "syntheticx", "true", "1", "mock", "enabled") do
      val result = ServerConfig.fromEnv(BaseEnv + ("DF_DEMO_MODE" -> bad))
      assert(result.isLeft, s"$bad must refuse")
      // Closed discipline: the failure names the control, never the raw value.
      val message = result.left.toOption.getOrElse("")
      assert(message.contains("DF_DEMO_MODE"), s"$bad failure must name the control")
      assert(!message.contains(bad.trim), s"$bad failure must not echo the raw value")
  }

  test("PrivateMain rejects ANY DF_DEMO_MODE value (inherited-control gate, closed refusal)") {
    val PrivateEnv = Map("DF_PRIVATE_ORIGIN" -> "https://forest.invalid")
    for value <- List("synthetic", "demo", "") do
      val result = PrivateConfig.fromEnv(PrivateEnv + ("DF_DEMO_MODE" -> value))
      assert(result.isLeft, s"DF_DEMO_MODE=$value must refuse in the private runtime")
      val message = result.left.toOption.getOrElse("")
      // CLOSED refusal: only the fixed permitted-surface constants are named; the
      // user-controlled key and ALL values are never echoed.
      assert(!message.contains("DF_DEMO_MODE"), "the inherited key name must not be echoed")
      // (An EMPTY value is contained in EVERY string — the echo check is meaningful
      // for non-empty values only; the closed refusal never echoes ANY value.)
      if value.nonEmpty then assert(!message.contains(value), "the value must not be echoed")
      assert(message.contains("DF_PRIVATE_MODE") && message.contains("DF_PRIVATE_ORIGIN"))
  }

  test("PrivateMain accepts its exact permitted surface (no demo key present)") {
    val result = PrivateConfig.fromEnv(Map("DF_PRIVATE_ORIGIN" -> "https://forest.invalid"))
    assert(result.isRight, "the permitted private surface must parse")
  }

  test("the private ServerConfig mapping never enables demo mode") {
    // PrivateMain.toServerConfig constructs ServerConfig DIRECTLY (fromEnv is never used
    // there): the demo field must stay at its fail-closed default there.
    val config = PrivateConfig.fromEnv(Map("DF_PRIVATE_ORIGIN" -> "https://forest.invalid"))
      .getOrElse(fail("parse"))
      .toServerConfig("synthetic-password", None)
    assert(!config.demoModeEnabled, "the private runtime must never enable the demo surface")
  }

  test("demo mode NEVER relaxes the loopback-only bind host (L2 verification)") {
    // The demo surface rides the FROZEN M1 bind-host validation: a non-loopback host
    // refuses startup even WITH the demo mode enabled; loopback hosts still parse.
    val demoEnv = BaseEnv + ("DF_DEMO_MODE" -> "synthetic")
    for bad <- List("0.0.0.0", "10.0.0.1", "example.com", "") do
      val result = ServerConfig.fromEnv(demoEnv + ("DF_BIND_HOST" -> bad))
      assert(result.isLeft, s"DF_BIND_HOST=$bad must refuse even in demo mode")
    assertEquals(
      ServerConfig.fromEnv(demoEnv + ("DF_BIND_HOST" -> "127.0.0.1")).map(_.bindHost),
      Right("127.0.0.1"))
    assertEquals(
      ServerConfig.fromEnv(demoEnv + ("DF_BIND_HOST" -> "localhost")).map(_.bindHost),
      Right("localhost"))
  }

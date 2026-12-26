package darkforest.server

import munit.FunSuite
import DemoTestSupport.*
import cats.effect.IO
import java.nio.file.Files

/**
 * M5 ISOLATED DEMO HTTP surface (server/m5-demo.md §3) — worker L1. Real Ember app on a
 * loopback random port over the injected in-memory TestForest: the demo shell marker,
 * the mode gate (disabled => the paths stay unknown), the STRICT binding exchange
 * (extra fields / role-actor injection / unknown account / content type / size /
 * origin), the no-cookie discipline, the 405 discipline, and the private-runtime
 * refusal (no demo APIs, no picker, ever). Synthetic-only; nothing outside the project
 * or temp dirs is ever touched.
 */
class DemoRoutesSpec extends FunSuite:

  test("demo mode DISABLED (frozen default): every demo path stays unknown (404)") {
    val assetRoot = Files.createTempDirectory("df-demo-routes-disabled")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html>")
      withDemoServer(ServerTestSupport.testConfig(assetRoot = Some(assetRoot))) { server =>
        // The DEFAULT config is demo-disabled: no registry wiring would happen in Main
        // either; the routes must 404 regardless (the gate is config AND registry).
        val config = server.deps.config
        assert(!config.demoModeEnabled)
        assertEquals(demoGet(server, "/dark-forest/demo").status, 404)
        assertEquals(demoGet(server, "/dark-forest/demo/").status, 404)
        // L3: the demo-disabled surface 404s EVERY method THROUGH respondAfterDrain
        // (the server drains the body BEFORE the asset fallback), so strict HTTP
        // clients read the 404 cleanly — BOTH an empty and a body-carrying POST are
        // asserted strictly (no tolerant catch).
        assertEquals(demoPost(server, "/dark-forest/demo/session", "",
          origin = Some(sameOrigin(server))).status, 404)
        assertEquals(demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""",
          origin = Some(sameOrigin(server))).status, 404)
        assertEquals(demoGet(server, "/dark-forest/demo/stream").status, 404)
        // The shell body must never leak (no marker anywhere).
        assert(!demoGet(server, "/dark-forest/demo").body.contains("darkforest-demo-mode"))
      }
    finally deleteTree(assetRoot)
  }

  test("demo shell: server-rendered marker + note, same-origin assets, 503 without asset root") {
    val assetRoot = Files.createTempDirectory("df-demo-routes-shell")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html>")
      withDemoServer(demoConfig(assetRoot = Some(assetRoot))) { server =>
        for path <- List("/dark-forest/demo", "/dark-forest/demo/") do
          val response = demoGet(server, path)
          assertEquals(response.status, 200, path)
          assert(response.body.contains("""<meta name="darkforest-demo-mode" content="synthetic" />"""),
            s"$path must carry the mount marker")
          assert(response.body.contains("demo only / not authentication"),
            s"$path must carry the explicit not-authentication note")
          // Same-origin assets under /dark-forest/ (the frozen asset surface serves them).
          // (Plain escaped strings: a `\"` inside a triple-quoted literal is a LITERAL
          // backslash + quote, which would never match the shell.)
          assert(response.body.contains("href=\"/dark-forest/style.css\""), path)
          assert(response.body.contains("src=\"/dark-forest/main.js\""), path)
          // NO cookie is ever set by the shell. (assert, not assertEquals: a failure
          // must never echo cookie values.)
          assert(response.setCookies.isEmpty, "the demo shell must not set a cookie")
      }
      // Without an asset root the shell cannot function: honest 503 (frozen discipline).
      withDemoServer(demoConfig(assetRoot = None)) { server =>
        assertEquals(demoGet(server, "/dark-forest/demo").status, 503)
      }
    finally deleteTree(assetRoot)
  }

  test("exchange: strict allowlist, extra-field/role-actor injection refused, no cookie") {
    withDemoServer(demoConfig()) { server =>
      // Valid choices: ana/ben/rae — exact, case-sensitive.
      for (choice, name, role) <- List(
          ("ana", "Ana", "worker"),
          ("ben", "Ben", "worker"),
          ("rae", "Rae", "read-only"),
        ) do
        val response = demoPost(server, "/dark-forest/demo/session",
          s"""{"account":"$choice"}""", origin = Some(sameOrigin(server)))
        assertEquals(response.status, 200, choice)
        val json = ujson.read(response.body)
        val token = json("binding").str
        assert(DemoBinding.parseSubprotocol(token).isDefined, s"$choice binding grammar")
        assertEquals(json("account").str, choice)
        assertEquals(json("actor").str, choice, "the server actor is the allowlist actor")
        assertEquals(json("role").str, role)
        assert(json("expiresIn").num > 0.0)
        // NO Set-Cookie, ever: the demo has no cookie path. (assert, not assertEquals:
        // a failure must never echo cookie values; the allowlist choice is the only
        // identifier.)
        assert(response.setCookies.isEmpty, s"$choice must not set a cookie")

      // Unknown / malformed choices refuse (closed 400). SANITIZED clues: a case INDEX
      // identifies the iteration — the raw request body is NEVER echoed.
      for (bad, i) <- List("""{"account":"root"}""", """{"account":"ANA"}""", """{"account":""}""",
                       """{"account":1}""", """{}""", """[]""", """not json""",
                       """{"account":"ana","role":"worker"}""",
                       """{"account":"ana","actor":"ben"}""",
                       """{"role":"worker"}""",
                       """{"account":"ana"}extra""").zipWithIndex do
        val response = demoPost(server, "/dark-forest/demo/session", bad,
          origin = Some(sameOrigin(server)))
        assertEquals(response.status, 400, s"strict allowlist case #$i")
        assert(!response.body.contains("root"), s"case #$i leaked the raw input")
        // L2: NO Set-Cookie on ANY demo response shape — the demo has no cookie path.
        // (assert, NOT assertEquals: a failure must never echo cookie values.)
        assert(response.setCookies.isEmpty, s"case #$i must not set a cookie")
    }
  }

  test("exchange: DUPLICATE JSON keys refuse (ujson collapses them; the raw guard catches)") {
    withDemoServer(demoConfig()) { server =>
      // A repeated `account` key collapses silently under ujson — the raw-text
      // duplicate-key guard must refuse it BEFORE the parsed shape check.
      // SANITIZED clues: case INDEX only — the raw body is NEVER echoed.
      for (dup, i) <- List(
          """{"account":"ana","account":"ben"}""",
          """{ "account" : "ana" , "account" : "rae" }""",
          """{"account":"ana","account":"ana"}""",
          """{"account":"a\"b","account":"c"}""",
        ).zipWithIndex do
        val response = demoPost(server, "/dark-forest/demo/session", dup,
          origin = Some(sameOrigin(server)))
        assertEquals(response.status, 400, s"duplicate-key case #$i")
        assert(response.setCookies.isEmpty, s"case #$i must not set a cookie")
      // Distinct keys are NOT duplicates (they still refuse via the exact-keySet rule).
      val distinct = demoPost(server, "/dark-forest/demo/session",
        """{"account":"ana","role":"worker"}""", origin = Some(sameOrigin(server)))
      assertEquals(distinct.status, 400)
      // A valid body with benign whitespace still exchanges.
      val ok = demoPost(server, "/dark-forest/demo/session",
        """{ "account" : "ana" }""", origin = Some(sameOrigin(server)))
      assertEquals(ok.status, 200)
    }
  }

  test("exchange: the BINDING response is application/json + no-store + nosniff") {
    withDemoServer(demoConfig()) { server =>
      val response = demoPost(server, "/dark-forest/demo/session",
        """{"account":"ana"}""", origin = Some(sameOrigin(server)))
      assertEquals(response.status, 200)
      // L3: putHeaders APPENDS — the application/json Content-Type set by json() is
      // PRESERVED alongside the two hardening headers. (assert, NOT assertEquals: a
      // failure must never echo header values.)
      assert(response.headers.get("content-type").exists(_.exists(_.startsWith("application/json"))),
        "the binding response must preserve application/json")
      assert(response.headers.get("cache-control").contains(List("no-store")),
        "the binding response must carry cache-control no-store")
      assert(response.headers.get("x-content-type-options").contains(List("nosniff")),
        "the binding response must carry nosniff")
      assert(response.setCookies.isEmpty, "the binding response must not set a cookie")
      // The shell carries no cookie either.
      assert(demoGet(server, "/dark-forest/demo").setCookies.isEmpty,
        "the demo shell must not set a cookie")
    }
  }

  test("registry ABSENT with demo mode ON: every demo path 404s (drained, no fallback)") {
    // The gate is config AND registry: demo mode enabled but NO registry wired => the
    // demo surface is inactive => /dark-forest/demo and ALL children answer 404 for
    // EVERY method (body-carrying POST included) through respondAfterDrain — never an
    // asset/picker fallback. Strict asserts (the server drains, so strict clients read).
    withDemoServer(demoConfig(), wireRegistry = false) { server =>
      assert(server.deps.config.demoModeEnabled)
      assert(server.deps.demoBindings.isEmpty, "the test wires NO registry")
      assertEquals(demoGet(server, "/dark-forest/demo").status, 404)
      assertEquals(demoGet(server, "/dark-forest/demo/").status, 404)
      assertEquals(demoPost(server, "/dark-forest/demo/session", "",
        origin = Some(sameOrigin(server))).status, 404)
      assertEquals(demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""",
        origin = Some(sameOrigin(server))).status, 404)
      assertEquals(demoGet(server, "/dark-forest/demo/stream").status, 404)
      assertEquals(demoPost(server, "/dark-forest/demo/stream", "",
        origin = Some(sameOrigin(server))).status, 404)
      // No marker / no leak anywhere on the inactive surface.
      assert(!demoGet(server, "/dark-forest/demo").body.contains("darkforest-demo-mode"),
        "the inactive demo surface must not carry the marker")
    }
  }

  test("exchange: content type, size and origin gates") {
    withDemoServer(demoConfig()) { server =>
      // JSON content type required.
      assertEquals(
        demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""",
          origin = Some(sameOrigin(server)), contentType = Some("text/plain")).status,
        415)
      // Bounded body (512): oversized refuses with 413.
      val oversized = """{"account":"ana","padding":"""" + ("x" * 600) + """}"""
      assertEquals(
        demoPost(server, "/dark-forest/demo/session", oversized,
          origin = Some(sameOrigin(server))).status,
        413)
      // Origin required on the exchange (browsers always send it on POST): missing => 403.
      assertEquals(
        demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""",
          origin = None).status,
        403)
      // Foreign origin => 403 (the frozen loopback origin gate).
      assertEquals(
        demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""",
          origin = Some("http://evil.example")).status,
        403)
    }
  }

  test("wrong methods on demo paths answer 405 (known-path discipline)") {
    withDemoServer(demoConfig()) { server =>
      assertEquals(demoPost(server, "/dark-forest/demo", "", origin = Some(sameOrigin(server))).status, 405)
      assertEquals(demoGet(server, "/dark-forest/demo/session").status, 405)
      assertEquals(demoPost(server, "/dark-forest/demo/stream", "",
        origin = Some(sameOrigin(server))).status, 405)
    }
  }

  test("the normal surface is untouched: index/login/health keep their frozen behavior") {
    val assetRoot = Files.createTempDirectory("df-demo-routes-normal")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html><title>synthetic</title>")
      withDemoServer(demoConfig(assetRoot = Some(assetRoot))) { server =>
        assertEquals(demoGet(server, "/dark-forest/live").status, 200)
        assertEquals(demoGet(server, "/dark-forest/ready").status, 200)
        // No session cookie => the frozen login page (NOT the demo shell).
        val index = demoGet(server, "/dark-forest")
        assertEquals(index.status, 200)
        assert(index.body.contains("sign-in") || index.body.contains("DarkForest"), "login page")
        assert(!index.body.contains("darkforest-demo-mode"), "the normal index never carries the demo marker")
        val login = demoGet(server, "/dark-forest/login")
        assertEquals(login.status, 200)
        assert(!login.body.contains("darkforest-demo-mode"))
        // The normal stream/socket path is NOT the demo path (it answers the frozen
        // unauthenticated flow at the WS layer; here just assert it is not a demo route).
        assert(!demoGet(server, "/dark-forest/stream").body.contains("demoBindingRequired"))
      }
    finally deleteTree(assetRoot)
  }

  test("private runtime: demo paths are 404 for EVERY method (no demo API, no picker)") {
    // The private table runs FIRST (routeRequest dispatches on privateRuntime) and the
    // demo cases live only in the frozen table; `demo` also joins PrivateRemovedTails.
    // The strict private origin gate compares the AUTO-sent Host (from the request URI)
    // against the configured authority, so reserve the port up front and build the
    // authority to match (JDK HttpClient forbids setting Host directly).
    val port = freePort()
    val authority = PrivateAuthority.parse(s"https://127.0.0.1:$port").getOrElse(fail("authority"))
    val assetRoot = Files.createTempDirectory("df-demo-routes-private")
    try
      val config = ServerTestSupport
        .testConfig(assetRoot = Some(assetRoot))
        .copy(demoModeEnabled = true, port = port) // demo wired but PRIVATE: must never serve
      withDemoServer(config, privateRuntime = Some(PrivateRuntime(PrivateMode.Shadow, authority, IO.pure(false)))) { server =>
        // Non-upgrade private routes: Origin is optional but, when present, must be the
        // exact `https://<Host>` authority. Omit it here (the gate then passes) and the
        // demo tails must answer 404 — never the demo shell, never a picker.
        assertEquals(demoGet(server, "/dark-forest/demo").status, 404)
        assertEquals(demoGet(server, "/dark-forest/demo/").status, 404)
        assertEquals(demoPost(server, "/dark-forest/demo/session", """{"account":"ana"}""").status, 404)
        assertEquals(demoGet(server, "/dark-forest/demo/stream").status, 404)
        // With the matching https origin the gate passes too — still 404, never 200.
        assertEquals(
          demoGet(server, "/dark-forest/demo", Map("Origin" -> s"https://127.0.0.1:$port")).status,
          404)
        // Sanity: the private table still removes the frozen dev routes (D4 behavior kept).
        assertEquals(demoGet(server, "/dark-forest/login").status, 404)
        assertEquals(demoGet(server, "/dark-forest/test-session").status, 404)
      }
    finally deleteTree(assetRoot)
  }

  private def deleteTree(root: java.nio.file.Path): Unit =
    if Files.exists(root) then
      val walk = Files.walk(root)
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))

package darkforest.server

import munit.FunSuite
import org.http4s.Header
import org.typelevel.ci.CIString
import ServerTestSupport.*
import scala.concurrent.duration.*

/**
 * Synthetic session endpoint + cookie policy (server/contract.md §3). All loopback,
 * synthetic, bounded; no production identity machinery is touched.
 */
class HttpSessionSpec extends FunSuite:

  test("test-session issues an HttpOnly SameSite=Strict cookie for each seed actor") {
    withServer(testConfig()) { server =>
      for actor <- List("ana", "ben", "rae") do
        val response = httpPost(server, "/dark-forest/test-session", s"""{"actor":"$actor"}""")
        assertEquals(response.status, 200, s"$actor: ${response.body}")
        assert(response.body.contains(actor), s"$actor: body ${response.body}")
        val setCookie = response.setCookies.find(_.startsWith("df_session="))
        assert(setCookie.isDefined, s"$actor: no df_session cookie in ${response.setCookies}")
        assert(setCookie.get.contains("HttpOnly"))
        assert(setCookie.get.contains("SameSite=Strict"))
        assert(setCookie.get.contains("Path=/dark-forest/"))
        assert(setCookie.get.contains("Max-Age="))
        assert(sessionCookie(response).exists(_.nonEmpty))
    }
  }

  test("unknown or malformed actors are rejected with no default identity") {
    withServer(testConfig()) { server =>
      for (body, label) <- List(
        """{"actor":"root"}""" -> "unknown actor",
        """{"actor":""}""" -> "empty actor",
        """{}""" -> "missing actor",
        """{"actor":"ana","extra":1}""" -> "extra key",
        """{"actor":42}""" -> "non-string actor",
        """not json""" -> "non-json",
      ) do
        val response = httpPost(server, "/dark-forest/test-session", body)
        assertEquals(response.status, 400, s"$label: ${response.body}")
        assert(response.setCookies.forall(!_.startsWith("df_session=")), s"$label set a cookie")
    }
  }

  test("foreign Origin and forwarded-proxy headers are rejected before issuing") {
    withServer(testConfig()) { server =>
      val foreignOrigin = httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""",
        headers = Map("Origin" -> "http://evil.example"))
      assertEquals(foreignOrigin.status, 403)

      val forwarded = httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""",
        headers = Map("X-Forwarded-For" -> "1.2.3.4"))
      assertEquals(forwarded.status, 403)

      val sameOrigin = httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""",
        headers = Map("Origin" -> s"http://127.0.0.1:${server.port}"))
      assertEquals(sameOrigin.status, 200)
    }
  }

  test("content type and body size are bounded") {
    withServer(testConfig()) { server =>
      val wrongType = httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""",
        contentType = Some("text/plain"))
      assertEquals(wrongType.status, 415)

      val oversized = httpPost(server, "/dark-forest/test-session",
        """{"actor":"ana","padding":"""" + ("x" * 5000) + """}""")
      assertEquals(oversized.status, 413)
    }
  }

  test("test-session rate limit bounds the burst (429 after exhaustion)") {
    withServer(testConfig()) { server =>
      val statuses = (1 to 25).map { _ =>
        httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""").status
      }
      val okCount = statuses.count(_ == 200)
      val limitedCount = statuses.count(_ == 429)
      // Bucket: 20 burst, ~0.33/s refill — a fast burst cannot exceed 20 successes
      // (one fractional refill token would need ~3s; 25 loopback requests take ~100ms).
      assert(okCount <= 21, s"expected at most ~20 successes, got $okCount in $statuses")
      assert(limitedCount >= 4, s"expected rate limiting to kick in, got $statuses")
    }
  }

  test("OriginGuard rejects forwarded headers, foreign hosts, missing/foreign origins") {
    def headers(pairs: (String, String)*) =
      org.http4s.Headers(pairs.map { case (k, v) => Header.Raw(CIString(k), v) }*)

    assert(OriginGuard.check(
      headers("Host" -> "127.0.0.1:8765", "Origin" -> "http://127.0.0.1:8765"),
      requiredOrigin = true).isRight)

    assertEquals(
      OriginGuard.check(headers("Host" -> "127.0.0.1", "X-Forwarded-For" -> "1.2.3.4"), false),
      Left(OriginRejection.ForwardedHeaders))
    assertEquals(
      OriginGuard.check(headers("Host" -> "evil.example"), true),
      Left(OriginRejection.BadHost))
    assertEquals(
      OriginGuard.check(headers("Host" -> "127.0.0.1", "Origin" -> "http://evil.example"), true),
      Left(OriginRejection.OriginMismatch))
    assertEquals(
      OriginGuard.check(headers("Host" -> "127.0.0.1"), true),
      Left(OriginRejection.MissingOrigin))
    // WS requires Origin; the synthetic POST endpoint may omit it.
    assert(OriginGuard.check(headers("Host" -> "localhost:8765"), false).isRight)
  }

  test("cookie survives an app restart with the same store; a fresh store forces re-login") {
    val forest = new TestForest()
    val sessions = new InMemorySessionStore()

    // First app instance: log in as ana.
    val cookie = withServer(testConfig(), forest, sessions) { server =>
      val response = httpPost(server, "/dark-forest/test-session", """{"actor":"ana"}""")
      assertEquals(response.status, 200)
      sessionCookie(response).get
    }

    // Restart with the SAME session store: the cookie still resolves (authenticated path).
    val afterRestart = withServer(testConfig(), forest, sessions) { server =>
      val response = httpGet(server, "/dark-forest/", Map("Cookie" -> s"df_session=$cookie"))
      // No assets configured ⇒ the authenticated path answers 503 assetsNotConfigured,
      // NOT the login page: identity survived the restart.
      assertEquals(response.status, 503)
      assert(response.body.contains("assetsNotConfigured"), response.body)
    }
    assert(afterRestart == ())

    // Cold start with a FRESH store: the old cookie is unknown ⇒ login page (re-login path).
    withServer(testConfig()) { server =>
      val response = httpGet(server, "/dark-forest/", Map("Cookie" -> s"df_session=$cookie"))
      assertEquals(response.status, 200)
      assert(response.body.contains("df-login-card"), "expected the synthetic login page")
    }
  }

  test("login page is served unauthenticated and offers explicit synthetic users") {
    withServer(testConfig()) { server =>
      val response = httpGet(server, "/dark-forest/login")
      assertEquals(response.status, 200)
      assert(response.body.contains("df-login-card"))
      for actor <- List("ana", "ben", "rae") do
        assert(response.body.contains(s"""data-actor="$actor\""""), s"missing button for $actor")
    }
  }

  test("in-memory sessions expire by TTL") {
    runIO {
      val store = new InMemorySessionStore()
      for
        expired <- store.issue("ana", 0.millis)
        resolvedExpired <- store.resolve(expired.rawToken)
        live <- store.issue("ben", 1.hour)
        resolvedLive <- store.resolve(live.rawToken)
        unknown <- store.resolve("not-a-real-token")
      yield
        assertEquals(resolvedExpired, None)
        assertEquals(resolvedLive, Some("ben"))
        assertEquals(unknown, None)
    }
  }

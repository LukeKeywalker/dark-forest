package darkforest.server

import munit.FunSuite
import ServerTestSupport.*
import java.nio.file.Files

/**
 * HTTP surface: health, ingest boundary, routing 404/405 discipline, and the asset
 * allowlist (server/contract.md §2/§4). Synthetic temp asset roots only; nothing outside
 * the project or temp dirs is ever served.
 */
class HttpRoutesSpec extends FunSuite:

  test("liveness and readiness answer 200 with JSON") {
    withServer(testConfig()) { server =>
      val live = httpGet(server, "/dark-forest/live")
      assertEquals(live.status, 200)
      assertEquals(live.body, """{"status":"live"}""")

      val ready = httpGet(server, "/dark-forest/ready")
      assertEquals(ready.status, 200)
      assertEquals(ready.body, """{"status":"ready"}""")
    }
  }

  test("ingest gates: 401 without credential; 501 fallback ONLY for non-IngestStore stacks") {
    // M3: the real producer boundary (auth-first / size / strict parse / atomic accept / 204)
    // is exercised in IngestHttpSpec with an IngestStore-capable stack (server/m3-ingest.md).
    // THIS stack's TestForest is NOT an IngestStore, so the honest M1 fallback must remain:
    // wrong/missing bearer ⇒ 401, correct bearer ⇒ 501 (never silent drop, never 204).
    withServer(testConfig(ingestToken = Some("synthetic-ingest-token"))) { server =>
      for path <- List("/ingest", "/dark-forest/ingest") do
        val missing = httpPost(server, path, """{"events":[]}""")
        assertEquals(missing.status, 401, path)

        val wrong = httpPost(server, path, """{"events":[]}""",
          headers = Map("Authorization" -> "Bearer wrong-token"))
        assertEquals(wrong.status, 401, path)

        val valid = httpPost(server, path, """{"events":[]}""",
          headers = Map("Authorization" -> "Bearer synthetic-ingest-token"))
        assertEquals(valid.status, 501, path)
        assertEquals(valid.body, """{"error":"ingestNotInM1"}""")
    }

    // No token configured: every ingest attempt is 401 (nothing to authenticate against).
    withServer(testConfig(ingestToken = None)) { server =>
      val response = httpPost(server, "/ingest", """{"events":[]}""",
        headers = Map("Authorization" -> "Bearer anything"))
      assertEquals(response.status, 401)
    }
  }

  test("unknown paths are 404; known paths with wrong methods are 405") {
    val assetRoot = Files.createTempDirectory("df-server-test-routing")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html>")
      withServer(testConfig(assetRoot = Some(assetRoot))) { server =>
        assertEquals(httpGet(server, "/").status, 404)
        assertEquals(httpGet(server, "/etc/passwd").status, 404)
        assertEquals(httpGet(server, "/index.html").status, 404) // outside the mount
        assertEquals(httpGet(server, "/dark-forest/no-such-thing").status, 404)
        assertEquals(httpPost(server, "/dark-forest/live", "").status, 405)
        assertEquals(httpPost(server, "/dark-forest/ready", "").status, 405)
        assertEquals(httpGet(server, "/dark-forest/test-session").status, 405)
        assertEquals(httpPost(server, "/dark-forest/login", "").status, 405)
      }
    finally deleteTree(assetRoot)
  }

  test("asset allowlist serves only bounded, synthetic, in-root files") {
    val assetRoot = Files.createTempDirectory("df-server-test-assets")
    val outside = Files.createTempDirectory("df-server-test-outside")
    try
      Files.writeString(assetRoot.resolve("index.html"), "<!doctype html><title>synthetic</title>")
      Files.writeString(assetRoot.resolve("app.js"), "console.log('synthetic');")
      Files.writeString(assetRoot.resolve("style.css"), "body { background: #000; }")
      Files.writeString(assetRoot.resolve("data.json"), """{"synthetic":true}""")
      // Deliberately unservable content:
      Files.writeString(assetRoot.resolve("secret.env"), "DF_PG_PASSWORD=do-not-serve")
      Files.writeString(assetRoot.resolve(".hidden.html"), "<p>dotfile</p>")
      Files.writeString(assetRoot.resolve("build.sbt"), "// not an allowlisted extension")
      Files.writeString(outside.resolve("secret.txt"), "outside the asset root")
      Files.createSymbolicLink(assetRoot.resolve("escape.txt"), outside.resolve("secret.txt"))

      withServer(testConfig(assetRoot = Some(assetRoot))) { server =>
        for path <- List("/dark-forest/", "/dark-forest/index.html", "/dark-forest/app.js",
                        "/dark-forest/style.css", "/dark-forest/data.json") do
          val response = httpGet(server, path)
          assertEquals(response.status, 200, s"$path => ${response.status}")

        for path <- List("/dark-forest/secret.env", "/dark-forest/.hidden.html",
                         "/dark-forest/build.sbt", "/dark-forest/escape.txt",
                         "/dark-forest/no-such-file.js", "/dark-forest/%2e%2e%2fsecret.txt",
                         "/dark-forest/..%2f..%2fbuild.sbt") do
          val response = httpGet(server, path)
          assert(response.status == 404 || response.status == 400,
            s"$path should not be served, got ${response.status}: ${response.body}")
          assert(!response.body.contains("do-not-serve"), s"$path leaked the secret")
          assert(!response.body.contains("outside the asset root"), s"$path leaked outside the root")
      }
    finally
      deleteTree(assetRoot)
      deleteTree(outside)
  }

  private def deleteTree(root: java.nio.file.Path): Unit =
    if Files.exists(root) then
      val walk = Files.walk(root)
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))

package darkforest.server

import munit.FunSuite
import DemoTestSupport.*
import darkforest.wire.ServerFrame
import cats.effect.unsafe.implicits.global
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import scala.concurrent.duration.{FiniteDuration, MILLISECONDS}

/**
 * M5 ISOLATED DEMO WebSocket surface (server/m5-demo.md §3.3/§5) — worker L1. Real
 * HTTP/WS loopback: the dedicated demo upgrade resolves the session actor SERVER-SIDE
 * from the ephemeral `Sec-WebSocket-Protocol` binding channel (never a raw request
 * actor, cookie or label); concurrent distinct accounts on one server; stale/unknown/
 * malformed/foreign-origin bindings refused with NO cookie/label fallback; and the
 * no-print discipline (a binding token is never logged). Synthetic-only.
 */
class DemoWsSpec extends FunSuite:

  test("valid binding: 101 + server-side actor resolution (welcome carries the allowlist actor)") {
    withDemoServer(demoConfig()) { server =>
      val token = exchangeBinding(server, "ana")
      val client = DemoWsClient.connect(server, List(token)) match
        case Right(c) => c
        // SANITIZED failure: the exception CLASS NAME only — exception messages, frame
        // contents, binding values and raw response data are NEVER echoed.
        case Left(error) => fail(s"demo upgrade must succeed: ${error.getClass.getName}")
      try
        client.sendClient(DemoWsClient.hello())
        client.awaitFrameWhere {
          case ServerFrame.Welcome(actor, _, _, _) => actor == "ana"
          case _ => false
        } match
          case Some(ServerFrame.Welcome(actor, workspaces, _, grants)) =>
            assertEquals(actor, "ana")
            assertEquals(workspaces, List("oak"))
            // ana is a WORKER: the plant grant is present (normal server permissions).
            // (Fixed clue: the grants list is frame data — never echoed.)
            assert(grants.contains("Plant"), "worker grants must include Plant")
          case _ => fail("expected welcome(ana)")
      finally client.close()
    }
  }

  test("concurrent distinct accounts: ana + rae on ONE server, each own actor/grants") {
    withDemoServer(demoConfig()) { server =>
      val anaToken = exchangeBinding(server, "ana")
      val raeToken = exchangeBinding(server, "rae")
      val ana = DemoWsClient.connect(server, List(anaToken))
        .fold(e => fail(s"ana upgrade: ${e.getClass.getName}"), identity)
      val rae = DemoWsClient.connect(server, List(raeToken))
        .fold(e => fail(s"rae upgrade: ${e.getClass.getName}"), identity)
      try
        ana.sendClient(DemoWsClient.hello("m2:demo-ana"))
        rae.sendClient(DemoWsClient.hello("m2:demo-rae"))
        val anaWelcome = ana.awaitFrameWhere {
          case ServerFrame.Welcome(actor, _, _, _) => actor == "ana"
          case _ => false
        }
        val raeWelcome = rae.awaitFrameWhere {
          case ServerFrame.Welcome(actor, _, _, _) => actor == "rae"
          case _ => false
        }
        (anaWelcome, raeWelcome) match
          case (Some(ServerFrame.Welcome(_, _, _, anaGrants)),
                Some(ServerFrame.Welcome(_, _, _, raeGrants))) =>
            // ana worker (Plant) vs rae read-only (no Plant): the REAL server permissions,
            // derived from the allowlisted choices — not from any client field.
            // (Fixed clues: grant lists are frame data — never echoed.)
            assert(anaGrants.contains("Plant"), "ana worker grants must include Plant")
            assert(!raeGrants.contains("Plant"), "rae read-only grants must NOT include Plant")
            assert(raeGrants.contains("Read"), "rae reader grants must include Read")
          case _ => fail("expected two distinct welcomes")
      finally
        ana.close()
        rae.close()
    }
  }

  test("no cookie fallback: a valid df_session cookie NEVER authenticates the demo socket") {
    withDemoServer(demoConfig()) { server =>
      // A REAL normal-session cookie for ana (test-session), offered on the demo path
      // with NO binding: the demo upgrade must refuse (401), not the cookie.
      val cookie = testSessionCookie(server, "ana")
      assert(cookie.isDefined, "test-session must issue for the frozen path sanity")
      val result = DemoWsClient.connect(server, Nil, cookie = cookie)
      // (Fixed clue: the connect result must never be echoed.)
      assert(result.isLeft, "cookie-only demo connect must fail")
    }
  }

  test("spoofed actor refused: cookie ana + rae binding => the session actor is rae (binding only)") {
    withDemoServer(demoConfig()) { server =>
      val cookie = testSessionCookie(server, "ana")
      val raeToken = exchangeBinding(server, "rae")
      val client = DemoWsClient.connect(server, List(raeToken), cookie = cookie)
        .fold(e => fail(s"rae-binding upgrade must succeed: ${e.getClass.getName}"), identity)
      try
        client.sendClient(DemoWsClient.hello())
        client.awaitFrameWhere {
          case ServerFrame.Welcome(actor, _, _, _) => actor == "rae"
          case _ => false
        } match
          case Some(ServerFrame.Welcome("rae", _, _, _)) => () // server-side resolution
          case _ => fail("the cookie actor must NEVER win over the binding")
      finally client.close()
    }
  }

  test("unknown / malformed / expired bindings are refused (no upgrade, no fallback)") {
    withDemoServer(demoConfig()) { server =>
      // Well-formed grammar but never issued.
      val unknown = "dfdemo-" + ("a" * 32)
      assert(DemoWsClient.connect(server, List(unknown)).isLeft, "unknown binding must fail")
      // Malformed grammars: bare token, upper-case, wrong length, empty body, junk.
      // (SANITIZED clues: case INDEX only — the raw binding values are NEVER echoed.)
      for (bad, i) <- List(
          "a" * 32, // no demo prefix
          "dfdemo-" + ("A" * 32), // upper-case hex
          "dfdemo-" + ("a" * 31), // short
          "dfdemo-" + ("a" * 33), // long
          "dfdemo-", // empty body
          "dfdemo-" + ("z" * 32), // non-hex
          "demo-" + ("a" * 32), // foreign prefix
        ).zipWithIndex do
        assert(DemoWsClient.connect(server, List(bad)).isLeft,
          s"malformed binding case #$i must fail")
      // Foreign origin refused (the frozen origin gate, required on the upgrade).
      val token = exchangeBinding(server, "ana")
      assert(
        DemoWsClient.connect(server, List(token),
          origin = Some(Some("http://evil.example"))).isLeft,
        "foreign origin must fail")
      // Missing origin refused (EXPLICITLY no Origin header — Some(None), not the default).
      assert(
        DemoWsClient.connect(server, List(token), origin = Some(None)).isLeft,
        "missing origin must fail")
    }
  }

  test("expired binding refused (mandatory expiry; the demo socket can never outlive it)") {
    // A registry with a sub-second TTL: the binding is valid at issue, expired by the
    // time the upgrade runs.
    val shortTtl = new DemoBindingRegistry(ttl = FiniteDuration(150, MILLISECONDS))
    withDemoServer(demoConfig(), registry = shortTtl) { server =>
      val token = exchangeBinding(server, "ana")
      // The binding IS live immediately after issue (sanity).
      assert(shortTtl.resolve(token).unsafeRunSync().isDefined, "binding live at issue")
      Thread.sleep(400L)
      assert(DemoWsClient.connect(server, List(token)).isLeft, "expired binding must fail")
    }
  }

  test("the demo binding NEVER authenticates on the normal stream path") {
    withDemoServer(demoConfig()) { server =>
      val token = exchangeBinding(server, "ana")
      // The frozen /dark-forest/stream ignores the subprotocol channel entirely: either
      // the handshake fails (subprotocol not echoed) or the frozen unauthenticated flow
      // answers — but NEVER a welcome for the demo actor.
      DemoWsClient.connect(server, List(token), path = "/dark-forest/stream") match
        case Left(_) => () // handshake refused: fine
        case Right(client) =>
          try
            client.sendClient(DemoWsClient.hello())
            val first = client.awaitFrame()
            first match
              case Some(ServerFrame.Welcome(actor, _, _, _)) =>
                // (Fixed clue: the server-resolved actor is frame data — never echoed.)
                fail("the demo binding must not authenticate the normal socket")
              case _ => () // Refuse/other: the frozen unauthenticated behavior
          finally client.close()
    }
  }

  test("no println values: a binding token is NEVER logged (stdout/stderr capture)") {
    val outBuffer = new ByteArrayOutputStream()
    val errBuffer = new ByteArrayOutputStream()
    val originalOut = System.out
    val originalErr = System.err
    // The token must stay OUT of the assertion's reach until the capture is complete;
    // a var holder keeps it inside the try scope yet visible after the finally.
    var token = ""
    withDemoServer(demoConfig()) { server =>
      try
        System.setOut(new java.io.PrintStream(outBuffer, true, StandardCharsets.UTF_8))
        System.setErr(new java.io.PrintStream(errBuffer, true, StandardCharsets.UTF_8))
        token = exchangeBinding(server, "ana")
        val client = DemoWsClient.connect(server, List(token))
          .fold(e => fail(s"upgrade: ${e.getClass.getName}"), identity)
        try
          client.sendClient(DemoWsClient.hello())
          client.awaitFrameWhere {
            case ServerFrame.Welcome(actor, _, _, _) => actor == "ana"
            case _ => false
          }
        finally client.close()
      finally
        System.setOut(originalOut)
        System.setErr(originalErr)
      val captured = outBuffer.toString(StandardCharsets.UTF_8) +
        errBuffer.toString(StandardCharsets.UTF_8)
      assert(!captured.contains(token), "the binding token must never be printed")
      assert(!captured.contains("dfdemo-"), "no demo ticket namespace value may be printed")
    }
  }

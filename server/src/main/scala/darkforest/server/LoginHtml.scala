package darkforest.server

/**
 * Server-rendered synthetic login page (server/contract.md §3.3). The browser tree ships no
 * login UI, so `./dev` users get an explicit choice of seed identities here. Posting
 * `/dark-forest/test-session` sets the `df_session` cookie for the current (proxied) origin,
 * then the page reloads into the mounted screen.
 *
 * Deliberately self-contained: no external assets, no inference, no Canvas, no identity
 * pre-selected — a human must click.
 */
object LoginHtml:

  private val Actors = List("ana", "ben", "rae")

  private val RoleNotes = Map(
    "ana" -> "worker (Read, Claim, Plant in oak)",
    "ben" -> "worker (Read, Claim, Plant in oak)",
    "rae" -> "read-only teammate (Read in oak)",
  )

  def render(ttlSeconds: Long): String =
    val buttons = Actors.map { actor =>
      s"""<button type="button" class="df-login-user" data-actor="$actor">Sign in as $actor</button>
         |<span class="df-login-role">${RoleNotes(actor)}</span>""".stripMargin
    }.mkString("\n        ")

    s"""<!doctype html>
       |<html lang="en">
       |<head>
       |<meta charset="utf-8" />
       |<meta name="viewport" content="width=device-width, initial-scale=1" />
       |<title>DarkForest — synthetic sign-in (M1 test sessions)</title>
       |<style>
       |:root { color-scheme: dark; }
       |body { font-family: system-ui, sans-serif; background: #0b1210; color: #d7e5dc;
       |      display: flex; min-height: 100vh; margin: 0; align-items: center; justify-content: center; }
       |.df-login-card { background: #12201a; border: 1px solid #24463a; border-radius: 12px;
       |                 padding: 2rem 2.5rem; max-width: 30rem; }
       |h1 { font-size: 1.2rem; margin-top: 0; }
       |p.note { color: #8fa89b; font-size: 0.85rem; }
       |.df-login-user { display: block; width: 100%; margin: 0.5rem 0 0.15rem; padding: 0.6rem;
       |                 background: #1d3a2f; color: #e5f2ea; border: 1px solid #2f5c49;
       |                 border-radius: 8px; cursor: pointer; font-size: 0.95rem; }
       |.df-login-user:hover { background: #245040; }
       |.df-login-role { display: block; color: #7d968a; font-size: 0.75rem; margin-bottom: 0.4rem; }
       |#df-login-error { color: #e0a3a3; font-size: 0.85rem; min-height: 1.2em; }
       |</style>
       |</head>
       |<body>
       |<div class="df-login-card">
       |  <h1>DarkForest — synthetic sign-in</h1>
       |  <p class="note">M1 test sessions only (policy <code>test-cookie</code>, lifetime
       |  $ttlSeconds&nbsp;s). These are the seeded synthetic identities; there is no default
       |  identity and no production account here.</p>
       |  $buttons
       |  <div id="df-login-error" role="alert"></div>
       |</div>
       |<script>
       |document.querySelectorAll(".df-login-user").forEach(function (button) {
       |  button.addEventListener("click", function () {
       |    var actor = button.getAttribute("data-actor");
       |    fetch("/dark-forest/test-session", {
       |      method: "POST",
       |      headers: { "Content-Type": "application/json" },
       |      body: JSON.stringify({ actor: actor }),
       |      credentials: "same-origin"
       |    }).then(function (response) {
       |      if (response.ok) { window.location.replace("/dark-forest/"); }
       |      else {
       |        return response.json().catch(function () { return {}; }).then(function (body) {
       |          document.getElementById("df-login-error").textContent =
       |            "Sign-in failed" + (body && body.error ? ": " + body.error : ".");
       |        });
       |      }
       |    }).catch(function () {
       |      document.getElementById("df-login-error").textContent = "Sign-in failed: network error.";
       |    });
       |  });
       |});
       |</script>
       |</body>
       |</html>""".stripMargin

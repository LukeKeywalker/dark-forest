# <a id="darkforest"></a>![DarkForest](docs/images/darkforest-heading.svg)

The `scala-rewrite` branch includes a Scala.js forest built with Laminar and WebGL, a Scala WebSocket server and PostgreSQL.

**[M9 live creation](docs/milestones/m9-live-create.md)** passed [isolated two-user acceptance](docs/milestones/m9-active-lanes-2u.md) with a real Agent Server, Canvas conversation controls and a fixed-response model. New conversations belong to their creators until explicitly released. Teammates can still read them. The Abacus preview remains on M8 while the [M9 deployment steps](docs/milestones/m9-live-create.md#source-and-operator-handoff) are pending.

There are two ways to try the forest today.

- **[Live read-only forest (M8)](docs/m8-live-read-only-forest.md)** mirrors an authorized Agent Canvas tree into a separate persistent database. Browse the hierarchy and select **Open conversation** to continue in Canvas under your existing permissions. The mirror stores lifecycle metadata and parent links. Messages stay in Canvas. Creating, claiming, archiving and deleting real conversations are disabled in this view.
- **[Local demo](#run-the-scala-demo)** uses synthetic users and conversations in a disposable database. Try collaborative claims in two browser profiles. A claim stays with its owner until they explicitly release it. Teammates retain read access.

The live graph centers the root if the initial viewport would be empty. Zooming out keeps individual nodes visible down to 5% and preserves manual folds. See the [M8 verification notes](docs/milestones/m8-live-read-only-forest.md) for coverage and limits. The [original Python dashboard](#original-python-dashboard) can continue running alongside the preview.

## Run the Scala demo

Use a **Linux x86-64** machine with the following tools.

- Bash and `flock` (util-linux)
- A full JDK 21 and an sbt launcher. The project pins sbt 1.10.7.
- Node.js **24.22.3** and npm. The end-to-end runner checks the exact Node version.
- Docker with a running daemon accessible to your user

Keep the checkout path short because the JVM reload agent creates a Unix socket under it.

With `java`, `node` and `sbt` on your `PATH`, run these commands in Bash. If you already have this branch checked out, start at the exports in the repository root.

```bash
git clone --branch scala-rewrite --single-branch https://github.com/LukeKeywalker/dark-forest.git df-scala
cd df-scala

export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
export NODE_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v node)")")")"
export DF_JAVA_BIN="$JAVA_HOME/bin/java"
export DF_SBT_BIN="$(command -v sbt)"

docker image inspect postgres:16-alpine >/dev/null 2>&1 || docker pull postgres:16-alpine
npm ci --prefix tools/reload
DF_VITE_PORT=5173 ./dev
```

Wait for the `dev shell` line, then open [the sign-in page](http://127.0.0.1:5173/dark-forest/login) in a WebGL 2 browser. The first build downloads Scala dependencies. Vite serves the UI and proxies the API and WebSocket to the server. If port 5173 is busy, run `./dev` without the override and append `/dark-forest/login` to the printed Vite origin.

**Using a Mac as the browser?** Run the commands above on Linux. From the Mac, forward the Vite port over SSH with `ssh -N -L 127.0.0.1:5173:127.0.0.1:5173 user@linux-host`, replacing `user@linux-host` with your SSH destination. Keep the tunnel open and use the same sign-in link. The demo has test logins and should stay on loopback.

### Try a claim with two users

1. Sign in as **ana**. Open the same sign-in link in a private window or a separate browser profile and sign in as **ben**. Separate profiles keep the session cookies independent.
2. Select `conv-oak-target` in both windows. It starts unclaimed at revision 7.
3. As **ana**, click **Claim in DarkForest**. Both windows should show **ana** as owner at revision 8. Ben can still read the history. Trying to claim from Ben's old selection should show a conflict.
4. As **ana**, click **Refresh selection**, then **Release claim**. The conversation becomes available at revision 9. Sign in as **rae** to try read-only access.

The live badge follows the latest revision. **Refresh selection** updates the revision used for your next action. This prevents a stale selection from silently changing newer ownership.

### Edit and stop

`./dev` watches `browser/src`, `wire/src`, `core/src` and `server/src`. UI changes remount through Vite. Compatible JVM method edits reload in place. Structural changes restart the server and reconnect the browser. The database survives a JVM restart. Look in `target/verification/reload-dev/<timestamp>/` for the session, sbt, server and Vite logs.

Press **Ctrl+C** to stop the session and remove its temporary database. The next run starts from the original sample data. Stop `./dev` before running tests and run one build at a time.

## Verify the rewrite

Run from the repository root with the same environment as above. The verification scripts manage their own disposable database. **Never point tests at a persistent database** because the seed routine resets tables. Reports go under `target/verification/`.

### Browser and reload tests

Install the root Playwright dependencies separately from Vite. The browser tests need both Chromium builds and their Linux system libraries.

```bash
npm ci
npx playwright install chromium chromium-headless-shell
./verify e2e
./verify reload
```

- `./verify e2e` builds the optimized client and runs the claim race, claim lifetime, stale owner and access scenarios. To repeat one case, use `./verify e2e --case claim-race --seed 21627`.
- `./verify reload` runs nine checks in a temporary copy, including UI remounts, WebSocket delivery, JVM hot swap, restart recovery and recovery from a compile error.

### Proofs, laws and Scala tests

You'll need Perl, `curl` and `unzip`. Install Stainless 0.11.6 once. The current fetch helper uses the wrong destination. The commands below put the archive's `lib/` directory under `dist/`, where the verifier expects it.

```bash
stainless=tools/engine/stainless-dist
mkdir -p "$stainless/dist"
curl -fL https://github.com/epfl-lara/stainless/releases/download/v0.11.6/stainless-dotty-standalone-0.11.6-linux.zip \
  -o "$stainless/stainless.zip" && unzip -qo "$stainless/stainless.zip" -d "$stainless/dist"
./verify laws
```

`./verify laws` runs the claim proofs, mutation checks, the root sbt test suite and conformance checks for the in-memory and PostgreSQL stores.

### Compare with the Python baseline

With Python 3.11+ and the browser dependencies above, run the fixture comparison and the original Python and browser suites.

```bash
CHROME_BIN="$(node -p 'require("playwright").chromium.executablePath()')" ./characterization/run.sh
```

## Original Python dashboard

<details>
<summary>Run the Python service, connect producers or use Docker Compose</summary>

DarkForest shows agent runs as a live graph. Select a node to see its event history, tool activity, context usage, and relationship to other runs. A Python web service stores events in SQLite and streams updates to the browser. Producers can send events directly or use the included observers for OpenHands Canvas and Claude transcripts.

![DarkForest run graph and event history in the Dark Forest theme](docs/images/themes/forest.png)

### Run locally

From the repository root, start the server with Python 3.11 or newer.

```sh
python3 -m darkforest.web
```

Open [DarkForest on localhost](http://127.0.0.1:8765/dark-forest/). The server binds to loopback and creates a database and private producer key in `$XDG_STATE_HOME/dark-forest`, falling back to `~/.local/state/dark-forest`. Restarting the process reuses both. A new database starts with an empty graph.

To see an event, run this in another terminal. It sends a synthetic session to the local server using its generated ingest key.

```sh
state_dir="${DARKFOREST_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/dark-forest}"
event_time=$(date +%s)
printf 'Authorization: Bearer %s\n' "$(cat "$state_dir/ingest.key")" |
  curl -fsS -H @- -H 'Content-Type: application/json' \
    --data "[{\"id\":\"example-$event_time\",\"node\":\"session:example\",\"kind\":\"create\",\"t\":$event_time,\"data\":{\"state\":\"finished\",\"summary\":\"First DarkForest session\"}}]" \
    http://127.0.0.1:8765/ingest
```

The graph updates immediately. `GET /snapshot` returns the current nodes, `GET /events` streams changes, and `GET /history?node=session:example` returns the selected session's history. Each producer event has a stable ID so it can be retried.

### Run with Docker

```sh
docker compose -f deploy/compose.yaml up --build -d
```

Open the same local URL. Compose keeps the database and producer key in the `state` volume. Use `DARKFOREST_PORT=9000 docker compose -f deploy/compose.yaml up -d` to publish a different host port. Stop the service and retain its data with `docker compose -f deploy/compose.yaml down`.

### Connect a producer

The observer reads the directory you select and keeps undelivered events in a local SQLite queue. For example, on a machine that runs Claude Code and the local DarkForest server:

```sh
state_dir="${DARKFOREST_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/dark-forest}"
python3 -m darkforest.observers.observe --mode claude \
  --root "$HOME/.claude" --data "$state_dir/observer" \
  --url http://127.0.0.1:8765/ingest --key "$state_dir/ingest.key" \
  --since "$(date +%s)"
```

Use `--mode canvas` for Canvas conversation directories or `--mode native-canvas` for conversations stored by the native runtime. Choose a separate queue directory for each observer. Set `--since` to an earlier Unix timestamp to include existing records.

Conversation links and actions are optional. See the [deployment guide](docs/deployment.md) for Canvas integration, Docker producers, remote access, and service settings.

### Tests

```sh
python3 -m unittest discover -s tests -t .
```

The browser tests use Node.js 20 or newer and Playwright Chromium.

```sh
npm ci
npx playwright install chromium
npm test
```

### Color themes

Choose a palette in **Settings → Color theme**. [Preview all six color themes](docs/color-themes.md).

</details>

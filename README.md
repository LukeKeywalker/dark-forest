# <a id="darkforest"></a>![DarkForest](docs/images/darkforest-heading.svg)

DarkForest shows agent runs as a live graph. Select a node to see its event history, tool activity, context usage, and relationship to other runs. A Python web service stores events in SQLite and streams updates to the browser. Producers can send events directly or use the included observers for OpenHands Canvas and Claude transcripts.

![DarkForest run graph and event history in the Dark Forest theme](docs/images/themes/forest.png)

## Run locally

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

## Run with Docker

```sh
docker compose -f deploy/compose.yaml up --build -d
```

Open the same local URL. Compose keeps the database and producer key in the `state` volume. Use `DARKFOREST_PORT=9000 docker compose -f deploy/compose.yaml up -d` to publish a different host port. Stop the service and retain its data with `docker compose -f deploy/compose.yaml down`.

## Connect a producer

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

## Tests

```sh
python3 -m unittest discover -s tests -t .
```

The browser tests use Node.js 20 or newer and Playwright Chromium.

```sh
npm ci
npx playwright install chromium
npm test
```

## Color themes

Choose a palette in **Settings → Color theme**. [Preview all six color themes](docs/color-themes.md).

## Development

Follow the [development runbook](docs/development.md) to start a task in a separate worktree, verify the change and open a pull request.

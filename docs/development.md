# DarkForest development runbook

Each feature, fix or documentation task gets its own branch, linked worktree and pull request. Keep independent features separate even when they arrive in one request.

## Pick up a task

Read the prompt, GitHub issue or tracker entry and relevant discussion. Identify the expected outcome, how to verify it and what falls outside scope. For a bug, capture a reproducer. For a feature, describe one concrete example of success.

Check `git worktree list`, `git branch -a` and `gh pr list` for existing work. Resume your task's branch and worktree for review feedback or interrupted work. If someone else is already implementing it, coordinate before duplicating changes.

## Start in a new worktree

From the DarkForest checkout, replace the example slug with a short description of the change. Use a unique name if the path or branch is taken. Leave the starting checkout and its uncommitted changes untouched.

```sh
slug=filter-run-history
branch="codex/$slug"
tree="$HOME/.codex/worktrees/$slug/dark-forest"
git fetch origin main &&
  git worktree add --no-track -b "$branch" "$tree" origin/main &&
  cd "$tree" &&
  git status --short --branch
```

Continue only after confirming the path, expected branch and clean status. Run all remaining development commands in this worktree. If switching shells, restore the variables or use the actual paths and branch names.

## Implement and verify

Keep the diff focused. Add or update tests for changed behavior and document user-visible changes. For manual checks, choose a free port and keep the database and ingest key local to this worktree. The repository ignores the `state/` directory.

```sh
DARKFOREST_STATE_DIR="$PWD/state" DARKFOREST_PORT=8876 python3 -m darkforest.web
```

Open [the local dashboard](http://127.0.0.1:8876/dark-forest/) using the chosen port. Use synthetic events and point any test producer at the same port and key. Stop the server when finished.

- For Python changes, run `python3 -m unittest discover -s tests -t .` with Python 3.11 or newer.
- For browser changes, use Node.js 20 or newer. Run `npm ci`, `npx playwright install chromium` and `npm test`. Check the affected interaction and include a screenshot for visible changes when useful.
- Run both suites for changes spanning the server and browser. For documentation, check links and examples.

Fix failures caused by the change. Record any remaining failures or skipped checks and their impact in the PR.

## Commit and review

Stage intended paths explicitly and inspect `git diff --cached`. Exclude credentials, local state and unrelated edits. Use action-oriented messages such as `Filter run history by event kind`. **Keep task IDs out of commit subjects, bodies, trailers and PR titles.** Include a relevant tracker link only in the PR body.

After committing, check the full change against the latest base.

```sh
git fetch origin main &&
  git status --short --branch &&
  git diff --check origin/main...HEAD &&
  git log --format=%B origin/main..HEAD &&
  git diff origin/main...HEAD
```

Confirm all intended changes are committed and the branch contains only this task. If the base changed in a way that affects the work, integrate it and rerun affected checks.

## Open the pull request

After implementation, use the [PR writing skill](../.agents/skills/write-pr-description/SKILL.md) to prepare a title and body. Save the body in a temporary file outside the repository. Set `title` and `body_file` to the actual title and file path.

```sh
git push -u origin "$branch" &&
  gh pr create --draft --base main --head "$branch" --title "$title" --body-file "$body_file"
```

Use the returned URL to add per-file diff links to the body file and run `gh pr edit "$pr_url" --body-file "$body_file"` with `pr_url` set to that URL. Check the published title, body, base, head and draft status. For review changes, push to the same branch and refresh the description and verification results.

Report the URL, checks and any open risks. If publishing fails, keep the branch and worktree, report the exact blocker and provide the prepared title and body. Check for an existing PR before retrying.

## After merge

Leave the draft for maintainer review. Once merged, confirm the worktree is clean and any local state is disposable. From the original checkout, run `git worktree remove "$tree"` and `git branch -d "$branch"`. If Git refuses, inspect the remaining work before proceeding. Avoid forced cleanup.

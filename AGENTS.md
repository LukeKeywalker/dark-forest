# DarkForest coding instructions

Read the [development runbook](docs/development.md) before starting implementation, whether the task comes from a prompt, GitHub issue or another tracker.

- Give each new task its own branch and linked Git worktree from fresh `origin/main`. Make all edits, run checks and commit there. Resume the same worktree for follow-up work on that task.
- Keep task IDs out of the entire commit message and PR title. Put any relevant issue or tracker link in the PR body only.
- After implementation and verification, push the task branch and open a draft PR against `main`. Use the repository's [write-pr-description skill](.agents/skills/write-pr-description/SKILL.md) for the initial body and updates.
- Return the PR link, verification results and any remaining blockers. Leave merging to the maintainer unless explicitly asked.

---
name: write-pr-description
description: Write or revise concise, human-readable pull request descriptions with a reviewer-focused overview, per-file notes grouped by module and linked to GitHub PR diffs, and test changes and coverage grouped after production changes.
---

# Write a pull request description

Write for a reviewer encountering the change for the first time. Explain the gist of the complete change, then give enough detail to orient their review. Return a concise title and a ready-to-paste Markdown PR body. Use the [development runbook](../../../docs/development.md) when opening or updating a PR.

Describe the outcome in the title. Keep all task identifiers out of titles and commit messages, including prefixes, suffixes and trailers. When useful, link the source issue or task in the body after the summary. Omit private context and skip this line for a manual request without a public reference.

## Ground the description in the change

- Establish the intended comparison from the request or PR metadata. For an existing PR, inspect its full diff and changed-file list against its base. For a local branch, use the merge base with the intended target branch; do not assume the latest commit represents the whole PR. Include uncommitted changes only when they belong to the requested scope.
- Read the complete diff and enough surrounding code to understand the resulting behavior. Use issue context or commit messages to clarify intent, without substituting them for the actual changes.
- Inspect added and modified tests, including their assertions, fixtures, and parameterized cases. Identify the behaviors they check and any available execution results.
- If the base or source material is unavailable and materially affects the description, ask for the missing information. With a partial diff, label the draft as partial instead of implying complete file coverage.

## Resolve GitHub file links

- Discover the actual PR from the supplied URL or the current branch's PR metadata. For example, use `gh pr view --json url,files,baseRefName,headRefName`; select the requested PR explicitly when one was supplied. Use its canonical URL, including the correct host and base repository for fork PRs. Obtain the complete changed-file list, paginating API results when needed.
- Make every file label a Markdown link to that file's entry in the PR's Files changed view. Keep the visible label relative to its group prefix, using `[short/path.md](file-diff-url)` with a plain label. Apply this to production, test, support, and deleted files. Repository blob URLs, raw-file URLs, local paths, and the PR overview are not file-diff links.
- Prefer the file anchors exposed by the actual PR page. When constructing standard GitHub links, use `<canonical-pr-url>/files#diff-<digest>`, where `digest` is the lowercase SHA-256 hex digest of the exact full repository-relative filename encoded as UTF-8. Compute it with code, such as `hashlib.sha256(path.encode("utf-8")).hexdigest()`. Preserve case and directory separators; do not hash the shortened label, URL-encode the path before hashing, or append a newline.
- Use the filename reported by the PR's changed-file data. For renames, use the new filename for the diff target and retain the old-to-new path description; for deletions, use the deleted filename. Check the actual page anchor when a rename or host-specific UI leaves the target uncertain.
- Verify that each linked filename belongs to the selected PR. When the PR view is accessible, spot-check a generated link against its actual file anchor; prefer observed anchors if the UI uses a different scheme. Do not claim a browser check unless performed.
- If the PR does not exist yet or cannot be identified, finish the draft with unlinked short file labels. If creating the PR is already part of the task, fill in the links after creation returns its real URL. Otherwise, briefly state outside the PR body that links require the PR URL. Never invent a repository, PR number, or target anchor, and never leave placeholder URLs in the delivered description.

## Write these three sections

### Reviewer summary

Use one short paragraph, usually two or three sentences. Lead with the problem or purpose and explain the overall change and resulting behavior. Connect changes across files into a coherent account. If the PR has several independent changes, cover each material part briefly.

Include a concrete before/after example or a significant compatibility implication when it helps the reviewer. Describe a refactor or maintenance change accurately when there is no intended behavior change. Ground motivation and impact in the available evidence.

### Changes by module

Present production code and other non-test changes first. Put all test files and test-only support files in the final Tests section, including tests colocated with production code.

Group files under meaningful module or shared-directory headings. Show the common repository-relative directory prefix once in the heading, then show only the remaining path in each file bullet. Choose a useful module boundary rather than a shallow prefix shared by unrelated modules. Avoid reproducing every level of the directory tree or forcing headings for isolated files.

For example, under **Documentation** (directory `docs/`), a draft entry before PR creation could read:

- `development.md` explains how to start a task in an isolated worktree.

After creation, link the filename to the actual PR diff as described above.

Keep each file identifiable. the heading prefix plus the displayed suffix must resolve to its full repository-relative path. Retain subdirectories when necessary to distinguish identically named files. If a logical module spans separate directory roots, use separate prefix groups rather than ambiguous shortened names. Use a simple path entry for an isolated file when grouping adds nothing.

Use one bullet per changed file, followed by one short sentence explaining what changed and, where useful, why. Across this section and Tests, cover every added, modified, deleted, and renamed file, including configuration, documentation, generated files, and lockfiles. For a rename, use a single entry showing the old and new paths; spell out both repository-relative paths if the move crosses group boundaries. Keep mechanical changes brief, but retain a distinct entry for each file.

Describe meaningful behavior or responsibility rather than enumerating symbols or narrating lines of code.

### Tests

Place this section after all production and other non-test changes. Group test files by module or shared directory using the same prefix-and-suffix layout and GitHub diff links. Keep one concise entry per changed test file, summarizing both its change and the behavior it checks; do not repeat it in Changes by module.

Describe the scenario and expected result, including relevant failure cases, boundaries, or regressions. Combine related test cases within a file's entry rather than listing each test name or saying “added unit tests.” Include test-only fixtures, helpers, configuration, and snapshots here, explaining their role without attributing assertions to them. Describe deleted or renamed tests accurately instead of implying added coverage.

Distinguish test coverage from execution. Report commands and outcomes only when supported by supplied results or an observed run. If execution is unverified, say so briefly. If no tests were added or updated, state that explicitly; any existing tests run belong in a separate execution note within this section. Do not invent reasons for missing tests or treat changed fixtures alone as proof of additional coverage.

## Keep it concise and readable

- Use plain language, active verbs, and concrete statements. Use a short summary and brief file entries, even for a large PR.
- Omit repeated explanations, promotional language, generic assurances, development chronology, and abandoned approaches unless they explain a material tradeoff.
- When revising a description, rewrite it around the final implementation rather than appending a history of edits.
- Follow an explicitly requested format or the repository's PR template while preserving the reviewer summary, per-file notes, and test coverage in the appropriate sections.
- Before returning the body, reconcile the file entries across both sections with the complete changed-file list. Check that shortened paths resolve unambiguously, every file link targets its entry in the correct PR, no template URLs remain, each file appears once, all test groups follow production changes, and each test-coverage or execution claim has evidence.

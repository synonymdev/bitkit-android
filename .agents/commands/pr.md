---
description: "/pr [base] [--dry] [--draft] [-- instructions] — Create a PR on GitHub"
argument_hint: "[branch] [--dry] [--draft] [-- instructions]"
allowed_tools: Bash, Read, Glob, Grep, Write, AskUserQuestion, mcp__github__create_pull_request, mcp__github__list_pull_requests, mcp__github__get_file_contents, mcp__github__issue_read
---

Create a PR on GitHub using the `gh` CLI for the currently checked-out branch.

**Examples:**
- `/pr` - Interactive mode, prompts for PR type
- `/pr master` - Interactive with explicit base branch
- `/pr --dry` - Generate description only, save to `.ai/`
- `/pr --draft` - Create as draft PR
- `/pr develop --draft` - Draft PR against non-default branch
- `/pr -- focus on commit abc123` - With custom instructions for description
- `/pr master --draft -- describe migration test in QA` - Combined with all options

## Steps

### 1. Check for Existing PR
Run `gh pr view --json number,url 2>/dev/null` to check if a PR already exists for this branch.
- If PR exists and the user explicitly requested a description update (models, relationships, or the full body): follow "Updating an existing PR description" below, then stop. Otherwise output `PR already exists: [URL]` and stop.
- If no PR: Continue

### 2. Parse Arguments
- `--dry`: Skip PR creation, only generate and save description
- `--draft`: Create PR as draft
- First non-flag argument: base branch (default: auto-detected, see Step 2.5)
- Everything after `--` separator (if present): Custom instructions for PR generation
- **If no flags provided**: Use `AskUserQuestion` to prompt user:
  - Open PR (create and publish)
  - Draft PR (create as draft)
  - Dry run (save locally only)

### 2.5. Determine Base Branch
If no base branch argument provided, detect the repo's default branch:
- Run: `git symbolic-ref refs/remotes/origin/HEAD | sed 's@^refs/remotes/origin/@@'`
- Use result as default (typically `main` or `master`)
- If command fails, fall back to `master`

### 3. Gather Context
- Get current branch name: `git branch --show-current`
- Extract repo identifier: `git remote get-url origin | sed 's/\.git$//' | sed -E 's#.*[:/]([^/]+/[^/]+)$#\1#'` (e.g., `synonymdev/bitkit-android`)
- Read PR template from `.github/pull_request_template.md`
- Fetch 10 most recent PRs (open or closed) from the extracted repo for writing style reference
- Run `git log $base..HEAD --oneline` for commit messages
- Run `git diff $base...HEAD --stat` for understanding scope of changes
- List the journeys the branch adds or updates: `git diff --name-only --diff-filter=d $base...HEAD -- journeys | grep '\.xml$'`
- Read `docs/screens-map.md` as the starting point for locating relevant Figma frames when the diff has user-visible UI changes
- **If custom instructions provided:**
  - If instructions reference a specific commit SHA (pattern like `commit [a-f0-9]{7,40}`):
    - Read full commit message: `git log -1 --format='%B' <commit_sha>`
  - Store instructions for use in description generation
- **Read instruction files from `.ai/pr/`:**
  - Scan `.ai/pr/` for markdown files: `ls .ai/pr/*.md 2>/dev/null`
  - Read each `.md` file found (using the Read tool)
  - Treat their contents as supplementary instructions for description generation, merged with any `--` instructions
  - These file-based instructions follow the same priority rules as custom `--` instructions (see Step 6, "Custom Instructions")
- **Scan for media files in `.ai/pr/`:**
  - List non-markdown files: `ls .ai/pr/* 2>/dev/null | grep -vE '\.md$'`
  - Supported types: `.png`, `.jpg`, `.jpeg`, `.gif`, `.mp4`, `.mov`, `.webm`, `.webp`
  - Store the list of found media files with their paths for use in Preview section (Step 6)

### 4. Extract Linked Issues
Scan commits for issue references:
- Read commit messages with `git log $base..HEAD --format=%B`; collect unique issue references,
  preserving repository-qualified references and full GitHub issue/PR URLs. Resolve bare `#123`
  references in the current repository.
- Fetch each candidate with `gh api "repos/OWNER/REPO/issues/NUMBER"`; read its title and check
  whether the response has a `pull_request` field (which identifies a PR, not an issue).
- Resolve each reference against its own repository and verify it is an issue before using a
  closing keyword. Related PR references belong under Related PRs; do not turn Twin, Companion,
  or Dependency PR numbers into issue-closing lines.
- These will be used to start the PR description with linking keywords (see Step 6)

### 5. Identify Suggested Reviewers
Find potential reviewers based on:
- `.github/CODEOWNERS` file patterns (if exists)
- Recent contributors to changed files: `git log --format='%an' -- $(git diff $base..HEAD --name-only) | sort | uniq -c | sort -rn | head -3`
- Exclude the current user from suggestions

### 6. Generate PR Description
Starting from the template in `.github/pull_request_template.md`:

**Title Rules:**
- Format: `prefix: title` (e.g., `feat: add user settings screen`)
- Keep under 50 characters
- Use branch name as concept inspiration
- Prefixes: `feat`, `fix`, `chore`, `refactor`, `docs`, `test`

**Issue Linking (at the very start):**
If linked issues were found in commit messages, begin the PR description with linking keywords:
- Use `Fixes #123` for bug fixes
- Use `Closes #123` for features/enhancements
- Preserve `owner/repo#123` for cross-repository issues; never strip their repository qualification
- One per line, before the "This PR..." opening separated by one empty line
- Reference: https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/using-keywords-in-issues-and-pull-requests

Example:
```
Fixes #528
Closes #418

This PR adds support for...
```

**Related PRs:**
- After any issue-closing lines and before the opening summary, add applicable `Twin:`, `Companion:`,
  and `Dependency:` lines, in that order. Omit labels with no confirmed relationship; do not add
  empty placeholders or `N/A` lines. Use `owner/repo#number`, or a Markdown link with that label,
  so the PR number identifies the correct repository. Use one line per related PR when needed.
- `Twin:` is the matching implementation of the same change in the other native Bitkit app:
  Android points to `synonymdev/bitkit-ios#number`, and iOS to `synonymdev/bitkit-android#number`.
  E2E tests and libraries are not native twins.
- `Companion:` is related coordinated work that is not a prerequisite, such as coverage in
  `synonymdev/bitkit-e2e-tests`.
- `Dependency:` is a PR whose changes are required to build, validate, or ship this change, such as
  a `synonymdev/bitkit-core` or other library PR. State any required merge/release order or published
  version in the description; linking the PR does not imply its artifact is already available.
  If a related E2E or app PR is itself a prerequisite, label it Dependency rather than Companion
  (repository name alone does not determine the role). A twin can also be a dependency when both
  relationships genuinely apply; state the reason.
- Confirm references from the user's supplied links, existing PR/issue links, and the candidate
  PR's body and diff. Read the candidate PR to verify repository, number, scope and status. Branch
  names or similar titles alone do not prove a relationship. If pairing is ambiguous, report it
  and ask for the missing reference rather than guessing; do not block an unrelated standalone PR.
- When the PR closes no issue, end this block with a `Source:` line (see Source line in
  `AGENTS.md`); a PR that closes an issue inherits the issue's source and adds none.
- For an existing `Counterpart:` line, classify the actual relationship and replace it with the
  appropriate label when updating relationships. Do not duplicate the same link under equivalent
  labels or edit the other PR automatically without authorization.

**Opening Format:**
- Single change: Start with "This PR [verb]s..." as a complete sentence
  - Example: `This PR adds a Claude Code /pr command for generating PRs.`
- Multiple changes: Start with "This PR:" followed by a numbered list
  - Example:
    ```
    This PR:
    1. Adds a Claude Code /pr command for generating PRs
    2. Fixes issue preventing Claude Code reviews to be added as PR comments
    3. Updates reviews workflow to minimize older review comments
    ```
- Each list item should start with a verb (Adds, Fixes, Updates, Removes, Refactors, etc.)

**Description Rules:**
- One bullet per change under `### Description`: what changed and why, in one sentence each (`Adds X so that Y`, `Fixes X because Y`)
- Base content around all commit messages in the branch
- Use branch name as the conceptual anchor
- Match writing style of recent PRs
- Focus on functionality over technical details
- Avoid excessive bold formatting like `**this:** that`
- Minimize code and file references like `TheClassName` or `someFunctionName`, `thisFileName.ext`
- Exception: for refactoring PRs (1:10 ratio of functionality to code changes), more technical detail is ok

**Out of Scope (`#### Out of Scope`, a subsection at the end of `### Description`):**
- The section guards the PR's scope: it keeps the PR contained to what it is meant to address, so it does not grow with every related finding. Only critical and HIGH findings and reachable correctness bugs widen the scope; MEDIUM findings are a judgment call
- Required for `feat`, `fix`, and `refactor` PRs: one bullet per item the PR deliberately leaves out, with the file or area it covers when there is one (`path/or/area: item`); `None.` when nothing adjacent is held back
- Not needed for version bumps, changelog-only changes, dependency bumps, and release PRs; other `chore`, `docs`, and `test` PRs include it at the author's discretion. Any PR that defers a review finding carries the section, release PRs included
- When writing the PR, think about the separate things that could come up in it (adjacent bugs, edge cases, cleanups, behaviour left unchanged) and list the ones it deliberately won't touch. List only items a reviewer could plausibly expect this PR to change; unrelated work stays out
- File an issue for each item that is real work and link it on the bullet; with `--dry`, leave such items unfiled in the saved description and file and link their issues only when the PR is created
- Add each deferred review finding as a bullet linking its issue and its review thread (see Review Findings in `AGENTS.md`)
- Derive candidates from commit messages, linked issues, and review discussion; ask the user when unsure
- Reviewers, human and automated, read the bullets as the author's non-goals

**Custom Instructions (if provided):**
When the user provides custom instructions after `--`:
- Parse any referenced commit SHAs and read their full messages
- Focus the description content on areas the user emphasizes
- Structure QA Notes according to user's specific manual testing instructions and automated coverage notes
- Custom instructions take priority over default generation rules for sections they address
- Preserve exact manual testing steps provided by the user (don't summarize or omit details)
- If custom instructions include automated checks or coverage notes, place them under `#### Automated Checks`

**Models used:**
- Include `### Models used` using the policy in `AGENTS.md` under Agent workflow.
- Always include `Planning/scoping`, `Implementation`, and one `Review` entry. Aggregate all review
  passes into that entry: list each distinct model/effort pair once, separated by commas. Do not
  create numbered review-model rows. Repeated use of the same pair needs no duplicate entry.
- Optionally add `- Review rounds: N` when the number of completed review passes is known. Omit it
  when unknown; count passes, not individual parallel reviewer agents.
- Use reported model names, `Not used` for a phase without AI involvement, or `Unknown` if the model
  was not recorded. Use `Review: Not performed` if there has been no review. The same model is valid
  in every phase; never substitute the PR-writing model for an unknown earlier model.
- Include each model's actual reasoning effort as `` `model-name` (reasoning: `medium`) ``. Consult
  the session/run records using AGENTS.md under Resolving model metadata, including separate
  reviewer/subagent records. Use fallback values only after that lookup and add the required brief
  metadata note. Never infer effort from the model or current configuration; omit effort for
  `Not used` and `Not performed`.
- Wrap the model name and reasoning value in separate inline-code spans; keep the phase label
  and `(reasoning: ...)` punctuation outside them.
- When updating an older PR, collapse per-round rows into Review without losing known model/effort
  pairs. Preserve any known round count if included. Update the aggregate after subsequent reviews.
  This is informational; it does not require different models or certify review quality.

**QA Notes / Validation:**
- QA Notes separate actionable human QA instructions from automated verification coverage.
- Follow `AGENTS.md` under Stable QA case IDs: label manual cases `1.`, `2.` (sub-cases
  `2a`, `2b`) and journeys `J1`, `J2`. Keep existing IDs on description updates, assign
  new IDs after the highest previously assigned ID, and never reuse retired IDs.
  Note removed IDs and reasons outside runnable checkboxes; reference IDs in Evidence,
  Gaps and review/test reports, preserving the revision each result actually tested.
- Always use this structure:
  ```md
  ### QA Notes
  #### Setup
  #### Journeys
  #### Manual Tests
  #### Automated Checks
  #### Evidence
  #### Gaps
  ```
- Strongly recommend that authors run the tests they request from reviewers before requesting
  review, following `AGENTS.md`'s Author verification guidance. Existing mandatory checks still apply.
- Under `#### Evidence`, briefly identify the cases the author actually verified, app commit/build,
  environment, observed results, and supporting report/artifact links where useful. Distinguish tests
  added or requested from tests executed; a checkbox alone does not establish a complete pass.
- Under `#### Gaps`, identify failed, blocked or untested cases, the failure or reason for not running
  them, and missing prerequisites. Do not present partial verification as a complete pass. Use
  `None` only when no applicable gaps remain. Documentation-only changes can report documentation
  checks and a justified runtime `N/A`. Preserve authored notes and the tested revisions on updates.
- Under `#### Setup`, follow `AGENTS.md`'s Device-test setup guidance: give executable steps or a
  reproducible shared recipe plus PR-specific deviations for the journeys/manual tests requested.
  Include necessary service/library versions or pins, staging vs local backend/network, flags,
  prerequisites, fixture accounts/identities and preparation/reset steps. Resolve recipe branches
  to commits. Do not assume staging includes new Shop/Marketplace, Pubky Ring, homeserver or library
  versions; explain compatible setup or missing prerequisites. Keep details proportional; use a
  justified `N/A` when no device tests apply (for example, documentation-only changes).
- Under `#### Journeys`, list every journey the branch adds or updates (Step 3), one per line as an unchecked checkbox (`- [ ] `), then its stable journey ID (`J1: `), then `new` or `updated`, then the bare journey file name in backticks, then a dash and what the journey proves.
- List a journey as `temporary` only when the user asks for one in custom instructions or a `.ai/pr/` file: a reproduction that needs a code change or data that will not exist on master. Put its XML, and any code change as a `.diff`, in a collapsed `<details>` block under its line, and do not commit it. Never add one unasked; at most, suggest it to the author and ask whether they agree.
- Reference journeys by bare file name only, never the full path. Only when two listed journeys share the same name, prefix the shortest leading path segment(s) that disambiguate them, the same rule as test files.
- A PR with a user-visible change adds or updates the journey that proves it, and any journey whose route the diff changes; list them all. Reviewers drive the listed journeys on a device.
- `#### Journeys` takes one of two empty values: `N/A — no user-visible behaviour change.` when the diff changes nothing a user can see, and `N/A — not drivable; see Manual Tests.` when it does but every flow it touches needs a capability the Capabilities table in `journeys/README.md` does not list. The second value requires a matching step under `#### Manual Tests`.
- Leave every checkbox under `#### Journeys` and `#### Manual Tests` unchecked; the reviewer ticks a line after driving it on the PR head.
- When the diff changes user-visible behaviour and no journey covers it, stop and report the flows that need a journey. A flow the Capabilities table cannot provide is the exception: record it under `#### Manual Tests` naming the missing capability instead of stopping.
- Under `#### Manual Tests`, write a step only when it needs a capability the Capabilities table in `journeys/README.md` does not list, and name that capability in the step. Everything a journey can drive belongs under `#### Journeys`.
- Keep local verification commands, Gradle tasks, detekt, lint, unit tests, build passes, cargo test, cargo clippy, npm test, typecheck, CI coverage, or similar automated checks out of `#### Manual Tests`; summarize them under `#### Automated Checks` when they add useful context.
- Use `#### Automated Checks` for a flat list of automated verification evidence, in the keyword order `added`, `updated`, `removed`, `ran`: the keyword, the bare test file name in backticks, then a dash and the behaviour it proves.
- Reference test files by bare file name only (e.g. `HwWalletRepoTest.kt`), never the full path. Only when two referenced test files share the same name, prefix the shortest leading path segment(s) that disambiguate them (e.g. `repositories/FooTest.kt` vs `viewmodels/FooTest.kt`).
- For a `removed` item, state why the coverage was removed.
- Use `ran` only for checks CI does not run. Do not list standard CI or PR bot commands just because they run for every PR.
- List raw commands under `ran` only when they were run locally, are non-standard, use special flags or environment values, validate workflow behavior, or explain a meaningful verification gap.
- For workflow behavior validation, include `(after merge)` in the automated check item because workflow changes only take effect for PRs opened after the workflow update merges.
- If no step needs a missing capability, write `N/A` under `#### Manual Tests`.
- If no automated checks were run and no automated coverage changed, write `N/A` under `#### Automated Checks`.
- Write manual tests using this template:
  ```md
  - [ ] {manual_case_id}. {optional_condition + →} {action} → {expectation} — {missing capability} not in Capabilities
  ```
- Use `regression:` for regression checks, positioned at the start of the action.
- Always use `→` to denote navigation, for example `Send → Amount`; the last `→` introduces the expectation.
- Use screen names from code, formatted as separate words without the `Screen` suffix, for example `SendAmountScreen` becomes `Send Amount`.
- Use short-form wording like `in-sheet` for sheet screens, `nav` for navigation, `back` for back nav, and `LN` for Lightning Network.

**Design Section:**
Include `### Design` when the PR template contains a `### Design` heading, and apply exactly one case:
- User-visible UI changes with an existing design: link the relevant Figma frames. Start with `docs/screens-map.md` for mapped screens; link known handoff frames directly for sheets, dialogs, reusable views, and other UI outside the map.
- UI changes mapped to `todo` or `n/a`, or other UI changes without an available design, including new features: write `N/A — no design available.` Creating a design is never required.
- Changes without user-visible UI changes: write `N/A — no UI changes.`
- Genuinely uncertain frame matches: report the uncertainty honestly; never invent links.

Reviewers may make at most one advisory request per PR when an existing-design UI link is omitted or an out-of-map `N/A — no design available.` claim is unverified. Valid mapped `todo`/`n/a` cases and `N/A — no UI changes.` require no request. Missing links never block approval, CI, PR creation, or review readiness.

**For library repos (has `bindings/` directory or `Cargo.toml`):**
These repos have no `journeys/`, so the walkthrough stays under `#### Manual Tests` and needs no capability reason. Structure it around integration validation only. Automated checks belong under `#### Automated Checks`.

Example:
```
### QA Notes
#### Manual Tests
- [ ] 1. Consumer app → exercise the updated binding flow → behavior matches the previous release
- [ ] 2. `regression:` Android integration screen → trigger the changed API path → no crash or stale data
#### Automated Checks
- added `FooBindingTest.kt` — covers the updated Android API path
- ran `cargo test --all-features` — binding round-trip CI does not build
```

Concrete style target:
```md
### QA Notes
#### Journeys
- [ ] J1: new `send-amount-over-balance.xml` — error shows before the 15 s timeout
- [ ] J2: updated `lightning-transfer-detail.xml` — the detail shows the transfer amount and fees
#### Manual Tests
- [ ] 1. Pair a Trezor over BLE → Home shows the hardware wallet card — BLE pairing not in Capabilities
#### Automated Checks
- added `TransferViewModelTest.kt` — rejects amounts over the spending balance
- updated `SendFlowTest.kt` — fixed-amount invoice skips the Amount screen
- removed `OldFlowTest.kt` — flow no longer exists
```

**Preview Section (conditional):**
Only include if the PR template (`.github/pull_request_template.md`) contains a `### Preview` heading:

- **If media files were found in `.ai/pr/`:**
  - For each media file, add a labeled markdown placeholder in the Preview section
  - Use format: `<!-- MEDIA: .ai/pr/filename.ext — Upload this file here via GitHub web UI -->` as a marker
  - Add a brief description comment based on the filename (e.g., `pay2blink.mp4` -> "Pay to Blink flow recording")
  - Example output:
    ```
    ### Preview

    <!-- MEDIA: .ai/pr/pay2blink.mp4 — Upload this file here via GitHub web UI -->
    ```

- **If no media files found in `.ai/pr/`:**
  - Fall back to generated placeholders: `IMAGE_1`, `VIDEO_2`, etc.
  - Add code comment under each placeholder describing what it should show
  - Example: `<!-- VIDEO_1: Record the send flow by scanning a LN invoice and setting amount to 5000 sats -->`

### 6b. Verification and review

Open work-in-progress PRs as drafts; publish a non-draft PR only when ready for review after
applicable validation. Do not cycle an already-ready PR through draft merely to suppress automated
reviews during feedback fixes: returning to ready can trigger another review even when ordinary
pushes would not. Check configured triggers, and return to draft when the change is no longer
review-ready or the user requests it. Follow `AGENTS.md`'s Draft status and review readiness guidance;
draft status cannot guarantee that all automation skips the PR. Keep explicitly requested drafts
as drafts and do not undraft as a side effect of description updates.

Before publishing, apply the verification requirements in `AGENTS.md` under Agent workflow.
Prefer an independent subagent review with fresh context as described there before marking the PR
ready for human review. Summarize the models used for completed reviews under Review; include a
round count only when known.
A dry run only prepares the description; it does not certify verification or review completion.

### 7. Save PR Description
Before creating the PR:
- Get next PR number: `gh api "repos/$REPO/issues?per_page=1&state=all&sort=created&direction=desc" --jq '.[0].number'` then add 1 (using repo from Step 3)
- Create `.ai/` directory if it doesn't exist
- Save to `.ai/pr_NN.md` where `NN` is the predicted PR number

### 8. Create the PR (unless --dry)
If not dry run:
```bash
gh pr create --base $base --title "..." --body "..." [--draft]
```
- Add `--draft` flag if draft mode selected
- If actual PR number differs from predicted, rename the saved file
- **If media files exist in `.ai/pr/`:**
  - Output the PR edit URL for easy access (append `/edit` to the PR URL)
  - Instruct the user to drag-and-drop each media file into the Preview section via the GitHub web UI
  - Note: GitHub does not support programmatic media upload to PR bodies

### 8b. Changelog Fragments

If the PR is user-facing, verify the branch adds exactly one changelog fragment under `changelog.d/next/` or `changelog.d/hotfix/`.
Do not edit `CHANGELOG.md` in normal PRs.
If the PR was created (not dry run), rename any new changelog fragment whose filename does not start with the actual PR number to `<PR_NUMBER>.<category>.md`, preserving the category (`added`, `changed`, `deprecated`, `removed`, `fixed`, or `security`).
If any fragment was renamed, create a follow-up commit with message `chore: rename changelog fragment` and push it.

### 9. Output Summary

**If PR created:**
```
PR Created: [PR URL]
Saved: .ai/pr_NN.md

Suggested reviewers:
- @username1 (X files modified recently)
- @username2 (CODEOWNER)
```

**If dry run:**
```
Dry run complete
Saved: .ai/pr_NN.md

To create PR: /pr [--draft]

Suggested reviewers:
- @username1 (X files modified recently)
- @username2 (CODEOWNER)
```

**Media TODOs (only if Preview section was included):**
If the PR description includes a Preview section, append media action items:

If media files were found in `.ai/pr/`:
```
Media to upload (drag-and-drop into Preview section on GitHub):
- .ai/pr/pay2blink.mp4
- .ai/pr/screenshot.png
```

If no media files were found (generated placeholders):
```
## TODOs
- [ ] IMAGE_1: [description]
- [ ] VIDEO_2: [description]
```
List all media placeholders as TODOs with their descriptions.

### Updating an existing PR description

When the user explicitly requests a model-section, relationship, or full-description update:
- Read the current body and actual base with `gh pr view --json number,url,body,baseRefName`.
- For a model-only update, apply Models used above. For a relationship-only update, apply Related
  PRs above. Preserve all other PR content, including authored QA notes and known model metadata.
- For a requested full-description update, gather current branch/issue context using Steps 3–6,
  comparing against the PR's actual base. Reconcile with the existing description; retain still-valid
  authored QA instructions, stable case IDs and known model/effort pairs rather than replacing them with defaults.
- Save the complete updated body to `.ai/pr_NN.md` using the actual PR number. With `--dry`, stop
  after saving and report the path; otherwise apply it with `gh pr edit NN --body-file .ai/pr_NN.md`.
- Description-only updates do not require application checks or an additional code review. When
  source also changed, apply the repository verification requirements before publishing the update.
- Keep the existing PR's draft/ready state; do not create a duplicate PR or mark it ready implicitly.

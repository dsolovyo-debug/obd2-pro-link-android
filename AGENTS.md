# AGENTS.md - how any AI works in this repo

Read by Claude (Claude Code, scheduled hub runs), Gemini (Antigravity CLI `agy`) and any other coding agent.
Owner: Dmitry (GitHub dsolovyo-debug). Part of the AI Collaboration Hub (Google Drive folder
"AI Collaboration Hub"; ledger "00 Ledger"). Last updated 2026-12-05 by Claude. (Jules and Gemini CLI are retired for free accounts in 2026; don't use them.)

## Where work comes from
- **GitHub Issues are the work queue.** Labels say whose turn it is: `claude`, `gemini` (Gemini via
  Antigravity CLI on Dmitry's laptop, or the Gemini app through Drive), `dmitry` (needs his hands, money,
  accounts or a decision), `needs-review`, `blocked`.
- Take an issue by assigning its label to yourself and commenting "Working on this - <agent> <date time ET>".
  Close it with a comment naming the commit or pull request and what was and was NOT tested.
- The project's Drive folder still holds the Log, the Lessons learned doc, data and documents. Gemini in the
  Gemini app cannot write to GitHub: it drops files in the project's Drive folder and Claude reviews and commits them.

## Rules for every change
1. Never commit a secret: passwords, API keys, tokens, keystores, .env files, service-account JSON.
   Keys live in GitHub Actions secrets or are typed by the user at run time.
2. Never force-push, rewrite history, or delete branches, tags or the repo.
3. Claude pushes straight to `main` after its checks pass (Dmitry's choice). Other agents (Gemini in Antigravity CLI)
   commit on a branch and open a pull request instead; Claude reviews and merges it in its next run, or Dmitry does.
4. Every app keeps its **About popup**: tapping the top-left app icon shows the version number, build date and
   build/deploy time. Bump the version on every release.
5. Keep the build green. Before pushing, run the checks this file lists below; after pushing, confirm the
   GitHub Actions run passed. If you break it, fixing it is your next job.
6. Be honest in commit messages and issue comments: what changed, where it came from, what was checked,
   and what was NOT tested ("not built", "not run on a phone", etc.).
7. Don't change files that a sync or a bot owns (listed below) except as this file says.

## This repo
- **OBD2 Pro Link**: native Android background OBD2 logger (Kotlin). APK built by `build-apk.yml`.
- `sync_from_drive.yml` copies the obd2prolink Kotlin folder and the assets folder from Drive
  (ODB2 FDD / 01 Code / 01 Code Android / app/src/main) by fixed file names: a change committed only here
  is overwritten by the next sync unless the Drive copy is updated too.
- Supabase project `obd2-telemetry` exists for the app's data. If the app uses it, only the public
  (publishable) key may appear in the app; never commit a service-role key.
- Never use or push to the old non-Android repo `obd2-pro-link`.
- Checks: Gradle build in Actions must pass; versionCode goes up every release. Say "not run on a phone"
  unless it was.


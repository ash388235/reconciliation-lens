# UI end-to-end tests

Browser scenarios for the bundled web UI (plain Node + Playwright, headless Chrome). They drive the real UI against
running servers and check what a user sees, plus a few API calls to verify what the UI sent.

## Run

```bash
mvn -q -DskipTests package
src/test/e2e/start-servers.sh            # 8081: security off; 8086: basic login + four-eyes (users below); 8087: detail rows capped at 5
node src/test/e2e/run-all.js             # all scenarios; or: run-all.js ui | run-all.js security
```

Environment: `RECON_URL` (default `http://localhost:8081`), `RECON_SEC_URL` (default `http://localhost:8086`), `RECON_CAP_URL` (default `http://localhost:8087`),
`PLAYWRIGHT_PATH` (path of the `playwright` package, default `/opt/node22/lib/node_modules/playwright`),
`CHROME_PATH` (default `/usr/bin/google-chrome` if present, else Playwright's Chromium), `SHOT_DIR` (screenshots
and `results.json`, default `/tmp/recon-e2e`). Exit code 1 if any scenario fails; a failing scenario leaves a
`FAIL-*.png` screenshot. Console errors in the page fail the scenario.

The secured server must have users `ana` (ANALYST), `apu` (APPROVER), `vic` (VIEWER) and `adm` (ADMIN), password
`pw`, and `recon.signoff.four-eyes=true` (see `start-servers.sh`).

## Scenarios

| | |
|---|---|
| `ui.e2e.js` 01-17 | demo run and overview (review bar, lineage, ranked causes, provenance with SHA-256); drill portfolio → trades → collateral → security root cause; cause scope rows (POST /rows keys); row page with source rows A/B; unified issues grid; reviews (X-User name, driver, root cause, bulk rows, whole feed, history); sign-off approve/lock/reject; templates (save, rule, run with an uploaded source, rule applied); audit (filter, CSV); on-demand feeds ("diff on drill"); setup wizard with DATE / BOOLEAN types, per-side date formats, value map, advanced options and the data-quality view; edit and re-run; history delete (app confirm dialog) and Excel export via fetch with X-User; attribution (mixed / own causes, unaffected references, gross vs net note); stale warnings (STALE vs CHECK, WARNING review, dismissed count) and the unexplained filter; wizard guesses on a European CSV (business key, decimal comma, dates, price without total); template path patterns, hand rules with a band, rules saved from a review with drift and expiry; schema change (a column missing from the test run: banner, "missing in test run" headline tile, counted in the review bar, reviewed as Expected from the banner) |
| `security.e2e.js` S1-S5 | viewer is read-only; analyst reviews; four-eyes blocks the admin who ran the job, approver approves and the run locks; locked run cannot be reviewed; sign-in message on failed login |

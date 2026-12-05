# Product review: what this tool needs before banks pay for it

Reviewer role: product advisor. Audience: risk and Basel regulatory-reporting change and regression teams (baseline run vs test run).
Date: 2026-12-05. Basis: README, `src/main/java/com/recon/**`, `tools/generate_demo_data.py`, and the backend running the demo plus a hand-made edge-case feed.

Work that other engineers are already doing is **not** repeated as a gap here: persisted results (dump and reload), NAS/S3 inputs, on-demand linked diffs, source-row lookup (architect), and the rebuilt UI (UI designer). Where a must-have depends on that work, it says so.

---

## 1. Verdict

The core is strong for a pre-pilot product. The partitioned streaming engine is sound: it diffed 2M vs 2M rows in 14 s. The duplicate-key consolidation (sets and aggregates plus `row_count`) is a real differentiator. The multi-feed lineage with root-cause attribution (`/explain`, `/impact`) already does what generic diff tools cannot. On the demo it correctly traces P003's RWA change to the risk-weight methodology change (+846k across 13 trades) and to the SEC0005 price drop through COL0010. It also flags the stale COL0021 haircut case.

It is **not yet trustworthy enough for a regulatory user to sign a result**:
- Numeric parsing silently misreads European decimals: `1,5` is read as `15` and reported as a **match** with `15`.
- Duplicate keys in unique-key mode keep the first row silently. That row can show `MATCH` while a second, different row is ignored.
- Non-UTF-8 files fail with `Could not read file: Input length = 1`.
- Feed totals are summed for ratio columns. `avg_risk_weight_pct` shows a "total" of 352.58, which means nothing.
- Results are still lost on restart, though persistence is in progress.
- There is no record of who ran what, on which file versions, with which rules.
- There is no way to mark a diff as expected or explained and sign off the run.
- There is no login, no Docker image, no health endpoint, and only one test class.

Those gaps, not the features, are what a bank's model-risk, audit and InfoSec reviewers will block on. They are concrete and mostly small or medium.

---

## 2. Must-have before a first commercial pilot

Sizes: S = up to 3 dev-days, M = 1–2 weeks, L = 3+ weeks.

### M1. Exact, explicit numeric semantics (parsing, nulls, rounding, tolerance) — M
**Why.** A regression sign-off on RWA or capital is only worth something if "match" means exactly what the config says. Today's behaviour, found in `BigDecimalUtil.parse` and `CellComparer`:
- `1,5` and `15` match, because commas are stripped as thousands separators.
- Blank vs `0` is always a mismatch, with no option to change that.
- `NaN` and `nan` are compared as text.
- `%` is stripped, so `5%` equals `5`.
- `(12.5)` is read as negative, and that is not configurable.
- Rounding is always HALF_UP. HALF_EVEN is often what the producing system uses.
- With both tolerances set, absolute OR percentage applies, and percentage is measured against the baseline. The UI does not say this.

**Acceptance criteria**
- Per feed (overridable per column), the user can set: decimal separator, thousands separator, whether parentheses mean negative, and whether `%` is allowed.
- A value that does not parse under those settings is **reported as an error** (count plus sample cells), never silently read as text or as another number.
- Null policy per column: `blank == blank`, `blank == 0` (on or off), and which tokens count as null (`NULL`, `N/A`, `-`, `NaN`). Defaults are documented.
- Rounding mode can be chosen (HALF_UP, HALF_EVEN, DOWN).
- Tolerance mode is explicit: `abs`, `pct`, `abs AND pct` or `abs OR pct`. Percentage is measured against baseline or against max(|a|,|b|). It is shown in the column rule text and in the export.
- Unit tests cover every rule above, plus `1e3`, `-0`, `+5` and very large or high-precision values. The `1,5` vs `15` case must report a parse error or a mismatch, never a match.

### M2. Duplicate keys, data-quality errors and encodings are never silent — S/M
**Why.** A risk user must be able to tell "B equals A" apart from "we could not compare some of it". Today, in unique-key mode, extra rows for a key are dropped. The key can still show `MATCH`: the demo edge test had key 5 with values 7 and 8 on the baseline and 7 on the test run, and reported MATCH. A Latin-1 file fails with an unreadable error. Rows with the wrong number of fields are silently padded with blanks.

**Acceptance criteria**
- A key that has duplicates in unique-key mode gets status `DUPLICATE`, not `MATCH` or `DIFF`. The feed-level status cannot be "all matched" while duplicates exist. The summary and the export show the dropped rows.
- An encoding can be chosen at upload (UTF-8, UTF-8 BOM, ISO-8859-1, Windows-1252), with automatic detection as the default. A decode error names the file, line and byte offset.
- Ragged rows (too many or too few fields), blank keys and unparseable key values are counted per feed and listed with line numbers.
- The run has an overall **data-quality verdict**: `CLEAN`, `WARNINGS` or `ERRORS`. It is shown next to the diff verdict and included in the export and the API.

### M3. Typed columns beyond text and numeric: dates, timestamps, booleans and enum maps — M
**Why.** Risk feeds compare `as_of_date`, `maturity_date`, eligibility flags (`Y`/`N`/`TRUE`/`1`) and ratings across systems that format them differently. Today `28/11/2026` vs `2026-11-28` is a mismatch, and the only workaround is to ignore the column.

**Acceptance criteria**
- Column type `DATE` and `DATETIME`, with an input format per side (or ISO auto-detection), an optional time-zone normalisation, and a tolerance in days or seconds.
- Column type `BOOLEAN`, with configurable true and false tokens.
- An optional value-mapping table per column, for example rating `A+` to `A1` or `Y` to `TRUE`, applied before comparing and shown in the rule text.
- Excel dates are read as typed values, not through `DataFormatter` locale strings.

### M4. Audit trail and reproducibility for every run — M (depends on architect's persisted results)
**Why.** BCBS 239 and internal model-risk policy expect evidence of how a number was checked. An auditor will ask who ran it, when, on exactly which files, with which rules, and whether it can be re-run.

**Acceptance criteria**
- Each run stores: run id, user, start and end time, app version and git SHA, and the full resolved `ReconSetup` including every column rule and its defaults. For each input it stores the path or URI, size, last-modified time and **SHA-256**, plus row counts read and rejected.
- Saved feed definitions are versioned, so a change creates a new version. A run references the exact feed version it used.
- A "Re-run with same config" action reproduces the run. If any input checksum differs, it warns.
- The audit log can only be appended to. It records runs, config changes, sign-offs (M5) and exports, and can be exported as CSV.
- The run report (Excel or PDF) has a cover sheet with all of the above.

### M5. Review and sign-off workflow: mark diffs expected or explained — L
**Why.** This is the step that turns a diff tool into a regression-control product. In a release test of a Basel engine, most differences are intended: in the demo, the P003 risk-weight methodology change and the SEC0005 price move. The user needs to explain them once, see only what is unexplained, and have a second person sign off. Every established reconciliation product (Duco, SmartStream TLM, Gresham) centres on exception management with an audit trail.

**Acceptance criteria**
- At any level (feed, column, row, cell, or root-cause bucket from `/explain`), a user can set a status: `Unreviewed`, `Expected`, `Explained`, `Defect` or `Accepted with tolerance`. A comment and an optional ticket reference (for example a JIRA id) are required.
- **Explanation rules** can be reused across runs. Example: "risk_weight_pct for P003 with rating A or A- may change 50 to 65; release R-2026.12". Matching diffs are tagged automatically in the next run, and the user can see which rule tagged them.
- The summary shows counts and the RWA, EAD and capital delta that is **unexplained** vs explained.
- Run states are `Draft`, then `Submitted`, then `Approved` or `Rejected`. The approver must be a different user from the submitter (four-eyes). An approved run is locked.
- All actions are written to the M4 audit log.

### M6. Saved reconciliation templates, headless API/CLI and CI gating — M
**Why.** Regression checks run nightly or with every release candidate, not by clicking. Teams need "run template X on tonight's files and fail the pipeline if there are unexplained RWA diffs" (data-diff tools such as Datafold sell exactly this for CI).

**Acceptance criteria**
- A whole `ReconSetup` can be saved as a named, versioned template: feeds, links, rules, and file-location patterns with date tokens such as `s3://bucket/{cob}/trades_*.csv`.
- `POST /api/templates/{name}/runs {params}` starts a run. A CLI or `java -jar … run --template X --param cob=2026-12-04` blocks until the run finishes. Exit codes: 0 = clean or all explained, 1 = unexplained diffs, 2 = data-quality errors, 3 = failure.
- Pass and fail thresholds can be set per template. Example: fail if any portfolio's |Δ RWA| is over 0.1% or over 1m, or if there are unexplained diffs in listed columns.
- Results can be read as JSON over the API. A JUnit-XML or Markdown summary is available for CI.
- Scheduling: a cron expression on the template, or documented integration with Control-M or Autosys through the CLI. Pick one for the pilot.
- OpenAPI/Swagger documentation is published for all endpoints, and the API is versioned under `/api/v1`.

### M7. Authentication, authorisation and data entitlements — M/L
**Why.** InfoSec will not allow an unauthenticated web app holding trade and counterparty data on the bank network. Today anyone who can reach the port can read any result, upload any file, and delete saved feeds.

**Acceptance criteria**
- Single sign-on through OIDC or SAML (Azure AD, Okta, Ping), with LDAP as a fallback. Service-account tokens are available for M6.
- Roles: `Viewer`, `Analyst` (runs and comments), `Approver` (signs off), `Admin` (templates, settings).
- Data entitlements: a template or feed has an owner group, and runs and results are only visible to entitled groups. Optionally, rows are filtered by legal entity or desk column.
- Columns can be marked **sensitive** (counterparty name, LEI, account). They are masked in the UI and export for roles without the right to see them.
- CSRF protection, secure cookies and HTTPS-ready config. `recon.input-root` checks resolve symlinks (`toRealPath`) before the prefix check; today only `normalize()` is used. Upload size and type limits can be configured (today they are unlimited).
- A dependency vulnerability scan (OWASP dependency-check or Snyk) runs in the build.

### M8. Correct aggregate semantics for totals and rollups — S
**Why.** Users read the totals row first. Today every numeric column is summed. That is right for RWA and EAD but wrong for `avg_risk_weight_pct` (the demo shows a "total" of 352.58 vs 354.78) and for `risk_weight_pct` on trades (the `/explain` totals show a meaningless Δ of 255). A wrong number on screen damages trust in all the right ones.

**Acceptance criteria**
- Each numeric column has a `rollup` setting: `SUM`, `NONE`, `WEIGHTED_AVG by <column>`, `MIN` or `MAX`. Without one, ratio-like columns (names ending in `_pct`, `ratio` or `rate`) default to `NONE`, and the UI says so.
- Totals in the summary, in `/explain`, in group stats and in the export all follow the same setting.
- A test checks that the demo shows no total for `avg_risk_weight_pct`, or a total weighted by EAD.

### M9. Performance and scale evidence and limits — M
**Why.** Buyers will ask "will it do our 10M-row trade feed overnight, and what hardware does it need?". The README's 2M-row figure is one measurement on one shape of data.

**Acceptance criteria**
- A reproducible benchmark script (it can extend `tools/generate_demo_data.py`) covers 1M, 10M and 50M rows. Shapes: 15 columns vs 80 columns, unique keys vs a 10% duplicate-key consolidation, a 1% vs 30% diff rate, and with and without linked feeds.
- A published table shows wall time, peak heap, disk for partitions, and result-store size per case. It also gives the minimum heap and disk that are known to work.
- Behaviour is defined and tested when limits are hit: disk full, an out-of-memory error in one partition (very skewed key), and a cancelled run. Each gives a clear error, leaves no orphaned temp files, and leaves the server healthy.
- A run can be cancelled from the UI and the API. Concurrent runs are limited per user or queue (today there are 2 fixed threads and no queue visibility).

### M10. Observability and operability — S/M
**Why.** The bank's support team must be able to run this without the vendor in the room.

**Acceptance criteria**
- Spring Boot Actuator provides `/actuator/health` (liveness and readiness, including work-dir disk space and result-store reachability), `/info` with version, and Prometheus metrics: runs started, failed and duration, rows per second, queue depth, heap, disk. Today `/actuator/health` returns 404.
- Logs are structured JSON. Every line carries a run id and user, and cell values are never logged.
- Retention policy: uploads, partitions and stored results are cleaned up after N days or above a size limit, both configurable.
- An error in a run shows a message the user can act on, with the run id to quote to support.

### M11. Packaging, configuration and deployment — S/M
**Why.** Pilots are installed by the client's infrastructure team on their own hosts or Kubernetes, often without internet access.

**Acceptance criteria**
- A Dockerfile builds a non-root image with a pinned JRE and a health check. A sample `docker-compose` and a Helm chart (or a plain Kubernetes manifest) are provided. All `recon.*` settings can be set through environment variables. The image and the jar can be installed with no internet access.
- Secrets (S3 keys, OIDC client secret) come from environment or a secrets store, never from a committed file.
- Upgrades are safe: stored results and feed definitions written by version N can be read by version N+1, or are migrated with a clear message.
- Release notes and semantic versioning. The build produces an SBOM (CycloneDX).

### M12. Test suite and documentation fit for a vendor — M
**Why.** Today there is one test class (`DiffEngineTest`). A bank's vendor assessment will ask for test evidence, and users need a guide that explains rules precisely (see M1).

**Acceptance criteria**
- Engine unit tests cover every rule in M1, M2, M3 and M8. Integration tests run the API end to end on the demo data and assert the planted changes (see section 4). A golden-file test checks the Excel export. CI runs all of these on every commit.
- A **user guide** covers how matching works, each column rule with examples, how duplicate keys are consolidated, how to read `/explain` root causes, and the sign-off workflow.
- An **admin guide** covers install, config reference, sizing, backup and restore of results, and SSO setup.
- An **API reference** (OpenAPI) and a one-page **security overview** (data flows, where data is stored, encryption at rest and in transit, retention).

---

## 3. Should-have for v1, and nice-to-have later

### Should-have (v1)
- **Database sources.** Read the baseline or test run directly from a JDBC query (Oracle, SQL Server, Postgres, Snowflake) and from Parquet. Many risk engines write to tables, not files.
- **Column mapping and derived columns.** Different column names on each side (`rwa` vs `RWA_AMT`), unit scaling (thousands vs units), currency conversion with an FX feed, and simple expressions such as `ead - collateral_value`.
- **Row filters** per side, applied before diffing. Examples: `legal_entity = 'LE_UK'`, or excluding test portfolios.
- **Run-to-run comparison.** "What is new since yesterday's regression?" New and resolved diffs, and trend of unexplained RWA Δ.
- **Materiality ranking.** Sort portfolios and root causes by |Δ RWA| or capital, with configurable materiality thresholds (bps of total RWA). Use it as the default view.
- **Root-cause attribution in the export.** Put the `/explain` chains (portfolio to trade to collateral to security) into the Excel and PDF report, so the evidence travels without the UI.
- **Notifications.** Email or Teams/Slack when a scheduled run completes, fails, or crosses a threshold. Approver reminders.
- **Key normalisation options.** Case-insensitive keys, stripping leading zeros, trimming. Report keys that match only after normalisation.
- **Group or segment summaries** by any column (legal entity, exposure class, approach), not only by link columns.
- **Fixed-width file format** and gzip/zip input (common on mainframe-fed risk platforms).

### Nice-to-have (later)
- Fuzzy or rule-based matching when keys differ between systems (for example the trade id was re-issued); suggested matches with a confidence score.
- Automatic profiling that suggests key columns, numeric types and tolerances from the first upload.
- Natural-language summary of a run ("RWA up 3.5%, 80% explained by the P003 risk-weight methodology change and two collateral eligibility changes").
- Distributed multi-node diff, or an execution mode on Spark or Databricks, for feeds of 100M+ rows (the architect's design should keep this open).
- Plug-in for Basel-specific checks: RWA = EAD × RW reasonableness, capital = 8% × RWA, and recomputing a dependant to detect stale rows (generalising the COL0021 stale-haircut detection).
- Multi-tenant SaaS mode, and BYOK encryption.
- Excel add-in, or a Power BI or Tableau connector, for results.

---

## 4. Acceptance tests for a simulated end user (demo data)

Run with the demo (`POST /api/demo`, or **Run demo** in the UI). Feeds: portfolio (8), trades (420/417), collateral (60), securities (40). The expected values below come from the generator's planted changes and were checked against the current backend where they are already supported. Items marked (after Mx) need that must-have first.

| # | Step | Expected result |
|---|---|---|
| 1 | Run the demo and open the run summary | Status DONE. Trades: 420 vs 417 rows, 6 only in baseline, 3 only in test run, 30 matched with diffs. Collateral: 9 rows with diffs. Securities: 2 rows with diffs. Portfolio: all 8 portfolios show diffs. |
| 2 | Open portfolio P003 and ask why RWA changed | RWA 10,650,415.91 → 11,683,468.49 (Δ +1,033,052.58, +9.70%). The largest driver is the trade risk-weight change (13 trades, about +846.6k RWA). Further drivers trace through collateral to security SEC0005, whose price fell by 8%. |
| 3 | From P003, drill into trades, then trade TRD0000136, then its collateral, then its security | The chain shows TRD0000136 (collateral_value, ead, rwa changed), then COL0010 (market and adjusted value −8%), then SEC0005 (price 101.6274 → 93.4972). Each step can be opened. |
| 4 | Find what caused the RWA change in the portfolio holding trades on COL0007 or COL0013 | The root cause shown is "collateral COL0007/COL0013 eligible Y → N", with the trades and portfolio RWA Δ attributed to it. |
| 5 | Open collateral impact (`/impact?feed=collateral`) | COL0021 shows the haircut changed 8 → 15 while the trades referencing it are flagged as **not changed or stale** (planted defect 7). COL0010 shows 12 referencing trades, 9 of them changed. |
| 6 | Open securities impact | SEC0031 shows a price change with **no** referencing rows changed or impacted (planted change 6, no impact). |
| 7 | Open P005 and P007 | P005 lists trades only in the baseline (dropped). P007 lists 3 new trades (TRD9000000–TRD9000002) only in the test run. trade_count Δ matches. |
| 8 | Look for TRD0000060 | It is shown as having moved from P002 to P004 and is counted in both portfolios' drill-downs. |
| 9 | Look at the `mtm` column on trades | The floating-point noise (±0.001/0.002) produces **no** mismatches under the configured tolerance. |
| 10 | Edit the rules: set the trades `rwa` tolerance to 0 and re-run | It re-runs without uploading again. More rwa mismatches appear. Tolerance back to 1 restores the original counts. |
| 11 | Export to Excel from P003's trade drill-down | The workbook contains only P003's trades, with A, B, Δ and Δ%, and the numbers match the screen. (After M4: a cover sheet with user, config and file checksums.) |
| 12 | Check the portfolio summary totals | (After M8) `avg_risk_weight_pct` shows no summed total, or an EAD-weighted one. `rwa` totals 127,636,994.76 → 132,075,696.28. |
| 13 | Upload a semicolon CSV with `1,5` (decimal comma) vs `1.5` | (After M1) With decimal separator `,` set, they match. With the default `.` separator, the cell is reported as a parse error. It is never matched to `15`. |
| 14 | Upload a baseline with a duplicate key in unique-key mode | (After M2) The key shows DUPLICATE, the data-quality verdict is WARNINGS, and the dropped row is listed. Switching on "Key is not unique" consolidates it and compares row_count. |
| 15 | Upload a Windows-1252 file containing `Café` | (After M2) The user picks the encoding (or it is detected) and the file loads. Without the right encoding, the error names the line. |
| 16 | Mark the P003 risk-weight bucket as Expected with comment "Release R-2026.12 RW methodology", submit, approve as a second user | (After M5) The unexplained RWA Δ for P003 drops by about 846.6k. The submitter cannot approve. The audit log shows both actions. |
| 17 | Re-run the same template with the next day's files | (After M5/M6) The P003 risk-weight diffs are tagged Expected automatically by the saved explanation rule. The CLI exit code is 1 only because of the remaining unexplained diffs. |
| 18 | Restart the server and reopen the run | (After architect's persistence) Every view, drill-down and explanation still works. Comments and sign-offs are intact. |
| 19 | Open the app without logging in; log in as Viewer | (After M7) Unauthenticated access is refused. A Viewer can view results but cannot run, comment or approve. |

---

### Sources consulted for the market comparison
- [Waters Rankings 2024: Best reconciliation management provider — Duco](https://www.waterstechnology.com/awards-rankings/7951916/waters-rankings-2024-best-reconciliation-management-provider-duco)
- [Duco Reconciliation Maturity Model, Part 1](https://eu-assets.contentstack.com/v3/assets/blt7dacf616844cf077/blt9d91e5502483b901/679b88bfb2dad1f25958bb7a/Duco-Reconciliation-Maturity-Model-Part-1.pdf)
- [Post-trade reconciliation that closes faster and stays audit ready (fitgap)](https://us.fitgap.com/stack-guides/post-trade-reconciliation-that-closes-faster-and-stays-audit-ready)

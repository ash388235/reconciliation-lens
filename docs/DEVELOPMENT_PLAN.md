# Reconciliation Lens: Requirements & Development Plan

Version 0.1.0 · Dec 2026

## 1. Purpose and how to use this document

Reconciliation Lens (formerly "Reconcile") is a self-hosted web app and CLI that compares a **baseline (A)** and a **test run (B)** of the same datasets, explains every difference down to its root cause, and records a review and sign-off as audit evidence. It was built for risk and Basel regression testing (portfolio RWA, EAD, PSE, capital, drilled to trades, collateral and securities) but works for any keyed tabular data.

This document is the complete specification of the reference implementation (version 0.1.0, Java 21, Spring Boot 4.1). An AI coding agent or a developer should be able to rebuild an equivalent application from it alone.

**Instructions for an AI coding agent**

1. Read sections 2 to 7 fully before writing code. Section 4 is the contract: names of JSON fields, endpoints, properties and enum values must match exactly, because the UI, CLI, tests and stored files depend on them.
2. Build in the phase order of section 8. Do not start a phase until the previous phase's acceptance criteria pass as automated tests.
3. Where this document says MUST, it is a requirement. Where it says "default", use that value. Where something is unspecified, choose the simplest option and write it down in `docs/DECISIONS.md`.
4. Never silently match, drop or guess data. Every value that cannot be parsed, every duplicate key, every malformed row and every row not kept in memory must be counted and shown.
5. Keep the diff engine free of any web framework dependency (plain Java package), so it can later run as a separate worker.
6. Keep the API additive: never rename or remove a response field once added; clients ignore unknown fields.
7. Deliver docs with the code: `README.md`, `docs/ARCHITECTURE.md`, `docs/API.md`, `docs/USER_GUIDE.md`, `docs/SIZING.md`.

**Scope at a glance**

| Area | In scope |
| --- | --- |
| Inputs | CSV, any delimited text (auto-detect), Excel .xlsx/.xls; local upload, server/NAS path, S3 |
| Compare | Key join, typed column rules, tolerances, rounding, number formats, nulls, dates, booleans, value maps, duplicate-key consolidation |
| Lineage | Several linked datasets, drill-down and drill-up, on-demand (lazy) diffs, root-cause attribution |
| Review | Annotations (row, cause, root cause, driver, dataset, warning, schema), sign-off with four-eyes and lock |
| Reuse | Saved feed definitions, versioned templates with path placeholders, explanation rules carried to later runs |
| Evidence | Append-only audit trail, input SHA-256 fingerprints, Excel export with cover sheet |
| Ops | Stateless pods with S3 results, plain Unix host with systemd or shell script, Docker, headless CLI for CI with exit codes |
| Security | none / HTTP Basic (BCrypt) / OIDC JWT, four roles |

Out of scope for v1: Parquet input, a database for job metadata, multi-node distributed diff (designed for, see section 6.6), in-app OIDC login flow (use an auth proxy).

## 2. Glossary and use cases

### 2.1 Glossary

| Term | Meaning |
| --- | --- |
| A / B | Baseline / test run side of a comparison |
| Feed (dataset) | One dataset compared A vs B, for example portfolio, trades, collateral, securities |
| Key | Columns that join A and B. Raw key = trimmed key values joined by U+001F; display key = joined by `\|` |
| Link | Lineage between feeds: rows of X relate to rows of Y where `X.fromColumns = Y.toColumns` |
| Containment link | One-to-many link from an aggregate to its details (portfolio to trades) |
| Lookup link | Link whose `toColumns` are the full key of Y (trade to collateral, collateral to security): reference data |
| Dependent columns | Columns of the referencing row computed from the referenced row (a trade's `collateral_value`) |
| Derived (calculated) columns | Columns calculated from a row's inputs and references (`rwa`, `ead`); never the row's own change |
| Job (reconciliation, run) | One `ReconSetup` executed: status, log, one `DiffResult` per feed, review log |
| Partition | Hash bucket of rows by key: the unit of parallel (and later distributed) work |
| Result store | Where finished jobs are saved and reloaded: local dir, NAS mount or `s3://bucket/prefix` |
| On-demand feed | Feed not diffed up front; diffed only for rows someone drills into |
| Driver / cause | A bucket of changed rows sharing the same explanation (reference root change, own change, moved, added, removed, duplicate) |
| Annotation | Review mark: EXPECTED, EXPLAINED, DEFECT, OPEN with comment and ticket |
| Unexplained | Rows with issues whose effective review is not EXPECTED or EXPLAINED |
| Template | Named, versioned setup plus explanation rules, run again on new files |
| Rule | Saved review applied automatically to later template runs when the difference is the same |

### 2.2 Actors

| Actor | Role | Goals |
| --- | --- | --- |
| Viewer | VIEWER | Read runs, drill down, export |
| Analyst / tester | ANALYST | Upload, configure, run, drill, annotate |
| Approver | APPROVER | Sign off or reject runs, save reviews as rules |
| Administrator | ADMIN | Saved feeds, templates, rules, delete runs, metrics |
| CI pipeline | via CLI | Run a template headless, gate a release on the verdict |
| Operator | n/a | Deploy on Kubernetes or Unix, monitor health, size hosts |

### 2.3 Use cases

Each use case lists the main flow and the result the user must see. IDs are referenced by the plan in section 8.

| ID | Use case | Main flow and expected result |
| --- | --- | --- |
| UC-01 | Compare two files of one dataset | Upload A and B (or pick server / S3 paths), choose key, run. See counts A/B, matched, equal, changed, only in A, only in B, per-column mismatches and totals |
| UC-02 | Mixed formats | A is CSV with `;` and decimal comma, B is Excel. Typed numbers compare cleanly when the decimal separator is set |
| UC-03 | Column rules | Per column: Text, Numeric, Date, DateTime, Boolean, Ignore; tolerances, rounding, case, trim, value maps, per-side date formats |
| UC-04 | Numeric tolerance | Absolute and/or % tolerance with ANY/ALL; % of baseline or of max(abs A, abs B); round N decimals (HALF\_UP, HALF\_EVEN, DOWN); ignore decimals |
| UC-05 | Non-unique keys | Tick *Key is not unique*: rows per key consolidated (text to set, numeric SUM/AVG/MIN/MAX/SET/FIRST), `row_count` compared |
| UC-06 | Duplicate keys in unique mode | Key flagged DUPLICATE with source line numbers, counted as an issue, data quality WARNINGS |
| UC-07 | Data quality | Verdict CLEAN / WARNINGS / ERRORS; encoding used, malformed rows, blank keys, unparseable values with samples and line numbers |
| UC-08 | Schema change | A compared column missing in B is an ERRORS finding and an unexplained issue; new B columns are warnings (or errors with `newColumns: ERROR`) |
| UC-09 | Multi-level drill-down | Portfolio to trades to collateral to securities via links; drill up from a trade to its portfolio; breadcrumbs keep the path |
| UC-10 | Root-cause attribution | Portfolio RWA change split into ranked causes: reference change (with path), own change, mixed, linked, moved, added, removed; shares of gross change |
| UC-11 | Impact and stale data | For a changed reference row, list who uses it; warn STALE when its users were not recalculated, CHECK when only upstream changed |
| UC-12 | On-demand chained diff | Mark big trades / reference feeds on demand; drilling into P003 diffs only P003's trades, then only the collateral and securities they use |
| UC-13 | Full source row | Show every original column of A and B for one key, including ignored columns |
| UC-14 | Review | Mark a row, many rows, a cause, a root cause, a dataset, a stale warning or a schema change as Expected / Explained / Defect / Open with comment and ticket; history kept |
| UC-15 | Explained via children | A portfolio with no own review is explained when all its changed trades are explained and their changes add up |
| UC-16 | Sign-off | Approver approves (locks) or rejects (comment required); four-eyes blocks the runner; dialog names unexplained rows and amounts |
| UC-17 | Saved feeds | Save a feed definition by name and reuse it in the wizard |
| UC-18 | Templates | Save a run as a versioned template with path patterns (`{date:yyyyMMdd}`, `{param}`); run it on tonight's files |
| UC-19 | Explanation rules | Save a review as a rule; later runs auto-annotate rows whose difference is unchanged (or within an allowed drift); changed differences become OPEN |
| UC-20 | Edit rules and re-run | Reopen the wizard with the same files and settings, change tolerances, run again without re-uploading |
| UC-21 | Excel export | Export the current view as an evidence workbook: cover sheet with run, files, SHA-256, sign-off; Differences, Causes, Schema Changes sheets |
| UC-22 | Audit trail | List and download (CSV) every run, review, sign-off, rule, template, feed and export event |
| UC-23 | CI gating | `--cli --template=NAME --param=date=...` writes `summary.json` and Excel; exit 0 / 1 / 2 by verdict and thresholds |
| UC-24 | Large feeds | 10M rows per side in about 2 minutes on 4 vCPU; 1M x 1000 columns in about 5 minutes; memory bounded |
| UC-25 | Rows not kept | When the heap budget caps kept detail rows, counts stay exact, rows not kept count as unexplained, CLI FAIL\_TRUNCATED unless allowed |
| UC-26 | Restart and recovery | After a restart any node reopens any job from the store; QUEUED jobs re-queued; RUNNING jobs marked interrupted with Run again |
| UC-27 | Cancel and re-run | Cancel a queued or running job (own job, or ADMIN any); re-run any finished job as a new job |
| UC-28 | Security | Login with Basic or OIDC; buttons hidden by role; 401/403 JSON; cross-site writes refused |
| UC-29 | Demo | *Run demo* runs the Basel demo with planted changes for training and acceptance tests |
| UC-30 | Deploy anywhere | Run as Kubernetes pods, a systemd service, a shell script, Docker / Compose, or a Windows `run.cmd` |

## 3. Functional requirements

Requirements are numbered FR-x.y. Each MUST be covered by at least one automated test (section 8.3).

### 3.1 Inputs and reading (FR-1)

- FR-1.1 Read CSV and any delimited text: `,` `|` TAB `;`, any custom string, or `auto` (sniff from the header line; aliases `tab`, `pipe`). Quoted fields per RFC 4180 (Apache Commons CSV).
- FR-1.2 Read Excel .xlsx and .xls (Apache POI); user picks the sheet (default first). Typed numeric cells are formatted using the column's decimal separator so they compare with CSV text.
- FR-1.3 Encoding: `auto` (default) = UTF-8 or UTF-16 byte-order mark, else UTF-8 if every byte is valid UTF-8, else windows-1252. Any Java charset name accepted, plus aliases `UTF-8 BOM`, `latin-1`, `cp1252`. A decode error names the file and line.
- FR-1.4 Stream text files; never load a whole text file into memory. Excel is loaded by POI (cap about 1M rows; documented).
- FR-1.5 Rows with a field count different from the header are padded or truncated, still compared, and recorded as bad rows (side, line, fields, expected).
- FR-1.6 Source references: an upload id (UUID), a server path under `recon.input-root` (`/nas/x.csv` or `file:/nas/x.csv`; comma-separated allowed roots; symlinks resolved with `toRealPath` and must stay under a root), or `s3://bucket/key`.
- FR-1.7 S3 objects are spooled once to `<work-dir>/spool/s3/...` and reused while size and ETag match.
- FR-1.8 Uploads are streamed to `<work-dir>/uploads/<uuid>_<name>` with no size limit and SHA-256 computed while writing. Upload returns a preview: `uploadId, fileName, bytes, excel, delimiter, sheets[], headers[], rows[][] (first rows), looksNumeric{column: bool}`.
- FR-1.9 Record for each input a fingerprint: ref, location, fileName, bytes, modified (epoch ms and ISO), sha256 (if `recon.audit.checksums=true`).

### 3.2 Feed definition and column rules (FR-2)

- FR-2.1 A feed has: name, delimiter, sheet, encoding, key columns (one or more), allowDuplicateKeys, default type and tolerance, trim, caseInsensitive, ignoreColumns, per-column rules, and feed-wide numeric settings that columns may override (data model in 4.1).
- FR-2.2 Column types: TEXT (trim and case options), NUMERIC, DATE (tolerance in days), DATETIME (tolerance in seconds; zone offsets normalised to UTC), BOOLEAN (tokens default Y/YES/TRUE/T/1 and N/NO/FALSE/F/0, case-insensitive, configurable), IGNORE.
- FR-2.3 Numeric parsing: decimal separator `.` or `,`; thousands separator `,` `.` space `'` or none; default thousands = the other of `,`/`.`; thousands groups MUST have exactly 3 digits (so `1,5` is never read as 15); `(12.5)` = -12.5 (switchable); trailing `%` ignored (switchable).
- FR-2.4 Nulls: blank and null tokens (default `NULL`, `N/A`, `NaN`, case-insensitive, configurable) equal each other. Null vs 0 is a mismatch unless `nullAsZero`.
- FR-2.5 A value that does not parse under its column type MUST equal only an identical raw text (trimmed). It is counted per column and side, with up to 1000 samples (side, column, key, line, value).
- FR-2.6 Numeric equality: if `ignoreDecimals`, truncate both to integers; else if `round` set, round both to N decimals with the rounding mode. Then diff = abs(A-B). Equal if diff = 0. withinAbs = diff <= tolerance. If no % tolerance: equal = withinAbs. Else base = abs(A) (BASELINE) or max(abs A, abs B) (MAX); withinPct = base != 0 and diff\*100/base <= tolerancePct. If mode ALL and abs tolerance > 0: equal = withinAbs AND withinPct; else withinAbs OR withinPct.
- FR-2.7 Dates: input formats per column and per side (java.time patterns tried in order; default ISO `yyyy-MM-dd`, `yyyyMMdd`, `yyyy/MM/dd`, `dd-MMM-yyyy`); equal when abs difference <= tolerance days (or seconds for DATETIME).
- FR-2.8 Value maps applied before comparing: side map (A or B) first, then common map (for example `AA-` to `AA`); case-insensitive when the column is.
- FR-2.9 Rollup (totals): SUM or NONE. Default SUM for numeric, NONE when the name ends with `pct`, `percent`, `ratio` or `rate`, or when the aggregate is AVG/MIN/MAX.
- FR-2.10 Saved feeds: CRUD by name at `/api/feeds` (ADMIN for writes); examples `basel_portfolio` and `basel_trades` created on first start.
- FR-2.11 Wizard first guesses (shown in a *Guessed from the files* box): ignore technical columns (load\_ts, run\_id...); pick a business key (`<name>_id`, trade/deal id, or identifier pairs) over technical row ids, warn if not unique in the sample; detect decimal comma; detect date formats; price/rate/ratio columns get rollup NONE.

### 3.3 Diff engine (FR-3)

- FR-3.1 Pipeline: (1) stream A and B once and hash-partition rows by raw key into P binary files per side, P = ceil((bytes A + bytes B) / partition-target), 1..4096; partition = floorMod(rawKey.hashCode(), P) (Java String.hashCode, stable across JVMs); (2) diff partitions in parallel, one partition per thread, A loaded into a map and B streamed against it; (3) merge partial results.
- FR-3.2 Threads: `recon.engine.threads` or auto = min(cores, maxHeap / 2 / (partition bytes x 12)), at least 1.
- FR-3.3 Layout: compare columns = A headers that are not key, not IGNORE, and present in B. Columns only in A, only in B and ignored are listed. Key or link columns missing raise a clear error naming the columns found.
- FR-3.4 Unique-key mode: only the first row of a key per side is compared; the key is flagged duplicate with up to 20 source line numbers per key (10,000 duplicate keys listed). A duplicated key whose compared rows are equal has status DUPLICATE and still counts as an issue.
- FR-3.5 Non-unique mode (Consolidator): per key, text columns become the canonical set `{v1; v2}` of distinct values (sorted; a single value stays plain); numeric columns use the aggregate (AUTO = SUM for numeric, SET otherwise; AVG uses DECIMAL64); a numeric column with an unparseable value becomes the set of its values; a synthetic `row_count` column is appended and compared exactly (rollup NONE).
- FR-3.6 Results are exact for: rowsA, rowsB, matchedKeys, matchedEqual, matchedWithDiffs, onlyInA, onlyInB, cellDiffs, duplicate key counts, blank keys, bad rows, per-column mismatches, parse errors, totals (BigDecimal, unparseable values excluded) and group stats.
- FR-3.7 Detail rows (changed, only A, only B) are kept up to `max-detail-rows` per category (default 1,000,000) and a heap budget = `detail-memory-fraction` x max heap (default 0.25), estimated from bytes per row. Equal rows kept up to `max-equal-rows` (200,000). Truncation flags are set per category.
- FR-3.8 Groupings: for every link touching the feed, per-group counts (rowsA, rowsB, matched, withDiffs, onlyA, onlyB) and totals; every detail row stores its group values on both sides. A row whose group differs between A and B (moved) is counted in both groups.
- FR-3.9 Filtered diff (on demand): a list of filters (columns, values). If every filter is on the key columns, one pass; otherwise pass 1 collects keys of matching rows on either side, pass 2 diffs exactly those keys (so moved rows are kept). An empty filter returns headers and layout only.
- FR-3.10 Partition sink: after a partition is diffed, its raw files can be handed to a sink (to keep as the source-row index) instead of deleted.
- FR-3.11 Status per feed: MATCH (no issues and no schema change), DIFF, or ON\_DEMAND.

### 3.4 Schema and data quality (FR-4)

- FR-4.1 Data-quality verdict per feed: ERRORS for malformed rows, unparseable values, or a compared A column missing from B; WARNINGS for duplicate keys (unique mode), blank keys, or new B columns; else CLEAN. `rowVerdict` is the same without the schema part.
- FR-4.2 Schema status: MISSING\_COLUMNS, NEW\_COLUMNS or OK. A missing column counts as one unexplained issue until reviewed with a SCHEMA annotation; never MATCH. New columns are warnings unless the feed sets `newColumns: ERROR`.
- FR-4.3 Totals show how many values were excluded as unparseable.

### 3.5 Lineage, drill-down and attribution (FR-5)

- FR-5.1 A setup has feeds and links (`id` default `<from>__<to>`, ids sanitised to `[A-Za-z0-9_-]`). The first feed is the top level.
- FR-5.2 Scopes on views: `link`, `dir` (down/up, inferred when only one end is the feed), `group` (repeatable), a second link filter (`link2`, `dir2`, `group2`) intersected, and explicit `keys`.
- FR-5.3 Each row returns `links[]` for drill-down and drill-up with counts (rowsA, rowsB, issues), or `diffed: false` with null counts for an on-demand feed not yet diffed for it.
- FR-5.4 Attribution per changed row (kind): REFERENCE\_CHANGE (only dependent or derived columns moved and a changed referenced row reached it), OWN\_CHANGE (own input columns moved, no reference reached it; id `OWN:<cols>`), MIXED (both; shown in full, not split), LINKED\_CHANGE (aggregate row explained by its linked detail rows; id `LINKED:<feed>`), MOVED (`MOVED:<from>><to>`), ADDED, REMOVED, DUPLICATE. Reference driver id `REF:<root>+<root>` with roots `feed/displayKey` sorted.
- FR-5.5 A referenced row's change reaches a referencing row only if one of the link's dependent columns changed. Dependent columns null = inferred: columns changing in at least 80% of the rows whose referenced row changed (minus link and key columns), fallback same-named columns. Derived columns null = inferred: columns changing in at least 50% of reference-driven rows.
- FR-5.6 Drivers are ranked by abs(measure delta). Measure default: the first changed column among rwa, capital, ead, ... Share = abs(measureDelta) / sum of abs over drivers x 100 (share of gross change, 0 to 100, one decimal). A note appears when causes offset each other.
- FR-5.7 Reconciliation box: parentDelta, explainedDelta (sum of drivers), unexplained, explainedPct, reviewedDelta, unreviewedDelta, reviewedPct, childReviewedDelta; with rows not kept also notKeptRows and notKeptDelta.
- FR-5.8 Labels are human readable, for example `securities SEC0005: price 101.6274 → 93.4972 (via collateral COL0010)`, `Moved P002 → P004`, `Explained by linked basel_trades: collateral COL0013: eligible Y → N (1 row, rwa +2760215.39, 97.34%)`.
- FR-5.9 Impact and warnings: for each changed referenced row, `usedBy[]` per link with counts and samples. Warning STALE when the row changed its own values and no user changed a dependent column; CHECK when it only changed because of upstream reference data. Warning id `STALE:<linkId>`, reviewable with a WARNING annotation.
- FR-5.10 `unaffectedBy[]`: referenced rows that changed but did not reach this row.
- FR-5.11 On-demand feeds: coverage `{columns, values already diffed}` per feed; a request for uncovered values re-runs the filtered diff for the union, replaces the stored partial result and persists it; never double counts. Before diffing, a node merges coverage stored by other nodes. Attribution pre-fetches on-demand rows level by level (N hops cost at most N filtered diffs).
- FR-5.12 Source-row lookup: `source=memory` (if `recon.source-cache=memory`), else read ONE stored partition `src/<feed>/<side>-<partitionOf(key)>.bin.gz`, else stream the original dataset. Response says which and flags `sourceChanged` if the dataset fingerprint changed.

### 3.6 Review and sign-off (FR-6)

- FR-6.1 Annotation types: ROW (feed+key), CAUSE (feed+key of a root row), DRIVER (feed+driverId), FEED, WARNING (feed+key+warningId), SCHEMA (feed+column). Statuses EXPECTED, EXPLAINED, DEFECT, OPEN. Comment required except OPEN; optional ticket. `keys[]` annotates up to 10,000 rows at once.
- FR-6.2 Append-only: a new annotation supersedes the previous on the same target; history kept and shown with author and time.
- FR-6.3 Effective status of a row, first that applies: (1) latest ROW; (2) latest DRIVER of its whole-feed driver id; (3) CAUSE when every root cause has a CAUSE annotation, worst wins (DEFECT > OPEN > EXPLAINED > EXPECTED); a MIXED row needs both its roots and its own part (CAUSE on itself or DRIVER `OWN:<cols>`); (4) CHILDREN: no own review, all child rows with issues EXPECTED/EXPLAINED, all changed columns numeric, SUM measures equal the children's sum within max(column tolerance, 0.01); (5) latest FEED.
- FR-6.4 `unexplained` = rowsWithIssues minus rows effective EXPECTED/EXPLAINED, plus counted schema changes not accepted. Rows not kept count as unexplained unless a FEED annotation EXPECTED/EXPLAINED covers them. One definition used by UI, explain, Excel and CLI.
- FR-6.5 `unexplainedDeltas` per SUM column over unexplained rows, plus the not-kept delta (exact total change minus kept rows' change).
- FR-6.6 Sign-off: APPROVED or REJECTED (comment required to reject). APPROVED locks the job (annotations return 409) until an approver posts REJECTED. With four-eyes, any identity that ran the job gets 403. State PENDING until first decision.
- FR-6.7 Review logs: one JSON-lines file per node `<store>/<jobId>/review/<node>.jsonl`; other nodes' annotations visible within `recon.review.cache-seconds` (5).

### 3.7 Templates and rules (FR-7)

- FR-7.1 Template = named, versioned `ReconSetup` (every save a new version `v000001.json`), saved from a setup or from a job, with optional source patterns per feed. ADMIN only.
- FR-7.2 Placeholders in source references: `{date}` (param `date`, default today, `yyyy-MM-dd`), `{date:<java.time pattern>}`, any `{param}`. Missing value = 400. The job records template and version.
- FR-7.3 Rules: one per target. Saved from an annotation (`saveAsRule`, APPROVER/ADMIN) they store reviewed values of every covered row (status and column to \[A, B\], up to 10,000 rows), optional band {abs, pct} and expiry. Hand-made rules (ADMIN) need a band on a measure (`measure`, `minDelta`, `maxDelta`).
- FR-7.4 Applying rules when a template run finishes, before DONE, per row: a values rule matches when the row is in it with the same kind and changed columns, and for each changed column identical A and B, or numeric abs(new delta - reviewed delta) <= max(band.abs, band.pct% x abs(reviewed delta)). A hand rule matches when the measure change is within \[minDelta, maxDelta\]. Expired rules skipped; legacy rules without values or band never match. Match creates a ROW annotation by `rule:<ruleId>`; a targeted row that does not match becomes OPEN with *Rule matched but the difference changed: ...*. Precedence: match beats mismatch, then ROW/CAUSE/WARNING over DRIVER over FEED. SCHEMA rules accept the same missing column again.
- FR-7.5 Audit RULE\_APPLIED with applied rule ids, rowsApplied, rowsDifferenceChanged, expired.

### 3.8 Audit (FR-8)

- FR-8.1 Append-only events `<store>/_audit/events/<yyyy-MM-dd>/<node>.jsonl`, never rewritten by the API. Event: `at, type, user, jobId?, node, details{}`.
- FR-8.2 Types: JOB\_SUBMITTED, JOB\_FINISHED, JOB\_CANCELLED, JOB\_DELETED, ANNOTATION, SIGNOFF, RULE\_SAVED, RULE\_DELETED, RULE\_APPLIED, TEMPLATE\_SAVED, TEMPLATE\_DELETED, FEED\_SAVED, FEED\_DELETED, EXPORT (details in 4.4).
- FR-8.3 `GET /api/audit?jobId=&type=&limit=200&format=json|csv`, newest first, limit 1..10000; CSV columns `at,type,user,jobId,node,details`.

### 3.9 Exports (FR-9)

- FR-9.1 Excel (.xlsx, POI streaming) of any feed or scope. Numbers as numeric cells. Sheets: Summary (job id, run by, start/finish, app version, template, per-side file, location, size, modified, SHA-256, sign-off state and history, review counts, unexplained deltas, schema block), Columns (types, unparseable counts), Differences and Only-in-A/B (status, review, review via, comment, ticket, reviewed by/at, rule, root cause/driver, driver id), Causes (scope, linked dataset, driver id, kind, cause, rows, measure, measure delta, share of gross change %, review, unexplained rows, rows with issues; per changed parent row up to 500), Schema Changes, Duplicate Keys (side and source lines).
- FR-9.2 Every export is audited (EXPORT, feed and scope, caller).

### 3.10 Jobs and lifecycle (FR-10)

- FR-10.1 Job id: 8 characters (first 8 of a random UUID). Status QUEUED, RUNNING, DONE, FAILED, CANCELLED.
- FR-10.2 At most `recon.max-concurrent-jobs` (2) run per node; others wait QUEUED.
- FR-10.3 `job.json` written at start; heartbeat re-written every stale-seconds/4; a job whose heartbeat is older than `recon.job-stale-seconds` (120) is recorded FAILED *Interrupted (server restarted) — run again* when read.
- FR-10.4 At startup (not CLI): lock `<work-dir>/node.lock`; re-queue own QUEUED jobs whose inputs exist; record RUNNING ones FAILED interrupted; delete orphan scratch in `<work-dir>/tmp`.
- FR-10.5 Cancel (owner via runBy or runIdentities, or ADMIN): queued leaves the queue; running stops at its next step; CANCELLED with `cancelledBy`; 400 if finished or on another node.
- FR-10.6 Re-run: new job from a finished, failed or cancelled job's setup.
- FR-10.7 Delete (ADMIN): removes job and review log from the store; audit kept.
- FR-10.8 Retention: daily sweep deletes jobs finished more than `recon.result-retention-days` ago (0 = keep).
- FR-10.9 Loaded-job cache: LRU of `recon.job-cache-size` (default `recon.max-jobs` = 20) bounded by `recon.job-cache-memory-fraction` (0.5 of heap). Results and indexes load lazily per feed.

### 3.11 Web UI (FR-11)

Single-page app in plain JavaScript (no build step) served from `static/`: `index.html`, `app.js` (routing, overview, feed, row, impact pages), `setup.js` (wizard), `review.js` (dialogs, sign-off), `admin.js` (history, feeds, templates, audit), `style.css`. Hash routes:

| Route | Page |
| --- | --- |
| `#/history` | Reconciliations, newest first, who ran, template, sign-off state; delete (ADMIN) |
| `#/new`, `#/edit/{job}` | Wizard: datasets, links, review and run |
| `#/feeds` | Saved feed definitions |
| `#/templates`, `#/template/{name}` | Templates, versions, run form, rules |
| `#/audit?job=` | Audit trail with filters and CSV download |
| `#/job/{job}` | Overview: review bar, schema banner, lineage boxes, headline measures, what changed and why, stale-data checks, sign-off panel, run details with input fingerprints |
| `#/job/{job}/feed/{feed}?link=&dir=&g=` | Dataset page: counts cards, Columns table, data-quality panel, rows grid with tabs (All issues, changed, removed, added, unchanged, all matched, duplicate keys, by link) |
| `#/job/{job}/row/{feed}?k=` | Row page: changes, root-cause chain, share of parent change, used by, full source rows |
| `#/job/{job}/impact/{feed}` | Impact of a reference feed's changes |

- FR-11.1 Header: user button (security off: enter a name stored in the browser and sent as `X-User`), *Run demo*, *New reconciliation*.
- FR-11.2 Grid: paging (default 50, max 1000), sort by any numeric column, search, filter by column and review status, `A → B` with Δ and Δ%, removed values struck through, added in purple, key columns sticky, wide feeds show the 30 most-mismatched differing columns with a Columns picker.
- FR-11.3 Every review action (row, selected, all in view, cause, root cause, dataset, warning, schema) opens one dialog with status, comment, ticket, and for template runs *Also save as a rule* with band and expiry.
- FR-11.4 Buttons the user's roles cannot use are hidden or disabled with a tooltip naming the role. A yellow bar offers *Sign in* when the server needs a login.
- FR-11.5 Notices: rows not kept (yellow), schema change (red), possible stale data (red) and worth a check (blue), data quality warnings.

### 3.12 CLI (FR-12)

- FR-12.1 `java -jar app.jar --cli --template=NAME [--version=N] [--param=k=v ...] --out=DIR` or `--cli --setup=setup.json [--source=FEED=BASELINE,TESTRUN ...] --out=DIR`, plus `--thresholds=file.json`, `--user=NAME`, `--timeout-minutes=720`, any `--recon.*` property. No web server started.
- FR-12.2 Uses the same result store, so the run can be reviewed in the UI and template rules apply.
- FR-12.3 Writes `DIR/summary.json` and `DIR/<feed>.xlsx` per feed.
- FR-12.4 Verdict order: FAIL\_SCHEMA, FAIL\_DATA\_QUALITY, FAIL\_TRUNCATED, FAIL\_UNEXPLAINED, FAIL\_THRESHOLD (exit 1); MATCH, ALL\_DIFFERENCES\_EXPLAINED, WITHIN\_THRESHOLDS (exit 0); ERROR (exit 2).
- FR-12.5 Identity: `--user` plus OS user plus first of `CI_USER`, `GITHUB_ACTOR`, `BUILD_USER`, `GITLAB_USER_LOGIN`; runBy `alice (via CLI as builder, CI user octo)`; four-eyes treats all as runners.
- FR-12.6 `--hash-password=SECRET` prints a BCrypt hash and exits.

### 3.13 Security (FR-13)

- FR-13.1 `recon.security.mode`: `none` (default; every role; user from `X-User` or `anonymous`), `basic` (HTTP Basic then session cookie HttpOnly SameSite=Strict; users from properties or a users file `name:hash:ROLE1,ROLE2`; `$2a$` BCrypt, `{bcrypt}`, `{noop}` for tests), `oidc` (resource server; JWT validated by issuer discovery or JWK set URI, optional audience; roles from a claim with dotted path; role-map from IdP group to role; user from `preferred_username`, else `sub`).
- FR-13.2 Roles: VIEWER < ANALYST (VIEWER + upload, run, annotate) ; APPROVER (VIEWER + sign-off, rules from annotations); ADMIN (everything). Authorisation matrix in 4.3.
- FR-13.3 401/403 answered as JSON; the static UI and `/api/me`, `/actuator/health/**`, `/actuator/info` load without login.
- FR-13.4 When security is on, POST/DELETE with a foreign `Origin` header get 403 unless listed in `recon.security.allowed-origins`.
- FR-13.5 Stored file names and job ids validated (`[A-Za-z0-9_-]{1,64}`, no `..`).

## 4. Data models, configuration and API

### 4.1 Core data models (JSON field names are the contract)

**FeedConfig**

```json
{"name": "basel_trades", "delimiter": "auto", "sheet": null, "encoding": "auto",
 "keyColumns": ["trade_id"], "allowDuplicateKeys": false,
 "defaultType": "TEXT", "defaultTolerance": 0, "trim": true, "caseInsensitive": false,
 "ignoreColumns": ["load_ts"],
 "columns": {"rwa": {"type": "NUMERIC", "tolerance": 0.01}},
 "decimalSeparator": ".", "thousandsSeparator": null, "nullTokens": ["NULL", "N/A", "NaN"],
 "nullAsZero": false, "parenthesesNegative": true, "allowPercent": true,
 "toleranceMode": "ANY", "tolerancePctBase": "BASELINE", "roundingMode": "HALF_UP", "dateFormats": null}
```

**ColumnRule** (every field optional; nullable fields fall back to the feed setting of the same name)

```json
{"type": "TEXT|NUMERIC|DATE|DATETIME|BOOLEAN|IGNORE", "tolerance": 0, "tolerancePct": null,
 "ignoreDecimals": false, "round": null, "caseInsensitive": false, "trim": true,
 "aggregate": "AUTO|SUM|AVG|MIN|MAX|SET|FIRST",
 "decimalSeparator": null, "thousandsSeparator": null, "nullTokens": null, "nullAsZero": null,
 "parenthesesNegative": null, "allowPercent": null, "toleranceMode": null, "tolerancePctBase": null,
 "roundingMode": null, "rollup": "SUM|NONE|null",
 "dateFormats": null, "dateFormatsA": null, "dateFormatsB": null,
 "trueTokens": null, "falseTokens": null,
 "valueMap": {"AA-": "AA"}, "valueMapA": null, "valueMapB": null}
```

**ReconSetup** (body of `POST /api/jobs`; template content)

```json
{"name": "Basel nightly",
 "feeds": [
  {"id": "portfolio", "config": {}, "baseline": "<uploadId | /nas/path | s3://b/k>", "testrun": "...",
   "onDemand": false, "derivedColumns": null, "newColumns": "WARN|ERROR"},
  {"id": "trades", "config": {}, "baseline": "...", "testrun": "...", "onDemand": true}],
 "links": [
  {"id": "portfolio__trades", "from": "portfolio", "to": "trades",
   "fromColumns": ["portfolio_id"], "toColumns": ["portfolio_id"], "label": "trades in portfolio"},
  {"id": "trades__collateral", "from": "trades", "to": "collateral",
   "fromColumns": ["collateral_id"], "toColumns": ["collateral_id"], "dependentColumns": ["collateral_value"]}]}
```

The legacy two-level shape (`parent`, `child`, `linkColumns`, `parentBaseline`...) MUST still be accepted and normalised into feeds and links.

**DiffRequest** (engine input, serialisable for a future remote worker): `config, baseline (path), baselineName, testrun, testrunName, groupings {name: [columns]}, workDir, settings (EngineSettings), filters [{columns, values}] | null, partitionSink`.

**EngineSettings**: `partitionTargetBytes (32 MB), threads (0 auto), maxDetailRows (1,000,000), maxEqualRows (200,000), detailMemoryFraction (0.25), detailMemoryBytes (0 = use fraction)`.

**DiffResult** (engine output; counts exact, detail lists capped)

| Group | Fields |
| --- | --- |
| Identity | feedName, baselineFile, testrunFile, keyColumns, groupingNames, groupingColumns |
| Layout | compareColumns, columnRules (text), columnTypes, numeric\[\], rollupSum\[\], headersA, headersB, columnsOnlyInA, columnsOnlyInB, columnsIgnored, allowDuplicateKeys |
| Counts | rowsA, rowsB, duplicateKeysA/B, matchedKeys, matchedWithDiffs, matchedEqual, onlyInA, onlyInB, cellDiffs, matchedDuplicateKeys, blankKeysA/B, badRowsA/B |
| Per column | mismatchesPerColumn\[\], totalsA\[\], totalsB\[\] (BigDecimal or null), parseErrorsA\[\], parseErrorsB\[\] |
| Data quality | parseErrorSamples\[{side, column, key, line, value}\] (max 1000), badRows\[{side, line, fields, expected}\], encodingA/B, truncation flags |
| Detail | diffRows\[RowDiff\], equalRows\[RowDiff\], onlyARows\[SideRow\], onlyBRows\[SideRow\], duplicates\[{side, key, count, lines\[\]}\], diffRowsTruncated, equalRowsTruncated, onlyATruncated, onlyBTruncated, duplicatesTruncated, detailRowBytes, detailRowBudget, equalRowBudget |
| Groups | groups\[grouping\]{groupValue: GroupStats{rowsA, rowsB, matched, withDiffs, onlyA, onlyB, totals}} |
| Run | partitions, threads, elapsedMs |

RowDiff = `key[], groupA[], groupB[], valuesA[], valuesB[] (compare columns), diffIdx[] (indexes of differing columns), duplicate`. SideRow = `key[], group[], row[] (full row in that side's header order), duplicate`.

**Annotation event**: `id, kind "ANNOTATION", jobId, at, author, target {type, feed, key?, driver?}, status, comment, ticket?, ruleId?, template?`. **Sign-off event**: `id, kind "SIGNOFF", jobId, at, author, decision, comment`.

**TemplateRule**: `id, target, status (EXPECTED), comment, ticket, author, created, sourceJob, sourceAnnotation, rows {rawKey: {status, values {column: [A, B]}}}, band {abs, pct}, measure, minDelta, maxDelta, expires`.

**Audit event**: `at, type, user, jobId?, node, details{}`.

| Type | details |
| --- | --- |
| JOB\_SUBMITTED | name, appVersion, template?, templateVersion?, setup |
| JOB\_FINISHED | status, error?, started, finished, feeds{id: {status, baseline, testrun}} (SourceInfo with sha256) |
| JOB\_CANCELLED / JOB\_DELETED | name, runBy, cancelledBy |
| ANNOTATION | annotationId, target, status, comment, ticket?, ruleId? |
| SIGNOFF | decision, comment, runBy, unexplained, rowsNotKept?, notKeptUnexplained? |
| RULE\_SAVED / RULE\_DELETED | template, rule |
| RULE\_APPLIED | template, applied\[\], rowsApplied, rowsDifferenceChanged, expired |
| TEMPLATE\_SAVED / TEMPLATE\_DELETED | template, version(s), comment, fromJob, setup |
| FEED\_SAVED / FEED\_DELETED | feed |
| EXPORT | feed, scope |

### 4.2 Storage layout and file formats

```text
<recon.work-dir>/                 local to each node (scratch, never shared)
  node.lock                       exclusive lock: one process per work dir
  uploads/<uuid>_<name>           uploaded inputs (put on NAS for several nodes)
  spool/s3/...                    S3 downloads, reused while size+ETag match
  tmp/parts-*/a-<p>.bin, .lines   partition scratch, deleted after the run / at startup
  feeds/<name>.json               saved feed definitions

<recon.result-store>/             local dir, NAS mount, or s3://bucket/prefix
  <jobId>/job.json                setup, status, message, error, log, created, started, finished, heartbeat,
                                  node, runBy, runIdentities, appVersion, template(+version), per-feed status,
                                  resolved sources + fingerprints, partitions per feed, on-demand coverage
  <jobId>/results/<feed>.diff.gz  DiffResult (codec below)
  <jobId>/src/<feed>/a-<p>.bin.gz source-row index (raw partitions); absent if recon.source-index=none
  <jobId>/review/<node>.jsonl     annotations and sign-offs, append-only, one file per node
  _templates/t/<name>/v000001.json  template versions; rules.json
  _audit/events/<yyyy-MM-dd>/<node>.jsonl
```

- Write order makes a job atomic: results and source partitions first, `job.json` with status DONE last. Local writes go to a temp file then atomic rename; S3 objects become visible on successful close. Reserved areas start with `_`.
- Partition file: per row `[int nFields]([int len][UTF-8 bytes])*` (DataOutputStream, big-endian); companion `.lines` file with one long (source line) per row in the same order.
- DiffResult codec: gzip (BEST\_SPEED) of a DataOutputStream; header int magic `0x52454344` ("RECD") and int version (current 3; readers MUST read versions 1 to 3). Fields written in the order of the table above; strings as UTF with a null marker, lists as int count + items. Unknown magic or a newer version is a clear error.
- ResultStore interface: `location(), create(jobId, name) (commit on close), open, exists, jobIds(), deleteJob, list(jobId, prefix), append (default: read + rewrite; one file per node), delete`.

### 4.3 REST API

All under `/api`, JSON. Errors are `{"error": "message"}` with 400 (bad request/state), 401, 403 (role, four-eyes, cross-site), 404 (unknown job/feed/row/template), 409 (approved and locked), 500 (storage). Repeatable parameters are given several times (`group=P003&group=P005`). Raw keys are URL-encoded (`%1F`).

| Method | Path | Role | Purpose |
| --- | --- | --- | --- |
| GET | `/api/me` | none | `{user, roles[], authenticated, securityMode, fourEyes, appVersion}` |
| POST | `/api/uploads` | ANALYST | multipart `file`, `delimiter?`, `sheet?` returns Preview |
| POST | `/api/uploads/server-file` | ANALYST | `{path, delimiter?, sheet?}` (input-root path or s3://) returns Preview |
| GET | `/api/uploads/{id}/preview` | VIEWER | re-preview with another delimiter or sheet |
| GET, POST, DELETE | `/api/feeds`, `/api/feeds/{name}` | VIEWER / ADMIN | saved feed definitions |
| POST | `/api/jobs` | ANALYST | start a ReconSetup; returns short job |
| POST | `/api/demo` | ANALYST | run the bundled Basel demo |
| GET | `/api/jobs?withSignoff=` | VIEWER | jobs newest first (cap `recon.job-list-limit`) |
| GET | `/api/jobs/{id}` | VIEWER | full job: sources with sha256, summaries with review, review totals, setup, log |
| DELETE | `/api/jobs/{id}` | ADMIN | delete job (audited) |
| POST | `/api/jobs/{id}/cancel` | ANALYST (own) / ADMIN | cancel queued or running |
| POST | `/api/jobs/{id}/rerun` | ANALYST | same setup as a new job |
| GET, POST | `/api/jobs/{id}/summary` | VIEWER | feed or scope summary with `review` |
| GET, POST | `/api/jobs/{id}/rows` | VIEWER | grid rows: `tab=compare\|issues\|onlyA\|onlyB\|dups\|groups`, filter, column, search, sort, page, size, review |
| GET | `/api/jobs/{id}/row?feed=&key=` | VIEWER | one row with headers and `changes[]` |
| GET | `/api/jobs/{id}/source?feed=&key=&side=A\|B` | VIEWER | original source row(s) |
| GET, POST | `/api/jobs/{id}/explain` | VIEWER | root-cause drivers for a row, rows, scope or whole feed |
| GET | `/api/jobs/{id}/impact?feed=&limit=` | VIEWER | changed reference rows and their users |
| GET | `/api/jobs/{id}/export?feed=&scope...` | VIEWER | Excel workbook (audited) |
| GET, POST | `/api/jobs/{id}/annotations` | VIEWER / ANALYST | list (feed, key, type, current) / create |
| POST | `/api/jobs/{id}/annotations/{aid}/rule` | APPROVER | save an annotation as a template rule |
| GET | `/api/jobs/{id}/review` | VIEWER | unexplained per feed, schema, defects, not-kept, sign-off |
| GET, POST | `/api/jobs/{id}/signoff` | VIEWER / APPROVER | state and history / decide |
| GET, POST | `/api/templates` | VIEWER / ADMIN | list / save (`setup` or `fromJob`, optional `sources` patterns) |
| GET, DELETE | `/api/templates/{name}?version=` | VIEWER / ADMIN | one version / delete |
| GET | `/api/templates/{name}/versions` | VIEWER | versions newest first |
| POST | `/api/templates/{name}/run` | ANALYST | `{version?, sources?, params?, name?}` |
| GET, POST, DELETE | `/api/templates/{name}/rules[/{ruleId}]` | VIEWER / ADMIN | explanation rules |
| GET | `/api/audit?jobId=&type=&limit=&format=` | VIEWER | audit trail JSON or CSV |
| GET | `/actuator/health[/liveness\|/readiness]`, `/actuator/info` | none | probes, version |
| GET | `/actuator/metrics`, `/actuator/prometheus` | ADMIN | metrics |

**Key response shapes**

- Summary: `feed, baselineFile, testrunFile, keyColumns, allowDuplicateKeys, columnsOnlyInA, columnsOnlyInB, columnsIgnored, status, rowsA, rowsB, rowCountDiff, matchedKeys, matchedEqual, matchedWithDiffs, onlyInA, onlyInB, cellDiffs, duplicateEqualRows, rowsWithIssues, columns[{column, rule, numeric, type, rollup, mismatches, matchPct, totalA, totalB, totalDiff, totalDiffPct, parseErrorsA, parseErrorsB}]`; whole feed adds `duplicateKeysA/B, matchedDuplicateKeys, partitions, threads, elapsedMs, truncated, dataQuality{verdict, rowVerdict, schema, columnsMissingInTestRun, columnsNewInTestRun, counts, parseErrorSamples, badRows}`; scoped adds `groups, groupsTotal`; on-demand adds `onDemand, diffedValues, diffedCount, partial`.
- `review`: `EXPECTED, EXPLAINED, DEFECT, OPEN, UNREVIEWED, rowsWithIssues, explained, unexplained, unexplainedDeltas{col: "B-A"}, truncated, rowsKept, rowsNotKept, notKeptUnexplained, notKeptCoveredBy, notKeptDeltas, feedAnnotation, schema[{column, change, severity, counted, explained, annotation}], schemaIssues, schemaUnexplained`.
- Rows: `total, page, size, keyColumns, columns[{name, numeric, rule}], headersA, headersB, rows[{key, rawKey, status (MATCH|DIFF|ONLY_A|ONLY_B|DUPLICATE), duplicate, cells[{a, b, m, d, p}] | row+side, links[], annotation}], truncated`. `tab=groups`: `rows[{group, display, rowsA, rowsB, matched, withDiffs, onlyA, onlyB, issues}]`, sort `name|issues|rows`.
- Effective annotation: `status, via (ROW|DRIVER|CAUSE|CHILDREN|FEED|WARNING|SCHEMA), id, comment, ticket, author, at, ruleId`.
- Explain driver: `kind, driverId, label, count, deltas, measureDelta, sharePct, ownColumns, from, to, rootCauses, rootChanges, ownInputColumns, splitNote, samples (25), scope{feed, keys (1000), total, truncated}, chains, annotation, review`. Per link: `link, feed, feedName, label, keyColumns, measure, measures, scope, totals, drivers, grossDelta, shareBasis "GROSS", rowsWithIssues, reconciliation`.
- Annotation POST body: `{type, feed, key, driver, keys[], status, comment, ticket, saveAsRule, template, band{abs, pct}, expires}`; returns `{jobId, annotations[], review}`.
- Sign-off GET: `{jobId, state (PENDING|APPROVED|REJECTED), current, history, runBy, fourEyes, canSignOff, reason, locked}`.

### 4.4 CLI thresholds and summary.json

```json
{"maxUnexplainedRows": {"*": 0, "trades": 5},
 "maxRowsWithIssues": {"portfolio": 10},
 "maxAbsTotalDelta": {"portfolio.rwa": 1000000},
 "maxAbsRowDelta": {"trades.rwa": 250000},
 "allowDataQuality": {"trades": "WARNINGS", "*": "NONE"},
 "allowSchemaChange": false, "allowNewColumns": true, "allowTruncated": false}
```

`summary.json`: `startedAt, finishedAt, user, runIdentities, appVersion, jobId, name, template, templateVersion, status, runBy, rowsWithIssues, unexplained, rowsNotKept, notKeptUnexplained, thresholds, schemaChanges[], feeds[{id, name, onDemand, partial, status, summary, review}], reasons[], failures[], verdict, exitCode, error?`.

### 4.5 Configuration properties

Every property can be set in `application.properties`, `config/application.properties` next to the app, as `--recon.x=y`, or as an environment variable (`RECON_RESULT_STORE`, `RECON_SECURITY_MODE`...).

| Property | Default | Meaning |
| --- | --- | --- |
| `server.port` | 8080 | HTTP port |
| `recon.work-dir` | `./recon-data` | uploads, scratch, saved feeds |
| `recon.input-root` | (off) | comma-separated roots for server/NAS paths |
| `recon.engine.partition-target-mb` | 32 | input bytes per partition |
| `recon.engine.threads` | 0 | diff threads (0 auto) |
| `recon.engine.max-detail-rows` | 1000000 | kept detail rows per category |
| `recon.engine.max-equal-rows` | 200000 | kept equal rows |
| `recon.engine.detail-memory-fraction` | 0.25 | heap share for kept rows per feed |
| `recon.max-jobs` | 20 | default job cache size |
| `recon.job-cache-size` | 0 (= max-jobs) | loaded jobs (LRU) |
| `recon.job-cache-memory-fraction` | 0.5 | heap share for loaded jobs |
| `recon.max-concurrent-jobs` | 2 | running jobs per node |
| `recon.node-id` | host + work dir hash | stable node id |
| `recon.job-stale-seconds` | 120 | heartbeat staleness |
| `recon.job-list-limit` | 500 | jobs listed |
| `recon.result-store` | `<work-dir>/results` | dir or `s3://bucket/prefix` |
| `recon.result-retention-days` | 0 | delete older jobs (0 keep) |
| `recon.source-index` | `partitions` | or `none` |
| `recon.source-cache` | `none` | or `memory` |
| `recon.s3.region` / `endpoint` / `path-style` | SDK default / AWS / false | S3 and MinIO |
| `recon.audit.checksums` | true | SHA-256 of inputs |
| `recon.signoff.four-eyes` | false | runner cannot sign off |
| `recon.review.cache-seconds` | 5 | cross-node annotation visibility |
| `recon.security.mode` | `none` | `none`, `basic`, `oidc` |
| `recon.security.users-file`, `users[i].name/password/roles` |  | basic users |
| `recon.security.oidc.issuer-uri`, `jwk-set-uri`, `audience`, `roles-claim` (roles), `user-claim` (preferred\_username), `role-map.*` |  | oidc |
| `recon.security.allowed-origins` |  | extra origins for writes |
| `spring.servlet.multipart.max-file-size` / `max-request-size` | -1 | unlimited uploads, streamed to disk |
| `management.endpoints.web.exposure.include` | health,info,metrics,prometheus | actuator |
| `management.endpoint.health.probes.enabled` | true | liveness and readiness |

Metrics: `recon_jobs_submitted_total`, `recon_jobs_finished_total{status}`, `recon_job_duration_seconds{status}`, `recon_jobs_running`, `recon_jobs_loaded`. Health components: diskSpace (work dir), resultStore (location, entries, listMs), ping, liveness, readiness.

## 5. Non-functional requirements

### 5.1 Scale and performance (NFR-1)

Targets are on a 4 vCPU / 16 GB container (`-XX:MaxRAMPercentage=75`, 12 GB heap). The reference implementation measured these; a rebuild MUST land within 25% of them.

| ID | Scenario | Input per side | Target |
| --- | --- | --- | --- |
| NFR-1.1 | Engine, 10M x 18 columns, pipe-delimited | 1.6 GB | 110 s; works with 2 GB heap (115 s) |
| NFR-1.2 | Full app, same feed from server paths, incl. save + source index | 1.6 GB | 92 s; results 862 MB |
| NFR-1.3 | UI on that job |  | summary 0.16 s, grid page 0.05 s, sort by biggest change 0.17 s, source lookup 0.02 s, reopen after restart 1.8 s |
| NFR-1.4 | 4 linked feeds, 1M trades, 143k collateral, 40k securities | 313 MB trades | 17 to 23 s end to end, peak RSS about 2.4 GB |
| NFR-1.5 | Same, trades/collateral/securities on demand |  | job 0.1 s; first drill into one portfolio (25k trades) 7.2 s; repeat 0.07 s |
| NFR-1.6 | Wide portfolio 1M x 100 columns | 0.97 GB | 48 s end to end |
| NFR-1.7 | Wide trades 1M x 1000 columns | 9.7 GB | 5.2 min, peak scratch +24 GB, about 22k differing rows kept at 12 GB heap |
| NFR-1.8 | 2M vs 1.998M x 13 columns | 190 MB | 14 s |
| NFR-1.9 | Codec | 300k detail rows x 12 cols | write and read about 1 s each |

- NFR-1.10 Memory MUST NOT grow with file size: peak heap for diffing is about threads x 12 x partition size. Memory grows only with detail rows kept (budgeted) and loaded jobs (budgeted).
- NFR-1.11 Time is CPU-bound and linear in bytes: about 22.7k rows/s per vCPU per side for narrow rows, 1.1k rows/s for 1000-column rows.
- NFR-1.12 Disk: scratch about 1.25 x (A + B) during a run; results plus source index 0.25 to 0.5 x input.
- NFR-1.13 Feeds up to about 10M rows MUST run on one standard pod; feeds beyond one node's disk are handled by the planned scale-out (6.6), never by a bigger heap.

**Sizing table (per job, about 18 columns)**

| Rows per side | Input per side | vCPU / memory | Scratch disk | Time |
| --- | --- | --- | --- | --- |
| up to 1M | 160 MB | 2 / 4 GB | 5 GB | about 20 s |
| 10M | 1.6 GB | 4 / 8 GB | 10 GB | about 1.5 min (measured) |
| 50M | 8 GB | 8 / 16 GB | 30 GB | 4 to 5 min |
| 100M | 16 GB | 16 / 32 GB | 60 GB | 5 to 8 min |
| 500M | 80 GB | 16 / 64 GB | 200 GB | 30 to 45 min |

Standard infrastructure baseline: pod 4 vCPU / 16 GB, 32 GB on need. 32 GB does not make a job faster; it keeps more differing rows in memory (about 45k 1000-column rows) and more jobs loaded. Wide 10M x 1000 feeds need about 250 GB scratch (attached volume).

### 5.2 Correctness (NFR-2)

- NFR-2.1 Diff results MUST be identical regardless of partition count and thread count (tested with 1 vs many partitions).
- NFR-2.2 On-demand diffs MUST give the same drill-down rows and root causes as a full diff.
- NFR-2.3 Counts and totals MUST be exact even when detail rows are capped.
- NFR-2.4 BigDecimal arithmetic for every numeric compare, total and delta; never binary floating point.
- NFR-2.5 Nothing silently dropped: unparseable, duplicate, malformed, blank-key, missing-column and not-kept rows are always counted and surfaced.

### 5.3 Availability and statelessness (NFR-3)

- NFR-3.1 Nodes keep no state that cannot be rebuilt from the result store and sources; the job cache is only an optimisation. Any node can serve any finished job.
- NFR-3.2 Minimum 2 replicas behind a load balancer in production; sticky sessions optional.
- NFR-3.3 No job stays RUNNING or QUEUED forever after a crash (heartbeat + startup recovery).
- NFR-3.4 Several nodes can share one result store (NAS or S3): per-node review and audit files, merged on read.

### 5.4 Security (NFR-4)

- NFR-4.1 Security off by default for local use; Basic or OIDC for shared deployments. Roles enforced on the server, never only in the UI.
- NFR-4.2 Passwords stored only as BCrypt hashes. S3 credentials only from the default AWS chain (env, profile, instance or pod role), never in config files.
- NFR-4.3 Server paths confined to `recon.input-root` after resolving symlinks. Stored names validated.
- NFR-4.4 CSRF protection by Origin check on writes; session cookie HttpOnly and SameSite=Strict.
- NFR-4.5 `management.endpoint.health.show-details=when-authorized` recommended when security is on.
- NFR-4.6 Container runs as non-root user uid 10001.

### 5.5 Auditability (NFR-5)

- NFR-5.1 Every run records who (all identities), app version, full setup, and SHA-256, size and modified time of every input.
- NFR-5.2 Audit and review logs are append-only; deletion of a job is itself audited.
- NFR-5.3 A run is reproducible: re-run from the stored setup gives the same result for the same inputs.

### 5.6 Operability (NFR-6)

- NFR-6.1 Health: liveness, readiness, disk space, result store; Prometheus metrics.
- NFR-6.2 One artefact (fat jar) runs as web server or CLI; configuration only by properties or environment variables.
- NFR-6.3 `-XX:+ExitOnOutOfMemoryError` so the orchestrator restarts a broken JVM.
- NFR-6.4 Startup under 30 s; readiness only after the result store is reachable.

### 5.7 Portability and licensing (NFR-7)

- NFR-7.1 Runs on Linux, macOS and Windows with Java 21; in Docker; on any Kubernetes; on AWS, other clouds or in-house Unix servers. S3-compatible stores (MinIO) supported via endpoint and path-style.
- NFR-7.2 Open-source ready: Apache-2.0 licence; all dependencies Apache-2.0 compatible; LICENSE, CONTRIBUTING.md, SECURITY.md included.

### 5.8 Usability (NFR-8)

- NFR-8.1 Plain language in the UI: Baseline / Test run, Expected / Explained / Defect / Open, *still unexplained*.
- NFR-8.2 The overview answers in one screen: what changed, why, and how much is still unexplained.
- NFR-8.3 Wide feeds (1000 columns) usable: sticky keys, most-mismatched columns first, column picker.
- NFR-8.4 No front-end build toolchain; UI works in current Chrome, Edge and Firefox.

## 6. Architecture

One Spring Boot application holds the UI, REST API, job service and diff engine; the engine is a framework-free package behind a `DiffRunner` seam, and all durable state lives in a pluggable result store, so the same jar runs as a laptop tool, a Unix service or stateless Kubernetes pods.

_Diagram (in the shared doc): Browser UI and CLI call one jar (REST API, JobService, DiffRunner to DiffEngine, ReconGraph/Review/Templates/Audit), which reads input datasets (upload, NAS, S3) and saves everything to the result store (local dir, NAS or S3)._

The result store holds jobs, results, source-row index, reviews, templates and audit; a pod or host can be replaced at any time and another one reopens every job from it.

### 6.1 Technology stack

| Layer | Choice |
| --- | --- |
| Language / runtime | Java 21 (records, switch expressions, virtual threads not required) |
| Framework | Spring Boot 4.1.x: webmvc, security, oauth2-resource-server, actuator, micrometer-prometheus |
| Parsing | Apache Commons CSV 1.14, Apache POI 5.5 (poi-ooxml) |
| Object store | AWS SDK for Java v2 `s3` with `url-connection-client` (exclude netty, apache clients) |
| JSON | Jackson (from Boot) |
| Build | Maven 3.9, spring-boot-maven-plugin with `build-info` (version in /actuator/info) |
| UI | Plain ES2020 JavaScript, HTML, CSS in `src/main/resources/static`; no npm build |
| Tests | JUnit 5, Spring Boot test, MockMvc; Playwright (Node) for UI end-to-end; moto or MinIO for S3 |

### 6.2 Package layout

```text
com.recon
  ReconApplication            main; --cli switches to CliRunner, --hash-password prints a hash
  engine/                     NO Spring imports
    FeedConfig, ColumnRule, ColumnSpec, CellComparer, BigDecimalUtil
    DatasetReaders, RowReader             CSV/delimited/Excel streaming, encoding detection
    PartitionFiles                        binary partition writer/reader + .lines
    Consolidator                          duplicate-key folding
    DiffRequest, EngineSettings, DiffEngine (partition, diff, Merger), DiffResult, DiffResultCodec
  service/
    DiffRunner, LocalDiffRunner           seam to the engine (RemoteDiffRunner later)
    JobService, ReconJob, JobRepository   queue, lifecycle, heartbeat, recovery, persistence
    ReconSetup, SourceResolver, UploadStore, Checksums, FeedStore
    ResultIndex, ResultViews              lazy indexes by key and group; summary/rows views
    ReconGraph                            links, drill, on-demand coverage, explain/impact/usedBy
    SourceLookup                          source-row lookup (memory / index / dataset)
    ExcelExporter, DemoData, AppVersion
  store/   ResultStore, LocalDirResultStore, S3ResultStore, S3Access, StoreConfig, NodeIdentity
  review/  ReviewService, ReviewEvent, ReviewSnapshot, RuleValues, ReviewLockedException
  template/ Template, TemplateRule, TemplateService, TemplateStore
  audit/   AuditLog, JobAuditListener
  security/ SecurityConfig, SecurityProperties, Roles, CurrentUser, ForbiddenException
  web/     ApiController, TemplateController, AuditController, JobJson, ErrorHandler
  ops/     ResultStoreHealth
  cli/     Cli, CliRunner
```

### 6.3 Run flow

```text
POST /api/jobs (ReconSetup) -> normalise -> JOB_SUBMITTED audit -> job.json (QUEUED) -> queue
worker slot free -> RUNNING, heartbeat
  for each feed (onDemand feeds: headers only)
    SourceResolver: upload id | input-root path | s3:// (spool) -> path + fingerprint (+sha256)
    DiffRunner.run(DiffRequest{config, paths, groupings from links, settings, sink})
      partition A and B by hash(rawKey) -> diff partitions in parallel -> merge -> DiffResult
      sink: gzip each raw partition to <store>/<job>/src/<feed>/<side>-<p>.bin.gz
    write results/<feed>.diff.gz
  template run: apply rules -> ROW annotations + RULE_APPLIED
  job.json status=DONE (last write) -> JOB_FINISHED audit
```

### 6.4 Read and review flow

```text
GET /api/jobs/{id}/... -> JobService.get: LRU cache | JobRepository.load(job.json) (results lazy)
  ReconJob.result(feed) -> load diff.gz on first use; ResultIndex built lazily
  ReconGraph: scopes by link/group/keys; on-demand coverage check -> filtered diff if needed
  ReviewService: merge review/<node>.jsonl of all nodes (cache review.cache-seconds)
    -> effective status per row (ROW > DRIVER > CAUSE > CHILDREN > FEED) -> review counts
  Views: summary / rows / row / explain / impact / export
```

### 6.5 Attribution algorithm (ReconGraph.explain)

1. Collect the rows in scope of the parent feed (row, keys, link scope or whole feed).
2. For each outgoing link, find linked rows (containment: children by group value; lookup: referenced row by key). On-demand feeds are pre-fetched level by level for exactly the needed values.
3. For each changed child row, walk lookup links depth-first to find changed referenced rows whose change reached it (a dependent column of that link changed). The deepest changed reference rows on the path are root causes; record the via path.
4. Classify each changed row: REFERENCE\_CHANGE, OWN\_CHANGE (changed columns minus dependent and derived columns), MIXED, MOVED (group differs A vs B), ADDED, REMOVED, DUPLICATE.
5. Bucket rows by driver id; sum deltas per numeric column; rank by abs(measure delta); share of gross change.
6. Reconcile: parent delta vs sum of driver deltas; add review figures from ReviewService.
7. Aggregate parent rows with no own input change become LINKED\_CHANGE, labelled with their top 5 linked drivers.

Dependent and derived columns are inferred once per job when not declared (80% and 50% rules, FR-5.5) and cached.

### 6.6 Scale-out design (seams exist; next step)

- Coordinator (any API node) splits inputs into byte ranges (CSV split on newline after offset). Map workers hash rows and write P partition files per side to `s3://store/<job>/<feed>/parts/m<task>-{a,b}-<p>.bin.gz`.
- Barrier on a task manifest in the store. Reduce workers diff partition p and write `partials/p<p>.diff.gz` (DiffResultCodec).
- Coordinator merges partials (the existing Merger) into `results/<feed>.diff.gz`, writes job.json DONE.
- Retries are idempotent (temp name then rename/overwrite). Implement as `RemoteDiffRunner` plus a worker app containing only `engine` (Kubernetes Jobs, AWS Batch), or map onto Spark (`repartition(key)` + `mapPartitions`).
- Iteration 1 decision: a single pod processes all hash chunks; a helper pod can be added once chunks are on shared storage.

### 6.7 Failure handling

| Concern | Behaviour |
| --- | --- |
| Node restart | Jobs reload from the store; QUEUED re-queued; RUNNING marked interrupted |
| Node dies mid-job | Heartbeat stale after 120 s, job FAILED *interrupted*, Run again |
| Store write fails | Job FAILED with the error; no DONE meta, partial files invisible |
| Source changed after run | Lookup returns `sourceChanged: true` |
| Corrupt or newer result file | Codec magic/version check, 500 with message |
| Two nodes drill same job | Coverage merged before diffing; union stored; nothing double counted |
| Memory pressure | Detail-row budget, job cache budget, bounded partitions |

## 7. Deployment: Kubernetes pods and Unix/Linux hosts

The same fat jar (`reconciliation-lens-<version>.jar`) MUST run unchanged in every mode below; only properties differ. Port 8080, settings by `--recon.x=y`, `config/application.properties`, or environment variables.

| Mode | Result store | Inputs | Scale | Use when |
| --- | --- | --- | --- | --- |
| Kubernetes pods | S3 / MinIO (or RWX NAS volume) | S3, NAS mount, upload | 2+ stateless replicas | Shared service, cloud or in-house cluster |
| Unix host, systemd | Local disk or NAS mount | NAS paths under input-root, upload | 1 or more hosts sharing NAS | In-house servers with large RAM/disk |
| Unix host, shell script | Local disk | Local paths, upload | 1 host | Quick start, batch boxes |
| Docker / Compose | Docker volume or MinIO | `./input` mount | 1 host | Trial, dev, small teams |
| CLI (any of the above) | Same store as the server | Paths or S3 | per run | CI pipelines, cron |
| Windows desktop | Local folder | `data` folder | 1 user | Analyst laptop (`run.cmd`) |

### 7.1 Container image

Multi-stage `Dockerfile`; a `Dockerfile.prebuilt` copies an already built jar (for corporate proxies).

```dockerfile
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B -DskipTests package && cp target/reconciliation-lens-*.jar /app.jar

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --home /data recon && mkdir -p /data && chown recon /data
COPY --from=build /app.jar /opt/recon/app.jar
USER recon
WORKDIR /data
ENV RECON_WORK_DIR=/data \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
VOLUME ["/data"]
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s \
  CMD wget -qO- http://localhost:8080/actuator/health/liveness >/dev/null 2>&1 || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /opt/recon/app.jar --recon.work-dir=$RECON_WORK_DIR \"$@\"", "--"]
```

`.dockerignore`: `target/*`, `!target/reconciliation-lens-*.jar`, `recon-data`, `python-prototype`, `.git`, `*.log`.

### 7.2 Kubernetes

Pods are stateless: results, reviews, templates and audit go to S3, the pod's `emptyDir` is only scratch. Each pod gets its own work dir (node lock). Size each pod for the largest job it runs (5.1); add replicas for concurrency (one pod per 2 concurrent large jobs).

```yaml
apiVersion: v1
kind: ConfigMap
metadata: {name: recon-config}
data:
  RECON_RESULT_STORE: "s3://your-bucket/recon/results"
  RECON_S3_REGION: "eu-west-1"
  # RECON_S3_ENDPOINT: "http://minio.minio:9000"   # in-house S3 / MinIO
  # RECON_S3_PATH_STYLE: "true"
  RECON_INPUT_ROOT: "/nas"
  RECON_SECURITY_MODE: "oidc"
  RECON_SECURITY_OIDC_ISSUER_URI: "https://your-idp/realms/bank"
  RECON_SECURITY_OIDC_ROLES_CLAIM: "realm_access.roles"
  RECON_SIGNOFF_FOUR_EYES: "true"
  RECON_MAX_CONCURRENT_JOBS: "2"
  MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "when-authorized"
  JAVA_OPTS: "-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
---
apiVersion: apps/v1
kind: Deployment
metadata: {name: recon}
spec:
  replicas: 2
  selector: {matchLabels: {app: recon}}
  template:
    metadata:
      labels: {app: recon}
      annotations: {prometheus.io/scrape: "true", prometheus.io/path: /actuator/prometheus, prometheus.io/port: "8080"}
    spec:
      serviceAccountName: recon        # bind to an IAM role (IRSA / workload identity) for S3
      securityContext: {runAsNonRoot: true, runAsUser: 10001, fsGroup: 10001}
      terminationGracePeriodSeconds: 60
      containers:
        - name: recon
          image: your-registry/reconciliation-lens:0.1.0
          ports: [{containerPort: 8080}]
          envFrom: [{configMapRef: {name: recon-config}}]
          resources:
            requests: {cpu: "4", memory: 16Gi, ephemeral-storage: 20Gi}
            limits: {memory: 16Gi}
          readinessProbe: {httpGet: {path: /actuator/health/readiness, port: 8080}, initialDelaySeconds: 20}
          livenessProbe: {httpGet: {path: /actuator/health/liveness, port: 8080}, initialDelaySeconds: 40}
          volumeMounts:
            - {name: work, mountPath: /data}
            - {name: nas, mountPath: /nas, readOnly: true}
      volumes:
        - name: work
          emptyDir: {sizeLimit: 200Gi}   # partition scratch; use a generic ephemeral volume for >200 GB
        - name: nas
          persistentVolumeClaim: {claimName: risk-feeds-nas}   # optional NFS/RWX volume with input files
---
apiVersion: v1
kind: Service
metadata: {name: recon}
spec:
  selector: {app: recon}
  ports: [{port: 80, targetPort: 8080}]
```

- Ingress: route `/` to the service; for OIDC put an auth proxy (for example oauth2-proxy) in front that forwards `Authorization: Bearer`. Set request body size and timeouts high for uploads (or use S3/NAS sources).
- Without S3: mount one ReadWriteMany NAS volume at `/results` and set `RECON_RESULT_STORE=/results`; keep `/data` per pod.
- Uploads stay on the pod that received them; in multi-pod setups prefer S3 or NAS sources, or mount `/data/uploads` from shared storage.
- Basic auth on Kubernetes: put the users file in a Secret, mount it, set `RECON_SECURITY_USERS_FILE`.
- Rolling updates are safe: an interrupted running job is marked *interrupted* and can be run again.
- CI on Kubernetes: a `Job` with the same image and args `--cli --template=NAME --param=date=... --out=/data/out`; exit code is the pod result.

### 7.3 Unix/Linux host with systemd

```bash
sudo useradd --system --home /var/lib/recon recon
sudo mkdir -p /opt/recon/bin /opt/recon/config /var/lib/recon
sudo cp target/reconciliation-lens-0.1.0.jar /opt/recon/
sudo cp bin/recon.sh /opt/recon/bin/ && sudo chmod +x /opt/recon/bin/recon.sh
sudo chown -R recon /var/lib/recon
sudo cp deploy/systemd/recon.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now recon
journalctl -u recon -f
```

```ini
[Unit]
Description=Reconcile - baseline vs test run diff service
After=network-online.target

[Service]
User=recon
Environment=RECON_HOME=/opt/recon
Environment=JAVA_OPTS=-Xmx48g -XX:+ExitOnOutOfMemoryError
ExecStart=/opt/recon/bin/recon.sh --recon.work-dir=/var/lib/recon --recon.result-store=/shared/nas/recon-results
Restart=on-failure
LimitNOFILE=65536

[Install]
WantedBy=multi-user.target
```

Several hosts can share `/shared/nas/recon-results`; each keeps its own work dir. Put a load balancer (nginx, HAProxy) in front for HA. Size `-Xmx` to about 75% of RAM; scratch disk about 1.25 x the largest A+B.

### 7.4 Shell script (any Unix, no container)

`bin/recon.sh`:

```sh
#!/usr/bin/env sh
# bin/recon.sh                         start the server (foreground)
# bin/recon.sh --cli --setup=x.json --out=out   headless run (exit 0/1/2)
RECON_HOME=${RECON_HOME:-$(cd "$(dirname "$0")/.." && pwd)}
JAR=${RECON_JAR:-$(ls "$RECON_HOME"/target/reconciliation-lens-*.jar "$RECON_HOME"/reconciliation-lens-*.jar 2>/dev/null | head -1)}
[ -z "$JAR" ] && { echo "reconciliation-lens jar not found; build with: mvn -DskipTests package" >&2; exit 2; }
JAVA_OPTS=${JAVA_OPTS:-"-Xmx8g -XX:+ExitOnOutOfMemoryError"}
cd "$RECON_HOME" || exit 2
exec java $JAVA_OPTS -jar "$JAR" --spring.config.additional-location=optional:file:"$RECON_HOME"/config/ "$@"
```

Background use: `nohup bin/recon.sh --server.port=9090 > recon.log 2>&1 &`. Cron example: `0 2 * * * /opt/recon/bin/recon.sh --cli --template="Basel RWA" --param=date=$(date +\%F) --out=/var/lib/recon/out`.

### 7.5 Docker and Docker Compose

```yaml
services:
  recon:
    build: .
    image: reconciliation-lens:latest
    ports: ["8080:8080"]
    environment:
      JAVA_OPTS: "-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
      RECON_INPUT_ROOT: /input
      # RECON_RESULT_STORE: s3://recon/results
      # RECON_S3_ENDPOINT: http://minio:9000
      # RECON_S3_PATH_STYLE: "true"
      # RECON_S3_REGION: us-east-1
      # AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY: minioadmin (local trial only)
    volumes: ["recon-data:/data", "./input:/input:ro"]
  minio:
    profiles: ["s3"]
    image: minio/minio:latest
    command: server /data --console-address ":9001"
    ports: ["9000:9000", "9001:9001"]
    environment: {MINIO_ROOT_USER: minioadmin, MINIO_ROOT_PASSWORD: minioadmin}
    volumes: ["minio-data:/data"]
volumes: {recon-data: {}, minio-data: {}}
```

`docker compose up --build`, or `docker compose --profile s3 up --build` for MinIO. Plain Docker: `docker run -p 8080:8080 -v recon-data:/data -v /nas/feeds:/input:ro -e RECON_INPUT_ROOT=/input reconciliation-lens`.

### 7.6 Windows desktop

`dist/run.cmd` next to the jar: `java -Xmx%HEAP% -jar reconciliation-lens.jar --server.port=8080 --recon.work-dir="%~dp0recon-data" --recon.input-root="%~dp0data" --recon.source-index=none` (HEAP default 8g).

### 7.7 Operations checklist

- Health: `/actuator/health/liveness`, `/readiness`; Prometheus scrape `/actuator/prometheus`.
- Backups: back up the result store (S3 versioning or NAS snapshots); work dirs need no backup.
- Retention: `recon.result-retention-days` or an S3 lifecycle rule on the prefix.
- Upgrades: rolling; codec and job.json readers stay backward compatible.
- Logs: stdout (container) or journald (systemd).

## 8. Phased development plan

Build in 10 phases; each phase ends with green automated tests for its acceptance criteria and a runnable jar. An agent MUST NOT move on with failing tests. Phases 1 to 3 give a useful single-dataset diff tool; 4 to 6 add lineage and review; 7 to 10 make it production-ready.

### 8.1 Phases

**Phase 0. Skeleton and build**

- Deliver: Maven project (section 6.1 dependencies), `ReconApplication`, package layout 6.2, `application.properties` with every key of 4.5, `/api/me`, `/actuator/health`, static `index.html`, `ErrorHandler` returning `{"error"}` JSON, Apache-2.0 LICENSE, README stub.
- Accept: `mvn package` builds one jar; `java -jar` serves the UI on 8080; `/actuator/info` shows the build version; `/api/me` returns `anonymous` with all four roles.

**Phase 1. Readers and column semantics (engine, no Spring)**

- Deliver: `RowReader`, `DatasetReaders` (delimiter sniffing, encodings FR-1.3, Excel), `FeedConfig`, `ColumnRule`, `ColumnSpec`, `CellComparer` (FR-2.2 to FR-2.9).
- Accept (unit tests): European decimals `1.234,50` = `1234.5` with decimal `,`; `1,5` is a parse error under default settings and never equals `15`; null tokens equal; blank vs 0 mismatch unless nullAsZero; ANY vs ALL tolerance; HALF\_UP vs HALF\_EVEN vs DOWN rounding; % tolerance base BASELINE vs MAX; dates in two formats with day tolerance; datetimes with seconds tolerance and offsets; booleans Y/true/1; value maps per side; Latin-1 and BOM files detected; a decode error names the line; ragged rows recorded with line numbers.

**Phase 2. Diff engine at scale**

- Deliver: `PartitionFiles`, `DiffEngine` partition/diff/merge, `Consolidator`, `DiffResult`, `EngineSettings`, detail budgets, groupings, filtered diff, partition sink, `DiffResultCodec` v3, `EngineBenchmark` main, `tools/WideGen.java`, `tools/generate_demo_data.py`.
- Accept: counts and rules on a small fixture; composite key with % tolerance; 1 partition and 50 partitions give identical results; duplicate keys consolidated with `row_count`; duplicate keys in unique mode flagged with lines; blank keys counted; European CSV vs Excel typed numbers match; codec round-trip keeps every field and reads version 1; 300k detail rows encode and decode in about 1 s; filtered diff on key = full diff for those keys; filtered diff on link column keeps moved rows; empty filter returns layout only; benchmark NFR-1.1 within 25%.

**Phase 3. Jobs, sources, persistence and basic UI**

- Deliver: `UploadStore` (streamed, SHA-256), `SourceResolver` (upload, input-root, S3 spool), `ResultStore` local + S3, `JobRepository`, `JobService` (queue, max concurrent, heartbeat, recovery, cancel, rerun, delete, retention, LRU cache), `ResultIndex`, `ResultViews`, REST endpoints for uploads, feeds, jobs, summary, rows, row, source, export (basic), wizard and dataset page.
- Accept: upload preview; server path outside input-root refused, symlink escaping refused; job runs and persists; after restart the job reopens lazily and views are identical; a second node with an empty disk opens the job from S3 (MinIO or moto); source-row lookup reads one partition; QUEUED jobs re-queued and RUNNING jobs marked interrupted after restart; orphan scratch removed; cancel queued and running jobs; job JSON records runBy, appVersion, sha256 of inputs; ResultStore contract test passes for local and S3.

**Phase 4. Data quality and schema**

- Deliver: verdicts FR-4, data-quality panel, schema banner, parse-error samples, excluded-value notes on totals.
- Accept: missing column gives ERRORS, MISSING\_COLUMNS and one unexplained issue, never MATCH; new column gives WARNINGS unless `newColumns: ERROR`; parse errors counted per column and side, totals exclude them and say so; Windows-1252 file shows encoding used.

**Phase 5. Lineage, drill-down, on demand, attribution**

- Deliver: links and scopes FR-5.1 to 5.3, `ReconGraph` (explain, impact, usedBy, dependent and derived inference, warnings), on-demand coverage and persistence, overview page (lineage boxes, headline measures, causes, reconciliation box), row page, impact page, demo endpoint.
- Accept: demo planted changes found and attributed (8.2 table) with declared and with inferred dependent columns; on-demand job gives identical drill-down and root causes to full job; two nodes drilling the same on-demand job share coverage; second link filter intersects; moved trade counted in both portfolios; shares add to 100% of gross change.

**Phase 6. Review and sign-off**

- Deliver: `ReviewService` (annotations, effective status FR-6.3, review counts, per-node logs), sign-off with four-eyes and lock, review dialogs and badges, review bar, sign-off panel.
- Accept: annotations persist and drive unexplained counts; cause review covers all rows a root reaches; MIXED row needs both parts; portfolio explained via its children; FEED review covers rows not kept; comment required except OPEN; four-eyes 403 for the runner; approved run returns 409 on new annotations until rejected; reject needs a comment.

**Phase 7. Templates, rules, audit, Excel evidence**

- Deliver: `TemplateStore`/`TemplateService` (versions, placeholders, runs), rules FR-7, `AuditLog` and audit API, full `ExcelExporter` (FR-9), history, templates and audit pages.
- Accept: template versions and runs record template+version; placeholders `{date:yyyyMMdd}` and `{env}` resolve, missing param 400; rule from a review explains only the identical difference, a changed difference becomes OPEN with reason; band and expiry honoured; hand rule without a band refused; schema change accepted by rule on the next run; Excel export contains cover data, review columns, Causes and Schema Changes sheets; every action appears in the audit trail and CSV.

**Phase 8. CLI and CI gating**

- Deliver: `CliRunner` FR-12, thresholds 4.4, `summary.json`, Excel per feed, identities, `--hash-password`.
- Accept: identical inputs exit 0 MATCH; unexplained differences exit 1 and write reports; duplicate keys fail unless allowed; thresholds allow or breach; missing column fails FAIL\_SCHEMA unless allowed; new column warns by default; truncated rows fail unless allowed; bad arguments or missing file exit 2; runBy names OS and CI user; local files outside input-root give a clear message.

**Phase 9. Security**

- Deliver: `SecurityConfig` for none/basic/oidc, roles matrix 4.3, Origin check, JSON 401/403, UI role-aware buttons and sign-in bar.
- Accept: unauthenticated API gets 401 JSON while the UI loads; each role can do exactly its matrix; cross-site POST refused; OIDC bearer required, roles from nested claim and role-map.

**Phase 10. Packaging, deployment, docs, hardening**

- Deliver: Dockerfile, Dockerfile.prebuilt, docker-compose with MinIO profile, `bin/recon.sh`, systemd unit, Kubernetes manifest, `dist/run.cmd`, Prometheus metrics, docs (README, ARCHITECTURE, API, USER\_GUIDE, SIZING), CONTRIBUTING, SECURITY, Playwright UI end-to-end suite, wide-feed UI (sticky keys, column picker), memory-aware job cache.
- Accept: `docker compose up` then *Run demo* works; `--profile s3` stores results in MinIO; systemd unit starts and restarts the app; two Kubernetes replicas with S3 serve the same job; rolling restart leaves no job RUNNING; NFR-1 targets met within 25%; e2e suite green; the 19 simulated-user acceptance steps (8.2) pass.

### 8.2 Demo data and acceptance values

Generator `tools/generate_demo_data.py OUT [--trades N] [--portfolios N] [--seed 7]` writes portfolio (portfolio\_id), trades (trade\_id, portfolio\_id, collateral\_id; pipe-delimited), collateral (collateral\_id, security\_id), securities (security\_id; TSV) for A and B with planted changes:

1. Collateral COL0007 and COL0013 become ineligible (Y to N): trades lose collateral, EAD and RWA up.
2. Security SEC0005 price drops 8%: collateral holding it is worth less, two hops to RWA.
3. Risk-weight methodology change for A / A- counterparties in P003 (own trade change).
4. Trades dropped from P005; new trades TRD9000000 to TRD9000002 in P007.
5. Trade TRD0000060 moved from P002 to P004.
6. Security SEC0031 price changes but nothing references it.
7. Collateral COL0021 haircut 8 to 15 but its trades were not recalculated (STALE).
8. Floating-point noise within tolerance everywhere (no mismatches).

| # | Check | Expected |
| --- | --- | --- |
| 1 | Demo summary | DONE; trades 420 vs 417, 6 only A, 3 only B, 30 changed; collateral 9 changed; securities 2 changed; all 8 portfolios DIFF |
| 2 | Review bar right after the run | 58 of 58 rows with differences still unexplained; top cause COL0013 |
| 3 | P003 RWA | 10,650,415.91 to 11,683,468.49 (+1,033,052.58, +9.70%); largest driver risk-weight own change, 13 trades, about +846.6k |
| 4 | Chain from P003 | TRD0000136 to COL0010 (market/adjusted value -8%) to SEC0005 price 101.6274 to 93.4972 |
| 5 | Mixed cause | Label `SEC0005: price 101.6274 → 93.4972 + own change (risk_weight_pct)`, with *not split* note; COL0021 not blamed for P003 |
| 6 | Collateral impact | COL0021 flagged STALE; COL0010 used by 12 trades, 9 changed |
| 7 | Securities impact | SEC0031 changed, no users affected |
| 8 | P005 / P007 | Removed trades in P005; 3 added in P007; trade\_count delta matches |
| 9 | mtm column | No mismatches |
| 10 | Edit rules: trades rwa tolerance 0, re-run | Re-runs without upload; more rwa mismatches; restoring restores counts |
| 11 | Portfolio totals | rwa 127,636,994.76 to 132,075,696.28; `avg_risk_weight_pct` has no total |
| 12 | Review three trades and their portfolio's children | Review bar 54 of 58; portfolio 7 of 8 unexplained (one via children) |
| 13 | Review P003 risk-weight bucket Expected, approve as a second user | P003 unexplained RWA drops by about 846.6k; runner cannot approve; audit shows both |
| 14 | Template re-run next day | Risk-weight rows auto-Expected by rule; CLI exit 1 only for remaining unexplained |
| 15 | Restart and reopen | All views, drill-downs, reviews and sign-offs intact |

### 8.3 Test catalogue

| Suite | Test cases (each a named test) |
| --- | --- |
| ColumnSemanticsTest | europeanDecimals, decimalCommaIsNeverReadAsThousandsByDefault, averagedColumnsHaveNoRollup, numberEdgeCases, columnOverridesFeedFormat, nullTokens, blankVersusZero, toleranceAnyVersusAll, roundingModes, parseErrorsAreCountedAndNeverSilentlyMatched, raggedRowsAreRecordedWithLineNumbers, duplicateKeysInUniqueModeAreFlagged, blankKeysAreCounted, latin1FileIsDetected, bomFilesAreDetected, datesInTwoFormatsWithDayTolerance, dateTimesWithSecondsTolerance, booleanVariants, valueMaps, consolidationUsesColumnSemantics, rollupNoneHasNoTotals, codecKeepsDataQualityAndReadsVersion1, oldFeedJsonStillLoads |
| DiffEngineTest | countsKeysAndRules, percentToleranceAndCompositeKey, manyPartitionsGiveSameAnswerAsOne, duplicateKeysAreConsolidated, europeanCsvVersusExcelTypedNumbers |
| DiffResultCodecTest | roundTripKeepsEverything, largeResultIsCompactAndFast, filteredDiffOnKeyColumnsMatchesFullDiffForThoseKeys, filteredDiffOnLinkColumnKeepsRowsThatMovedGroup, emptyFilterGivesLayoutOnly |
| ResultStoreTest | localDir, s3 (same contract) |
| PersistenceAndOnDemandTest | resultsSurviveRestartAndReloadLazily, sourceRowLookupReadsFullOriginalRows, onDemandFeedsGiveSameDrillDownAndRootCauses, twoServersDrillingTheSameJobShareOnDemandWork |
| AttributionTest | plantedChangesWithDeclaredDependentColumns, plantedChangesWithInferredDependentColumns |
| TruncationAndRecoveryTest | rowsNotKeptCountAsUnexplainedUntilTheWholeFeedIsReviewed, cliFailsTruncatedUnlessAllowed, cliIdentityNamesOsAndCiUser, cancelQueuedAndRunningJobs, restartRequeuesQueuedJobsAndFailsInterruptedRunningJobs, orphanScratchIsRemovedAtStartup |
| ReviewTemplateAuditTest | annotationsPersistAndDriveUnexplainedCounts, fourEyesSignOffAndLock, templateVersionsRunsAndRulesCarryToNextRun, saveAsTemplateWithPathPatterns, rulesOnlyExplainTheReviewedDifference, excelExportCarriesReviewAndSignoff, schemaChangeIsReviewableAndCarriedByRules, parentRowsAreExplainedByLinkedRows, placeholdersInTemplateSources |
| ApiGapsTest | runDemo, jobInfoRecordsWhoVersionAndChecksums, singleRowAndHeaders, keysAndIntersectedScopes, groupsSort, explainDriversAndReconciliation, annotateShowsOnRowsDriversAndAudit, meAndActuator |
| CliRunnerTest, CliSourcesTest | unexplainedDifferencesExit1AndWriteReports, identicalInputsExit0, duplicateKeysFailUnlessAllowed, thresholdsAllowOrBreach, missingColumnFailsSchemaUnlessAllowed, newColumnWarnsByDefault, errorsExit2, inputsUnderInputRootAreRecordedAsPaths, localFilesOutsideInputRootGiveAClearMessage |
| SecurityBasicTest, SecurityOidcTest | unauthenticatedGets401JsonButUiLoads, rolesAreEnforced, crossSiteWritesAreRefused, bearerTokenRequired, rolesFromNestedClaimAndRoleMap |
| UI e2e (Playwright, `src/test/e2e`) | demo overview and review bar, cause list, provenance with SHA-256, scoped drill and breadcrumbs, row page and full source rows, comment required, review counts update, history with author, sign-off dialog names unexplained amount, lock and reject, template versions, rule band and expiry, template run applies rules, X-User attribution, diff-on-drill button, wizard advanced settings, data-quality panel, newest-first history, Excel download, mixed cause label; security e2e for Basic login |

Fixtures: small CSVs per case (for example `dq_base.csv` / `dq_test.csv` with a duplicate key on lines 3 and 4, a parse error in `amount`, windows-1252 text; `eu_base.csv` / `eu_test.csv` with `;` and decimal comma).

### 8.4 Definition of done (whole application)

- [ ] Every FR in section 3 is implemented and covered by a named test.
- [ ] All suites in 8.3 pass; e2e passes against a running jar.
- [ ] Demo acceptance table 8.2 passes by hand and in e2e.
- [ ] NFR-1 benchmarks within 25% on 4 vCPU / 16 GB.
- [ ] Runs as Kubernetes pods with S3, as a systemd service, via `bin/recon.sh`, via Docker Compose, and as CLI.
- [ ] Docs delivered: README, ARCHITECTURE, API, USER\_GUIDE, SIZING, CONTRIBUTING, SECURITY.

### 8.5 Backlog after v1 (pilot follow-ups)

- Wizard for 1000-column feeds (bulk rules by pattern).
- DEFECT roll-up from child rows to parent rows.
- Keep a MIXED-row DEFECT when a template re-run applies rules.
- Keep largest-delta rows first when detail rows are capped.
- Column rename mapping (A column X = B column Y) instead of missing + new.
- Multi-pod helper: `RemoteDiffRunner` and worker pods over shared partitions (6.6).
- Stream S3 with ranged GETs (no spool); Parquet input; metadata DB for job search; upload reference counting for cleanup.

# Reconcile REST API

This is the contract between the server and the UI (and any script or CI job). All paths are under `/api` and
exchange JSON unless stated otherwise. Changes are **additive**: fields are never removed or renamed; new fields may
appear at any time, so clients must ignore fields they do not know.

Conventions

| Term | Meaning |
|---|---|
| `{id}` | reconciliation (job) id, 8 characters |
| feed | feed id from the setup, e.g. `portfolio`, `trades` (first feed is the default when `feed` is omitted) |
| raw key / `rawKey` | key column values joined by U+001F (`\u001F`). Single-column keys are just the value. URL-encode it (`%1F`). |
| display key | key values joined by `|` (for labels only) |
| A / B | baseline / test run |
| repeatable parameter | give it several times: `group=P003&group=P005` |

Errors: every error is JSON `{"error": "message"}` with status 400 (bad request / invalid state), 401 (not logged
in, security on), 403 (role missing, four-eyes, cross-site request), 404 (unknown job / feed / row / template),
409 (reconciliation approved and locked), 500 (storage failure).

---

## 1. Who am I

### GET /api/me
Always allowed (also without login), so the UI can decide what to show.

| Field | Type | |
|---|---|---|
| `user` | string | user name (security off: the `X-User` header, else `anonymous`) |
| `roles` | string[] | of `VIEWER`, `ANALYST`, `APPROVER`, `ADMIN` (implied roles included; security off: all four) |
| `authenticated` | bool | false when security is off or nobody is logged in |
| `securityMode` | string | `none` \| `basic` \| `oidc` |
| `fourEyes` | bool | `recon.signoff.four-eyes`: whoever ran a job cannot sign it off |
| `appVersion` | string | build version |

With security off, send `X-User: <name>` on requests so annotations, sign-offs and runs are attributed.

---

## 2. Files and feed definitions (unchanged)

| Method | Path | Body / params | Returns |
|---|---|---|---|
| POST | `/api/uploads` | multipart `file`, optional `delimiter`, `sheet` | Preview |
| POST | `/api/uploads/server-file` | `{path, delimiter?, sheet?}`: a path under `recon.input-root` (symlinks resolved, must stay under the root) or `s3://bucket/key` | Preview |
| GET | `/api/uploads/{uploadId}/preview` | `delimiter`, `sheet` | Preview |
| GET | `/api/feeds` | | FeedConfig[] |
| POST | `/api/feeds` | FeedConfig | FeedConfig (role ADMIN; audit `FEED_SAVED`) |
| DELETE | `/api/feeds/{name}` | | (role ADMIN; audit `FEED_DELETED`) |

Preview: `uploadId, fileName, bytes, excel, delimiter, sheets[], headers[], rows[][], looksNumeric{column: bool}`.

Uploads are hashed (SHA-256) while they are written; the hash is recorded with every job that uses them.

---

## 3. Reconciliations (jobs)

### POST /api/jobs
Body: `ReconSetup` (`name, feeds[{id, config, baseline, testrun, onDemand, derivedColumns?, newColumns?}], links[{id, from, to, fromColumns, toColumns, label, dependentColumns?}]`).

- `links[].dependentColumns` (lookup links only, i.e. `toColumns` = the key of `to`): columns of the `from` row
  computed from the referenced row (a trade's `collateral_value` for its collateral). A row is attributed to a changed
  referenced row only if one of them changed. Null = inferred per run: columns that change in at least 80% of the rows
  whose referenced row changed (minus the link and key columns); if none, same-named columns.
- `feeds[].derivedColumns`: columns calculated from the row's inputs and its references (`rwa`, `ead`); never
  counted as the row's own change. Null = inferred: columns that change in at least 50% of the reference-driven rows.
- `feeds[].newColumns`: `WARN` (default) or `ERROR`. Columns only in the test run (not ignored) are a schema warning
  by default (shown, data quality WARNINGS, not counted as an issue); `ERROR` counts each one as an unexplained schema
  issue. A compared column of the baseline that is missing from the test run is always a schema issue (see summary).
Sources: upload id, server path under `recon.input-root`, or `s3://bucket/key`. Role ANALYST. The caller is
recorded as `runBy`. Returns the job (short form, below). `template`/`templateVersion` in the body are ignored (use
template runs).

### POST /api/demo
Runs the Basel demo (portfolio -> trades -> collateral -> securities). Role ANALYST.

### GET /api/jobs?withSignoff=false
Jobs, **newest first** (by `created`). Short form of each job. `withSignoff=true` adds `signoff` (see below) to
every finished job (reads each job's review log; slower on S3).

### GET /api/jobs/{id}
Full form.

| Field | Short | Full | |
|---|---|---|---|
| `id, name, status, message, error` | x | x | status `QUEUED` \| `RUNNING` \| `DONE` \| `FAILED` \| `CANCELLED`. A job interrupted by a restart is `FAILED` with error *Interrupted (server restarted) — run again* (see below) |
| `created, started, finished` | x | x | ISO-8601 (null until known) |
| `runBy` | x | x | who started it; CLI runs: `alice (via CLI as builder, CI user octo)` |
| `runIdentities` | x | x | CLI runs: every identity behind the run (`--user`, OS user, CI user); the four-eyes check treats each as the runner |
| `cancelledBy` | x | x | who cancelled it (status `CANCELLED`) |
| `appVersion` | x | x | version that ran it |
| `template, templateVersion` | x | x | set for template runs, else null |
| `feeds[]` | x | x | `id, name, keyColumns, status` (`MATCH`/`DIFF`/`ON_DEMAND`; an on-demand feed whose diffed rows all match is `ON_DEMAND`, never `MATCH`), on-demand info (`onDemand, diffedValues, diffedCount`) |
| `feeds[].baseline`, `feeds[].testrun` | | x | SourceInfo: `ref, location, fileName, bytes, modified` (epoch ms), `modifiedAt` (ISO), `sha256` (hex, null if checksums are off) |
| `feeds[].summary` | | x (DONE) | feed summary (section 4) including `review` |
| `links[]` | x | x | links of the setup |
| `review` | | x (DONE) | `{rowsWithIssues, unexplained, rowsNotKept, notKeptUnexplained, signoff}` over all feeds |
| `signoff` | with `withSignoff=true` | | `{state, by, at, comment}` |
| `setup` | | x | the full setup used (every column rule), for reproducibility |
| `log` | | x | progress log lines |

### DELETE /api/jobs/{id}
Role ADMIN. Removes the job and its review log from the result store; audit event `JOB_DELETED` is kept.

### POST /api/jobs/{id}/cancel
Cancels a `QUEUED` or `RUNNING` job. Role ANALYST for jobs you started (any of `runBy` / `runIdentities`), ADMIN for any
job (403 otherwise). A queued job leaves the queue at once; a running one is interrupted and stops at its next step.
Both end as `CANCELLED` (`error`: *Cancelled by NAME*, `cancelledBy`), persisted, audit event `JOB_CANCELLED`. 400 if
the job already finished or runs on another server (cancel it there). Returns the job (short form).

### POST /api/jobs/{id}/rerun
Role ANALYST. Runs the setup of a finished, failed (e.g. interrupted) or cancelled job again as a **new** job; returns
it (short form). The UI offers it as **Run again** on a failed / cancelled run.

### Interrupted jobs (restart, task death)
Each server takes a lock on `<recon.work-dir>/node.lock` and a stable node id (`recon.node-id`, default host + work dir).
At startup (not in `--cli` mode) it looks at every stored job still `QUEUED` / `RUNNING` that this node owned, or whose
heartbeat is older than `recon.job-stale-seconds` (its server died): a `QUEUED` job (it never started) is **queued
again** if its inputs are still available; a `RUNNING` job (or a queued one whose inputs are gone) is recorded as
`FAILED` with *Interrupted (server restarted) — run again* (audit `JOB_FINISHED`). A job of another server whose
heartbeat goes stale later is recorded the same way when it is next read. Partition scratch left in
`<work-dir>/tmp` is deleted at startup (only by the process holding the lock). Jobs run at most
`recon.max-concurrent-jobs` (default 2) at a time per server; the rest wait as `QUEUED`.

---

## 4. Views of a finished job

### Scope parameters (shared by /summary, /rows, /explain, /export)
Without scope parameters a view covers the whole feed. All given scopes are **intersected**.

| Param | |
|---|---|
| `link`, `dir`, `group` (repeatable) | rows of `feed` reached through link `link` from the given group values. `dir=down`: `feed` is the link's `to` (e.g. trades of portfolio `P003`: `feed=trades&link=portfolio__trades&group=P003`); `dir=up`: `feed` is the link's `from` (trades that use collateral `COL0010`: `feed=trades&link=trades__collateral&dir=up&group=COL0010`). When only one end of the link is `feed`, `dir` is inferred. |
| `link2`, `dir2`, `group2` | a second link filter, intersected with the first |
| `keys` (repeatable) | explicit raw keys of `feed` |

Example: trades in portfolio P003 that use collateral COL0010:
`/api/jobs/{id}/rows?feed=trades&tab=issues&link=portfolio__trades&group=P003&link2=trades__collateral&group2=COL0010`

For long key lists use the POST variants of `/rows`, `/summary` and `/explain` with a JSON body holding the same
names: `{"feed": "trades", "tab": "issues", "keys": ["TRD1", "TRD2"], "link": ..., "group": [...], "page": 0, "size": 50}`.

### GET|POST /api/jobs/{id}/summary
Params: `feed`, scope parameters. Fields:

`feed, baselineFile, testrunFile, keyColumns, allowDuplicateKeys, columnsOnlyInA, columnsOnlyInB, columnsIgnored,
status, rowsA, rowsB, rowCountDiff, matchedKeys, matchedEqual, matchedWithDiffs, onlyInA, onlyInB, cellDiffs,
columns[]` (`column, rule, numeric, mismatches, matchPct`, numeric columns with totals: `totalA, totalB, totalDiff,
totalDiffPct`; engine fields such as `type`, `rollup`, `parseErrorsA/B` when present).
Every summary: `duplicateEqualRows` (duplicate keys whose compared rows are equal) and `rowsWithIssues` (changed +
removed + added + `duplicateEqualRows`: what the *All issues* tab lists).
Whole feed only: `duplicateKeysA, duplicateKeysB, matchedDuplicateKeys` (duplicated keys whose compared rows are
equal; they are issues too), `partitions, threads, elapsedMs, truncated` and `dataQuality`: `verdict` (`ERRORS` for
malformed rows, unparseable values **or a compared column missing from the test run**; `WARNINGS` for duplicate /
blank keys or new test-run columns; else `CLEAN`), `rowVerdict` (the same without the schema), `schema`
(`MISSING_COLUMNS`, `NEW_COLUMNS` or `OK`), `columnsMissingInTestRun[]`, `columnsNewInTestRun[]`, counts per side
and `parseErrorSamples[{side (A/B), column, key, line, value}]`, `badRows[{side, line, fields, expected}]` (up to 200
each, `parseErrorSamplesTruncated`, `badRowsTruncated`). Totals of a numeric column leave out unparseable values;
`columns[].parseErrorsA/B` say how many. An on-demand feed's whole-feed summary has `status` `ON_DEMAND` and
`partial: true` (it covers only the diffed keys).
Scoped only: `groups` (display values, first 200), `groupsTotal`.

**`review`** (new):

| Field | |
|---|---|
| `EXPECTED, EXPLAINED, DEFECT, OPEN, UNREVIEWED` | rows with issues by effective review status |
| `rowsWithIssues` | rows with a value difference, on one side only, or with a duplicate key: the **exact** engine count, including rows not kept as detail rows |
| `explained` | rows whose effective status is EXPECTED or EXPLAINED |
| `unexplained` | `rowsWithIssues - explained`; the one definition used by the UI, `/explain` reconciliation and the CLI. Rows not kept count as unexplained unless a FEED review (EXPECTED / EXPLAINED) covers them |
| `unexplainedDeltas` | `{column: "B-A sum"}` over unexplained rows, for columns whose rollup is SUM (ratio columns are left out). With rows not kept: the kept unexplained rows plus `notKeptDeltas` (exact total change minus the change of the kept rows) |
| `truncated` | some rows with issues (or, whole feed, detail rows) were not kept |
| `rowsKept` | rows with issues kept as detail rows (reviewable row by row) |
| `rowsNotKept` | rows with issues counted by the engine but not kept (heap budget `recon.engine.detail-memory-fraction` or `recon.engine.max-detail-rows`); they cannot be reviewed row by row |
| `notKeptUnexplained` | `rowsNotKept`, or 0 when a FEED review EXPECTED / EXPLAINED covers them |
| `notKeptCoveredBy` | `FEED` when a whole-feed review covers the rows not kept, else null |
| `notKeptDeltas` | `{column: "B-A"}` of the rows not kept: exact column total change minus the kept rows' change |
| `feedAnnotation` | FEED-level annotation (Effective, see section 5) or null |
| `schema[]` | whole feed only: schema changes `{column, change (MISSING_IN_TEST_RUN \| NEW_IN_TEST_RUN), severity (ERROR \| WARNING), counted, explained, annotation}`. A compared column missing from the test run (dropped, or renamed: one missing + one new) is always `counted`; a new column only with `newColumns: ERROR` |
| `schemaIssues`, `schemaUnexplained` | counted schema changes, and those not reviewed EXPECTED / EXPLAINED. They are included in `rowsWithIssues` / `unexplained` (so a run with a vanished column is never "no differences") |

`GET /api/jobs/{id}/review` (and the job's `review`) also has `schemaIssues`, `schemaUnexplained`, `defects` (issues
reviewed DEFECT), `rowsNotKept` and `notKeptUnexplained` over all feeds.

### GET|POST /api/jobs/{id}/rows
Params: `feed`, `tab` (`compare` default, `issues`, `onlyA`, `onlyB`, `dups`, `groups`), scope parameters,
`filter` (compare tab: `diffs` default, `all`, `equal`), `column` (only rows where this column differs), `search`
(text in key or values), `sort`, `page` (0-based), `size` (1..1000, default 50); for `tab=groups`: `grouping`;
`review`: only rows with issues whose effective review is `unexplained` (not EXPECTED / EXPLAINED), `UNREVIEWED`,
`EXPECTED`, `EXPLAINED`, `DEFECT` or `OPEN`.

Response (all tabs except `groups`): `total, page, size, keyColumns, columns[{name, numeric, rule}], headersA,
headersB, rows[], truncated`; `tab=onlyA|onlyB` also `headers` (that side's headers, as before).
`headersA`/`headersB` are always present, so one-sided rows of `tab=issues` can be shown in the same grid
(`row` values follow `headersA` when `side=A`, `headersB` when `side=B`).

Row:

| Field | |
|---|---|
| `key` | key values |
| `rawKey` | raw key |
| `status` | `MATCH` \| `DIFF` \| `ONLY_A` \| `ONLY_B` \| `DUPLICATE` (duplicated key whose compared rows are equal) |
| `duplicate` | true when the key is duplicated on a side (only the first row of each side is compared) |
| `cells[]` | matched rows: one per `columns` entry: `a`, `b`, `m` (mismatch), numeric changes `d` (B-A) and `p` (%) |
| `row`, `side` | one-sided rows: full row in that side's header order; `side` = `A` or `B` |
| `links[]` | drill-down / drill-up links of this row (unchanged shape) |
| `annotation` | effective review status (section 5) or null |

`tab=groups` (link groups with counts): `total, page, size, grouping, groupColumns, rows[{group, display, rowsA,
rowsB, matched, withDiffs, onlyA, onlyB, issues}]`. `sort` = `name` (default), `issues` (most rows with issues
first), `rows` (largest first). `filter=all` includes groups without issues.

`tab=dups`: `rows[{side ("A" | "B"), key, count, lines[] (source line numbers)}], total, truncated` plus layout fields.

### GET /api/jobs/{id}/row?feed=&key=
One row by raw key (diffs an on-demand feed for it if needed). 404 if the key is not among stored rows.

`feed, keyColumns, columns, headersA, headersB, headers` (only for one-sided rows: that side's headers),
`row` = the /rows row shape plus `changes[]` (`column, a, b, delta?, pct?` of changed columns).

### GET /api/jobs/{id}/source?feed=&key=&side=A|B (unchanged)
Full original row(s) from the source data: `feed, feedName, side, key, rawKey, headers, found, row, rows?, source`.

### GET|POST /api/jobs/{id}/explain
Root-cause attribution. Params: `feed`, and one of:
- `key` (one row): row-level output;
- `keys` (repeatable) or scope parameters on `feed` (e.g. `feed=portfolio&link=...`): the union of those rows
  ("grouped scope"); if the scope has exactly one row the output is row-level;
- nothing: the whole feed.

`measure` (optional): numeric column to rank drivers by (default: the changed column among rwa, capital, ead, ...).

Top level: `feed, feedName, links[]`; row-level also `key, rawKey, status, changes[], deltas{}, annotation,
rootCauses[] (chains), usedBy[], cause, unaffectedBy[]`; multi-row also `keys[]` (raw keys found) and `scopeRows`;
on-demand info.

- `cause` (row-level, changed rows): `{kind (REFERENCE_CHANGE | OWN_CHANGE | MIXED | LINKED_CHANGE), driverId,
  ownInputColumns[], rootCauses[], rootChanges[], label}`. `ownInputColumns` never lists calculated (derived) columns
  such as `rwa` (unless only those changed). **LINKED_CHANGE**: an aggregate row (a portfolio) whose change comes from
  its linked detail rows (its trades) rather than an own change: `driverId` `LINKED:<detail feed>`, `link`,
  `linkedFeed`, `linkedFeedName`, `measure`, `parentDelta`, `linkedDrivers[{driverId, kind, label, count,
  measureDelta, sharePct, annotation?}]` (top 5 by measure change), `otherChangedColumns[]` (changed columns the detail
  rows do not have, e.g. `trade_count`, `capital_requirement`), and a `label` such as *Explained by linked
  basel_trades: collateral COL0013: eligible Y → N (3 rows, rwa +3246188.52, 73.13%); …*.
- `unaffectedBy[]`: referenced rows that changed but did not reach this row (none of the link's dependent columns
  moved): `{link, feed, feedName, key, rawKey, status, changes[], dependentColumns[]}`.
- `usedBy[]` (rows referenced by other feeds): `{link, feed, label, rowsA, rowsB, changedReferencing (rows whose
  dependent columns changed), changedReferencingAny, dependentColumns[], samples[{key, status, dependentChanged}],
  warningLevel?, warning?, warningId?, warningReview?, warningDismissed?}`. A warning is raised when this row changed
  and none of its users changed a dependent column: `warningLevel` `STALE` (the row changed its own values: users may
  not have been recalculated) or `CHECK` (it only changed because of upstream reference data; usually caps / floors).
  `warningId` = `STALE:<linkId>`; review it with a `WARNING` annotation (section 5); `warningDismissed` = reviewed
  EXPECTED / EXPLAINED.

`links[]` (one per outgoing link):

| Field | |
|---|---|
| `link, feed, feedName, label, keyColumns` | the linked feed (`keyColumns` = key of the drivers' rows) |
| `measure, measures[]` | ranking measure and the numeric columns available |
| `scope` | `rowsA, rowsB, withDiffs, onlyA, onlyB` of the linked rows in scope (or `rows`) |
| `totals` | `{column: {a, b, delta}}` |
| `drivers[]` | see below, ordered by |measureDelta| |
| `grossDelta`, `shareBasis` | sum of \|measureDelta\| over the drivers, and `GROSS`: every `sharePct` is of this gross change |
| `rowsWithIssues` | linked rows with issues in scope |
| `reconciliation` | present whenever the measure exists on both feeds (row, rows and **whole feed**) |

`reconciliation`: `column`, `parentDelta` (row: that row's change; several rows: sum of their changes; whole feed:
B total - A total of the parent feed), `explainedDelta` (sum of driver deltas), `unexplained` (parent -
explained), `explainedPct`, and review: `reviewedDelta` (parent - the change of parent rows still unexplained;
a parent row explained via its children counts), `unreviewedDelta` (parent - reviewed), `reviewedPct`,
`childReviewedDelta` (sum over child rows reviewed EXPECTED / EXPLAINED). Whole feed with rows not kept (memory cap):
`notKeptRows`, `notKeptDelta` (their exact change: total change minus the kept rows), counted in `unreviewedDelta`
unless a FEED review explains them.

Driver:

| Field | |
|---|---|
| `kind` | `REFERENCE_CHANGE` (only dependent / derived columns moved), `OWN_CHANGE` (own input columns moved, no reference reached the row), `MIXED` (both), `DUPLICATE` (duplicated key, compared rows equal), `MOVED`, `ADDED`, `REMOVED` |
| `driverId` | stable id of the bucket, used to annotate it: `REF:<root>+<root>` (roots `feed/displayKey`, sorted), `OWN:<col>,<col>` (changed columns minus dependent columns of the links that reached the row), `MIXED:<roots>\|OWN:<own input cols>`, `MOVED:<from>><to>`, `ADDED`, `REMOVED`, `DUPLICATE` |
| `label` | human readable: root causes with the path they travelled (`securities SEC0005: price 101.6 → 93.5 (via collateral COL0010)`), `Moved P002 → P004`, ... |
| `count` | rows in the bucket |
| `deltas` | `{column: sum of B-A}` |
| `measureDelta` | delta of the ranking measure |
| `sharePct` | share of the gross change: \|measureDelta\| / `grossDelta` × 100 (0–100, one decimal). Causes can offset each other, so a share of the net change could be thousands of %; the UI and the Excel *Causes* sheet use this same number |
| `ownColumns[]` | `{column, count}`: the rows' own changed columns in this bucket (REFERENCE_CHANGE buckets group by root cause only) |
| `from`, `to` | MOVED only: link group value in A and in B (display) |
| `rootCauses[]` | REFERENCE_CHANGE / MIXED: `{id, feed, feedName, key, rawKey}` of each root-cause row (annotate with type CAUSE) |
| `rootChanges[]` | REFERENCE_CHANGE / MIXED: structured root changes `{id, feed, feedName, key, rawKey, status, changes[{column, a, b, delta?, pct?}], via[{feed, feedName, keys[]}]}` for formatting labels |
| `ownInputColumns[]` | OWN_CHANGE / MIXED: the row's own input columns that changed (derived columns removed) |
| `splitNote` | MIXED: the change is shown in full on this bucket, not split between reference and own parts |
| `samples[]` | up to 25 key arrays |
| `scope` | `{feed, keys[] (raw, up to 1000), total, truncated}`: open exactly these rows with `POST /rows {"feed": scope.feed, "keys": scope.keys, "tab": "issues"}` |
| `chains[]` | sample cause chains (`label, steps[{feed, feedName, key, rawKey, status, changes}]`) |
| `annotation` | DRIVER annotation of this bucket, else the combined CAUSE annotation of its roots, else null |
| `review` | review counts of the bucket's rows (as `summary.review` without deltas) |

MOVED drivers appear at whole-feed level too (rows whose link group differs between A and B); with a scope, only
moves across the scope boundary (`Moved in from` / `Moved out to`).

### GET /api/jobs/{id}/impact?feed=&limit=
Changed rows of a reference feed with `usedBy[]` as in `/explain` (dependent columns, warning level and review).

### GET /api/jobs/{id}/export
Params: `feed`, scope parameters. Excel workbook as review evidence: numeric cells are numbers; the Summary sheet
carries job id, run by, start/finish, app version, template, per side the file, location, size, modified time and
SHA-256, the sign-off state, by, at, comment and history, review counts and unexplained deltas; a Columns sheet with
types and unparseable counts; Differences and Only-in sheets with `status, review, review via, comment, ticket,
reviewed by, reviewed at, rule, root cause / driver, driver id` per row (duplicate-key rows included; aggregate rows
explained by their linked rows say *Explained by linked …* with driver id `LINKED:<feed>`); a **Causes** sheet
(`scope, linked dataset, driver id, kind, cause, rows, measure, measure delta, share of gross change %, review, unexplained
rows, rows with issues`): for a feed with linked detail rows the drivers of the whole feed (or exported scope) and of
each changed row (up to 500), otherwise the feed's rows grouped by driver; a **Schema Changes** sheet (and a *Schema
changes* block on the Summary sheet) when columns are missing from / new in the test run, with their review; Duplicate
Keys with side A/B and source lines (not tracked when rows sharing a key are consolidated, or for Excel inputs). Audit event `EXPORT` with the caller (`X-User` when security is off).

---

## 5. Review: annotations and sign-off

### Effective status of a row
Annotation statuses: `EXPECTED`, `EXPLAINED`, `DEFECT`, `OPEN`. A row with an issue gets, in this order:
1. its latest **ROW** annotation (`feed` + `key`);
2. the latest **DRIVER** annotation of its driver (`feed` + `driverId` as /explain computes it at whole-feed level);
3. **CAUSE**: when every root cause of the row has a CAUSE annotation (`feed` + `key` of the root row, e.g.
   `securities` / `SEC0005`); DEFECT beats OPEN beats EXPLAINED beats EXPECTED. A changed row with no reference
   cause is its own root, so a CAUSE annotation on it applies to it. A **MIXED** row needs both parts: CAUSE
   annotations on all its reference roots and its own part reviewed (a CAUSE annotation on the row itself, or a
   DRIVER annotation `OWN:<cols>` whose columns minus derived columns equal the row's own input columns); the worse
   status wins. A DRIVER annotation on its `MIXED:…` id covers it as a whole (step 2);
4. **CHILDREN**: a row with no review of its own whose child rows (through its outgoing containment link, e.g. a
   portfolio's trades) with issues are all EXPECTED / EXPLAINED, whose changed columns are all numeric, and whose
   SUM measures equal the children's sum within max(column tolerance, 0.01 × children) gets the worst of the
   children's statuses, `via: "CHILDREN"`;
5. the latest **FEED** annotation of its feed.

**WARNING** annotations (`feed`, `key` of the referenced row, `driver` = `warningId` e.g. `STALE:trades__collateral`)
review a stale-data warning only; they do not change the row's own status.

**SCHEMA** annotations (`feed`, `key` = the column name) review a schema change: a compared column missing from (or new
in) the test run. Its effective status is the SCHEMA annotation, else the FEED annotation. EXPECTED / EXPLAINED accept
the change (it no longer counts as unexplained); saved as a template rule, later runs where the same column is missing
again are accepted, and a different change (e.g. the column is back but another is new) is not covered. The column
must be a schema change of the feed (404 otherwise).

`unexplained` = rows with issues whose effective status is not EXPECTED or EXPLAINED.

Effective (the `annotation` field of rows and drivers): `status, via` (`ROW`/`DRIVER`/`CAUSE`/`CHILDREN`/`FEED`/`WARNING`/`SCHEMA`), `id,
comment, ticket, author, at`, `ruleId` (if created by a template rule).

### POST /api/jobs/{id}/annotations
Role ANALYST. Job must be DONE and not approved (409 when approved). Body:

```json
{"type": "ROW|CAUSE|DRIVER|FEED|WARNING|SCHEMA", "feed": "trades", "key": "<rawKey>", "driver": "<driverId>",
 "keys": ["<rawKey>", "..."], "status": "EXPECTED", "comment": "why", "ticket": "JIRA-123",
 "saveAsRule": false, "template": "<name>", "band": {"abs": 100, "pct": 2}, "expires": "2027-03-31"}
```
or with `"target": {"type", "feed", "key", "driver"}` instead of the flat fields. `type` defaults to DRIVER if
`driver` is set, ROW if `key` is set, else FEED. `keys` annotates many rows at once (one annotation each, max 10000).
`comment` is required except for OPEN. ROW / CAUSE keys must exist (404 otherwise).
`saveAsRule=true` (role APPROVER or ADMIN) also saves each created annotation as an explanation rule on `template`
(default: the job's template), with the reviewed values of the rows it covers (also for `keys`), the optional
`band` (allowed drift of each row's difference: `abs` and / or `pct` of the reviewed difference) and `expires`
(yyyy-MM-dd). See section 6 for how rules apply.

### POST /api/jobs/{id}/annotations/{annotationId}/rule
Role APPROVER. Saves an existing annotation of this job as a template rule. Body (all optional):
`{"template": "<name, default the job's template>", "band": {"abs": 0, "pct": 0}, "expires": "2027-03-31"}`.
Returns the rule.

Response: `{jobId, annotations: [created events], review: <job review>}`.

Annotation event: `id, kind ("ANNOTATION"), jobId, at, author, target{type, feed, key?, driver?}, status, comment,
ticket?, ruleId?, template?`. Nothing is ever edited or deleted: a new annotation on the same target supersedes the
previous one, and the history stays.

### GET /api/jobs/{id}/annotations
Params: `feed`, `key`, `type`, `current` (true: only the latest per target). Response:
`{jobId, annotations: [events newest first], locked}`.

### GET /api/jobs/{id}/review
`{rowsWithIssues, unexplained, schemaIssues, schemaUnexplained, defects, rowsNotKept, notKeptUnexplained,
feeds: {feedId: summary.review}, signoff: {state, by, at, comment}}`. The SIGNOFF audit event records
`rowsNotKept` / `notKeptUnexplained` when rows were not kept.

### POST /api/jobs/{id}/signoff
Role APPROVER. Body `{decision: "APPROVED"|"REJECTED", comment}` (comment required to reject). With
`recon.signoff.four-eyes=true` the user who ran the job gets 403. APPROVED locks the job against new annotations
until an approver posts REJECTED. Returns the sign-off state.

### GET /api/jobs/{id}/signoff
`{jobId, state ("PENDING"|"APPROVED"|"REJECTED"), current (event or null), history [events newest first], runBy,
fourEyes, canSignOff (for the caller), reason (why not, or null), locked}`. Sign-off event: `id, kind ("SIGNOFF"),
jobId, at, author, decision, comment`.

Storage: `<result-store>/<jobId>/review/<node>.jsonl` (JSON lines, append-only, one file per server so several
servers can share a NAS or S3 store). Annotations from other servers show up within `recon.review.cache-seconds`.

---

## 6. Templates

A template is a named, versioned `ReconSetup` (feeds with configs and default sources, links, on-demand flags) plus
explanation rules. Storage: `<result-store>/_templates/t/<name>/v000001.json` (one file per version) and `rules.json`.

| Method | Path | Body / params | Returns |
|---|---|---|---|
| GET | `/api/templates` | | `[{name, version (latest), versions[], savedBy, savedAt, comment, feeds[{id, name, baseline, testrun, onDemand}], rules (count)}]` |
| POST | `/api/templates` | `{name, comment, setup}` or `{name, comment, fromJob: "<jobId>"}`, optional `sources: {feedId: {baseline, testrun}}` (path patterns with placeholders, replacing the default sources) (role ADMIN) | template summary; each save is a new version |
| GET | `/api/templates/{name}?version=` | | `{name, version, savedBy, savedAt, comment, setup}` (latest by default) |
| GET | `/api/templates/{name}/versions` | | `[{version, savedBy, savedAt, comment, feeds, links}]` newest first |
| DELETE | `/api/templates/{name}` | (role ADMIN) | `{deleted}` |
| POST | `/api/templates/{name}/run` | see below (role ANALYST) | job (short form) |
| GET | `/api/templates/{name}/rules` | | rules |
| POST | `/api/templates/{name}/rules` | `{target{type, feed, key?, driver?}, status (default EXPECTED), comment, ticket?, measure, minDelta?, maxDelta?, expires?}` (role ADMIN); a hand-made rule needs a band on a measure (`measure` + `minDelta` and / or `maxDelta`, per row B-A) | rule |
| DELETE | `/api/templates/{name}/rules/{ruleId}` | (role ADMIN) | `{deleted}` |

Run body (all optional):
```json
{"version": 2,
 "sources": {"trades": {"baseline": "s3://risk/{date:yyyyMMdd}/trades_base.csv", "testrun": "<uploadId>"}},
 "params": {"date": "2026-12-04", "env": "uat"},
 "name": "Nightly 2026-12-04"}
```
Feeds not listed keep the template's sources. Placeholders in any source reference: `{date}` (param `date`, default
today, `yyyy-MM-dd`), `{date:yyyyMMdd}` (any java.time pattern applied to the `date` param), `{anyParam}`. A
placeholder without a value is a 400. The job records `template` and `templateVersion`.

Rule: `id, target, status, comment, ticket, author, created, sourceJob, sourceAnnotation, rows {rawKey: {status,
values {column: [A, B]}}}, band {abs?, pct?}, measure?, minDelta?, maxDelta?, expires?`. One rule per target (saving
again replaces it).

When a template run finishes (before it is marked DONE) the rules are applied **per row**, never as a blanket
status: for each row with an issue that a rule targets (ROW / CAUSE / WARNING by key, DRIVER by the row's driver id,
FEED for the whole feed),
- a rule with reviewed `rows` matches when the row is in it and its difference is the same: identical A and B values,
  or for numeric columns |new delta - reviewed delta| ≤ max(`band.abs`, `band.pct`% × |reviewed delta|);
- a hand rule matches when the row's `measure` change lies within [`minDelta`, `maxDelta`];
- a rule past `expires` is skipped; a legacy rule without values or band never matches.

A matching rule annotates the row (ROW annotation, `author "rule:<ruleId>"`, `ruleId`, `template`) with its status.
A targeted row that does not match is annotated `OPEN` with *Rule matched but the difference changed: …* (or *has
no reviewed values*). When several rules target a row: a match beats a mismatch, then the most specific target wins
(ROW / CAUSE / WARNING, then DRIVER, then FEED). Audit `RULE_APPLIED {template, applied[], rowsApplied,
rowsDifferenceChanged, expired}`.

---

## 7. Audit trail

### GET /api/audit?jobId=&type=&limit=200&format=json|csv
Events newest first (limit 1..10000). `format=csv` downloads `at,type,user,jobId,node,details` (details as JSON).

Event: `at, type, user, jobId?, node, details{}`. Types and details:

| Type | details |
|---|---|
| `JOB_SUBMITTED` | `name, appVersion, template?, templateVersion?, setup` (full setup) |
| `JOB_FINISHED` | `status, error?, started, finished, feeds{feedId: {status, baseline, testrun}}` (SourceInfo with sha256) |
| `JOB_DELETED` | `name, runBy` |
| `ANNOTATION` | `annotationId, target, status, comment, ticket?, ruleId?` |
| `SIGNOFF` | `decision, comment, runBy, unexplained` |
| `RULE_SAVED` / `RULE_DELETED` | `template, rule` |
| `RULE_APPLIED` | `template, applied[] (rule ids), rowsApplied, rowsDifferenceChanged, expired` |
| `TEMPLATE_SAVED` | `template, version, comment, fromJob, setup` |
| `TEMPLATE_DELETED` | `template, versions` |
| `FEED_SAVED` / `FEED_DELETED` | `feed` |
| `EXPORT` | `feed, scope` |

Storage: `<result-store>/_audit/events/<yyyy-MM-dd>/<node>.jsonl`, append-only; the API never rewrites or deletes it.

---

## 8. Security

`recon.security.mode`:
- `none` (default): no login, every role; the `X-User` header names the user for the audit trail.
- `basic`: HTTP Basic. Users from `recon.security.users[i].name|password|roles` and/or `recon.security.users-file`
  (lines `name:hash:ROLE1,ROLE2`; hash `$2a$...` BCrypt, `{bcrypt}...` or `{noop}plain` for tests). Generate a hash:
  `java -jar reconciliation-lens.jar --hash-password=SECRET`. After the first request a session cookie (HttpOnly,
  SameSite=Strict) carries the login. The browser shows its login dialog on the first 401.
- `oidc`: OAuth2 resource server. Bearer JWTs validated against `recon.security.oidc.issuer-uri` (discovery) or
  `jwk-set-uri`, optional `audience`. Roles from claim `roles-claim` (dotted path for nested claims such as
  `realm_access.roles`; list or space/comma separated string), mapped with `role-map.<claim value>=<ROLE>`; values
  equal to a role name are taken as is. User name from `user-claim` (default `preferred_username`, else `sub`).
  The static UI does not obtain tokens itself: put it behind an auth proxy (e.g. oauth2-proxy) that forwards
  `Authorization: Bearer`, or call the API with tokens.

Roles: `VIEWER` (read everything), `ANALYST` (VIEWER + upload, run jobs and template runs, annotate), `APPROVER`
(VIEWER + sign-off, save rules from annotations), `ADMIN` (everything: feeds, templates, rules, delete, actuator
metrics).

| Request | Role |
|---|---|
| static UI, `/api/me`, `/actuator/health/**`, `/actuator/info` | none |
| `GET /api/**`, `POST /api/jobs/{id}/rows|summary|explain` | VIEWER |
| `POST /api/uploads/**`, `/api/jobs`, `/api/demo`, `/api/jobs/{id}/annotations`, `/api/templates/{name}/run` | ANALYST |
| `POST /api/jobs/{id}/signoff` | APPROVER |
| `POST|DELETE /api/feeds/**`, `POST|DELETE /api/templates/**` (except run), `DELETE /api/jobs/**`, other `/actuator/**` | ADMIN |

When security is on, POST/DELETE requests that carry a foreign `Origin` header are refused (403) unless listed in
`recon.security.allowed-origins`; scripts that send no `Origin` are not affected.

Server-side paths (`recon.input-root`) are checked after resolving symlinks (`toRealPath`).

---

## 9. Operations (Spring Boot Actuator)

| Path | |
|---|---|
| `/actuator/health` | `UP`/`DOWN` with components `diskSpace` (work dir), `resultStore` (`location, entries, listMs`), `ping`, `livenessState`, `readinessState` |
| `/actuator/health/liveness`, `/actuator/health/readiness` | Kubernetes probes |
| `/actuator/info` | `app{name, description}`, `build{version, artifact, group, time}`, `java{...}` |
| `/actuator/metrics`, `/actuator/prometheus` | JVM / HTTP metrics plus `recon_jobs_submitted_total`, `recon_jobs_finished_total{status}`, `recon_job_duration_seconds{status}`, `recon_jobs_running`, `recon_jobs_loaded` |

`management.endpoint.health.show-details=always` is the default; set `when-authorized` when security is on to hide
store locations from anonymous callers.

---

## 10. CLI / CI gating

```
java -jar reconciliation-lens.jar --cli --template=NAME [--version=N] [--param=date=2026-12-04] --out=DIR
java -jar reconciliation-lens.jar --cli --setup=setup.json [--source=FEED=BASELINE,TESTRUN ...] --out=DIR
    [--thresholds=thresholds.json] [--user=NAME] [--timeout-minutes=720] [--recon.work-dir=...] [--recon.result-store=...]
```
Runs one reconciliation without the web server, using the same result store (the run can be reviewed in the UI
afterwards, and template rules apply). Local file paths are read directly. Writes `DIR/summary.json` and
`DIR/<feed>.xlsx` per feed.

Exit codes: `0` = `MATCH`, `ALL_DIFFERENCES_EXPLAINED` (EXPECTED / EXPLAINED, e.g. by template rules) or
`WITHIN_THRESHOLDS`; `1` = `FAIL_SCHEMA`, `FAIL_DATA_QUALITY`, `FAIL_TRUNCATED`, `FAIL_UNEXPLAINED` or `FAIL_THRESHOLD`; `2` = `ERROR` (bad
arguments, missing file, failed run).

Thresholds file (all optional):
```json
{"maxUnexplainedRows": {"*": 0, "trades": 5},
 "maxRowsWithIssues": {"portfolio": 10},
 "maxAbsTotalDelta": {"portfolio.rwa": 1000000},
 "maxAbsRowDelta": {"trades.rwa": 250000}}
```
`maxUnexplainedRows` is a number or a map by feed id (`*` = default; default 0).
`allowDataQuality`: `NONE` (default: duplicate keys, malformed rows or unparseable values fail the run),
`WARNINGS` (allow WARNINGS verdicts), `ERRORS` / `ALL` (allow everything); a string or a map by feed id (`*` = default).
This checks the rows only (`dataQuality.rowVerdict`); schema changes are judged by:
`allowSchemaChange` (default `false`): a compared column missing from the test run that is not reviewed EXPECTED /
EXPLAINED fails the run with `FAIL_SCHEMA`; `true` lets it pass (verdict at best `WITHIN_THRESHOLDS`, with a reason).
`allowNewColumns` (default `true`): new test-run columns are a warning (a reason line, verdict `WITHIN_THRESHOLDS`,
never `MATCH`); `false` fails the run with `FAIL_SCHEMA` unless they are reviewed. Both: a boolean or a map by feed id.
Schema issues are not counted against `maxUnexplainedRows` / `maxRowsWithIssues`.
`allowTruncated` (default `false`): rows with differences that the engine counted but did **not keep** as detail rows
(memory cap) cannot be checked against reviews or template rules, so they fail the run with `FAIL_TRUNCATED` unless a
FEED review of the whole dataset covers them; `true` lets them pass with a reason line (verdict at best
`WITHIN_THRESHOLDS`; they are then not counted against `maxUnexplainedRows`). A boolean or a map by feed id. Template
rules never cover rows not kept (they compare reviewed values row by row).

`--user` is self-asserted: the OS user (`user.name`) and the first of `CI_USER`, `GITHUB_ACTOR`, `BUILD_USER`,
`GITLAB_USER_LOGIN` are recorded too (`runBy` *alice (via CLI as builder, CI user octo)*, `runIdentities`, audit
`JOB_SUBMITTED`), and four-eyes treats the job as run by every one of them.

`summary.json`: `startedAt, finishedAt, user, runIdentities, appVersion, jobId, name, template, templateVersion, status, runBy,
rowsWithIssues, unexplained, rowsNotKept, notKeptUnexplained, thresholds, schemaChanges[{feed, column, change, severity, counted, explained,
annotation}], feeds[{id, name, onDemand, partial?, status, summary, review}], reasons[], failures[], verdict, exitCode,
error?`. Verdicts: `MATCH` (no differences and no schema change), `ALL_DIFFERENCES_EXPLAINED`, `WITHIN_THRESHOLDS`
(unexplained differences within the thresholds, an allowed schema change or a new-column warning; a reason line says
so) → exit 0; `FAIL_SCHEMA` (a compared column missing from the test run, or a new column with
`allowNewColumns: false`, not reviewed), `FAIL_DATA_QUALITY`, `FAIL_TRUNCATED` (rows with differences not kept
for review, see `allowTruncated`), `FAIL_UNEXPLAINED`, `FAIL_THRESHOLD` → exit 1 (`failures[]` lists every failed
check; the verdict is the first, in this order: a broken schema or unreadable data makes everything else meaningless;
rows nobody could look at are worse than rows somebody could have reviewed; thresholds come last); `ERROR` → exit 2.

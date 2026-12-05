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
Body: `ReconSetup` (`name, feeds[{id, config, baseline, testrun, onDemand}], links[{id, from, to, fromColumns, toColumns, label}]`).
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
| `id, name, status, message, error` | x | x | status `QUEUED` \| `RUNNING` \| `DONE` \| `FAILED` |
| `created, started, finished` | x | x | ISO-8601 (null until known) |
| `runBy` | x | x | who started it |
| `appVersion` | x | x | version that ran it |
| `template, templateVersion` | x | x | set for template runs, else null |
| `feeds[]` | x | x | `id, name, keyColumns, status` (`MATCH`/`DIFF`/`ON_DEMAND`), on-demand info (`onDemand, diffedValues, diffedCount`) |
| `feeds[].baseline`, `feeds[].testrun` | | x | SourceInfo: `ref, location, fileName, bytes, modified` (epoch ms), `modifiedAt` (ISO), `sha256` (hex, null if checksums are off) |
| `feeds[].summary` | | x (DONE) | feed summary (section 4) including `review` |
| `links[]` | x | x | links of the setup |
| `review` | | x (DONE) | `{rowsWithIssues, unexplained, signoff}` over all feeds |
| `signoff` | with `withSignoff=true` | | `{state, by, at, comment}` |
| `setup` | | x | the full setup used (every column rule), for reproducibility |
| `log` | | x | progress log lines |

### DELETE /api/jobs/{id}
Role ADMIN. Removes the job and its review log from the result store; audit event `JOB_DELETED` is kept.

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
Whole feed only: `duplicateKeysA, duplicateKeysB, partitions, threads, elapsedMs, truncated` and `dataQuality` (engine).
Scoped only: `groups` (display values, first 200), `groupsTotal`.

**`review`** (new):

| Field | |
|---|---|
| `EXPECTED, EXPLAINED, DEFECT, OPEN, UNREVIEWED` | rows with issues by effective review status |
| `rowsWithIssues` | rows with a value difference or on one side only (stored rows) |
| `explained` | rows whose effective status is EXPECTED or EXPLAINED |
| `unexplained` | `rowsWithIssues - explained` |
| `unexplainedDeltas` | `{column: "B-A sum"}` over unexplained rows, for columns whose rollup is SUM (ratio columns are left out) |
| `truncated` | detail rows were capped, counts cover stored rows only |
| `feedAnnotation` | FEED-level annotation (Effective, see section 5) or null |

### GET|POST /api/jobs/{id}/rows
Params: `feed`, `tab` (`compare` default, `issues`, `onlyA`, `onlyB`, `dups`, `groups`), scope parameters,
`filter` (compare tab: `diffs` default, `all`, `equal`), `column` (only rows where this column differs), `search`
(text in key or values), `sort`, `page` (0-based), `size` (1..1000, default 50); for `tab=groups`: `grouping`.

Response (all tabs except `groups`): `total, page, size, keyColumns, columns[{name, numeric, rule}], headersA,
headersB, rows[], truncated`; `tab=onlyA|onlyB` also `headers` (that side's headers, as before).
`headersA`/`headersB` are always present, so one-sided rows of `tab=issues` can be shown in the same grid
(`row` values follow `headersA` when `side=A`, `headersB` when `side=B`).

Row:

| Field | |
|---|---|
| `key` | key values |
| `rawKey` | raw key |
| `status` | `MATCH` \| `DIFF` \| `ONLY_A` \| `ONLY_B` |
| `cells[]` | matched rows: one per `columns` entry: `a`, `b`, `m` (mismatch), numeric changes `d` (B-A) and `p` (%) |
| `row`, `side` | one-sided rows: full row in that side's header order; `side` = `A` or `B` |
| `links[]` | drill-down / drill-up links of this row (unchanged shape) |
| `annotation` | effective review status (section 5) or null |

`tab=groups` (link groups with counts): `total, page, size, grouping, groupColumns, rows[{group, display, rowsA,
rowsB, matched, withDiffs, onlyA, onlyB, issues}]`. `sort` = `name` (default), `issues` (most rows with issues
first), `rows` (largest first). `filter=all` includes groups without issues.

`tab=dups`: `rows[{side, key, count}], total, truncated` plus layout fields.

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
rootCauses[] (chains), usedBy[]`; multi-row also `keys[]` (raw keys found) and `scopeRows`; on-demand info.

`links[]` (one per outgoing link):

| Field | |
|---|---|
| `link, feed, feedName, label, keyColumns` | the linked feed (`keyColumns` = key of the drivers' rows) |
| `measure, measures[]` | ranking measure and the numeric columns available |
| `scope` | `rowsA, rowsB, withDiffs, onlyA, onlyB` of the linked rows in scope (or `rows`) |
| `totals` | `{column: {a, b, delta}}` |
| `drivers[]` | see below, ordered by |measureDelta| |
| `rowsWithIssues` | linked rows with issues in scope |
| `reconciliation` | present whenever the measure exists on both feeds (row, rows and **whole feed**) |

`reconciliation`: `column`, `parentDelta` (row: that row's change; several rows: sum of their changes; whole feed:
B total - A total of the parent feed), `explainedDelta` (sum of driver deltas), `unexplained` (parent -
explained), `explainedPct`, and review: `reviewedDelta` (part of the change on rows whose effective status is
EXPECTED/EXPLAINED), `unreviewedDelta` (parent - reviewed), `reviewedPct`.

Driver:

| Field | |
|---|---|
| `kind` | `REFERENCE_CHANGE`, `OWN_CHANGE`, `MOVED`, `ADDED`, `REMOVED` |
| `driverId` | stable id of the bucket, used to annotate it: `REF:<root>+<root>` (roots `feed/displayKey`, sorted), `OWN:<col>,<col>`, `MOVED:<from>><to>`, `ADDED`, `REMOVED` |
| `label` | human readable: root causes with the path they travelled (`securities SEC0005: price 101.6 → 93.5 (via collateral COL0010)`), `Moved P002 → P004`, ... |
| `count` | rows in the bucket |
| `deltas` | `{column: sum of B-A}` |
| `measureDelta` | delta of the ranking measure |
| `ownColumns[]` | `{column, count}`: the rows' own changed columns in this bucket (REFERENCE_CHANGE buckets group by root cause only) |
| `from`, `to` | MOVED only: link group value in A and in B (display) |
| `rootCauses[]` | REFERENCE_CHANGE only: `{id, feed, feedName, key, rawKey}` of each root-cause row (annotate with type CAUSE) |
| `samples[]` | up to 25 key arrays |
| `scope` | `{feed, keys[] (raw, up to 1000), total, truncated}`: open exactly these rows with `POST /rows {"feed": scope.feed, "keys": scope.keys, "tab": "issues"}` |
| `chains[]` | sample cause chains (`label, steps[{feed, feedName, key, rawKey, status, changes}]`) |
| `annotation` | DRIVER annotation of this bucket, else the combined CAUSE annotation of its roots, else null |
| `review` | review counts of the bucket's rows (as `summary.review` without deltas) |

MOVED drivers appear at whole-feed level too (rows whose link group differs between A and B); with a scope, only
moves across the scope boundary (`Moved in from` / `Moved out to`).

### GET /api/jobs/{id}/impact?feed=&limit= (unchanged)

### GET /api/jobs/{id}/export
Params: `feed`, scope parameters. Excel workbook (Summary sheet now carries job id, run by, start/finish, app
version, template, and per side the file, location, size, modified time and SHA-256). Audit event `EXPORT`.

---

## 5. Review: annotations and sign-off

### Effective status of a row
Annotation statuses: `EXPECTED`, `EXPLAINED`, `DEFECT`, `OPEN`. A row with an issue gets, in this order:
1. its latest **ROW** annotation (`feed` + `key`);
2. the latest **DRIVER** annotation of its driver (`feed` + `driverId` as /explain computes it at whole-feed level);
3. **CAUSE**: when every root cause of the row has a CAUSE annotation (`feed` + `key` of the root row, e.g.
   `securities` / `SEC0005`); DEFECT beats OPEN beats EXPLAINED beats EXPECTED. A changed row with no reference
   cause is its own root, so a CAUSE annotation on it applies to it;
4. the latest **FEED** annotation of its feed.

`unexplained` = rows with issues whose effective status is not EXPECTED or EXPLAINED.

Effective (the `annotation` field of rows and drivers): `status, via` (`ROW`/`DRIVER`/`CAUSE`/`FEED`), `id,
comment, ticket, author, at`, `ruleId` (if created by a template rule).

### POST /api/jobs/{id}/annotations
Role ANALYST. Job must be DONE and not approved (409 when approved). Body:

```json
{"type": "ROW|CAUSE|DRIVER|FEED", "feed": "trades", "key": "<rawKey>", "driver": "<driverId>",
 "keys": ["<rawKey>", "..."], "status": "EXPECTED", "comment": "why", "ticket": "JIRA-123",
 "saveAsRule": false, "template": "<name>"}
```
or with `"target": {"type", "feed", "key", "driver"}` instead of the flat fields. `type` defaults to DRIVER if
`driver` is set, ROW if `key` is set, else FEED. `keys` annotates many rows at once (one annotation each, max 10000).
`comment` is required except for OPEN. ROW / CAUSE keys must exist (404 otherwise).
`saveAsRule=true` (role APPROVER or ADMIN) also saves the annotation as an explanation rule on `template`
(default: the job's template) so it is applied to future runs.

Response: `{jobId, annotations: [created events], review: <job review>}`.

Annotation event: `id, kind ("ANNOTATION"), jobId, at, author, target{type, feed, key?, driver?}, status, comment,
ticket?, ruleId?, template?`. Nothing is ever edited or deleted: a new annotation on the same target supersedes the
previous one, and the history stays.

### GET /api/jobs/{id}/annotations
Params: `feed`, `key`, `type`, `current` (true: only the latest per target). Response:
`{jobId, annotations: [events newest first], locked}`.

### GET /api/jobs/{id}/review
`{rowsWithIssues, unexplained, feeds: {feedId: summary.review}, signoff: {state, by, at, comment}}`.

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
| POST | `/api/templates` | `{name, comment, setup}` or `{name, comment, fromJob: "<jobId>"}` (role ADMIN) | template summary; each save is a new version |
| GET | `/api/templates/{name}?version=` | | `{name, version, savedBy, savedAt, comment, setup}` (latest by default) |
| GET | `/api/templates/{name}/versions` | | `[{version, savedBy, savedAt, comment, feeds, links}]` newest first |
| DELETE | `/api/templates/{name}` | (role ADMIN) | `{deleted}` |
| POST | `/api/templates/{name}/run` | see below (role ANALYST) | job (short form) |
| GET | `/api/templates/{name}/rules` | | rules |
| POST | `/api/templates/{name}/rules` | `{target{type, feed, key?, driver?}, status (default EXPECTED), comment, ticket?}` (role ADMIN) | rule |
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

Rule: `id, target, status, comment, ticket, author, created, sourceJob`. One rule per target (saving again replaces
it). When a template run finishes (before it is marked DONE), each matching rule creates an annotation with
`author "rule:<ruleId>"`, `ruleId` and `template`: ROW / CAUSE rules when that key has an issue in the new run,
FEED rules when the feed differs, DRIVER rules always (they only affect rows with that driver). Audit
`RULE_APPLIED`.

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
| `RULE_APPLIED` | `template, applied[] (rule ids)` |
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
  `java -jar reconcile-app.jar --hash-password=SECRET`. After the first request a session cookie (HttpOnly,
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
java -jar reconcile-app.jar --cli --template=NAME [--version=N] [--param=date=2026-12-04] --out=DIR
java -jar reconcile-app.jar --cli --setup=setup.json [--source=FEED=BASELINE,TESTRUN ...] --out=DIR
    [--thresholds=thresholds.json] [--user=NAME] [--timeout-minutes=720] [--recon.work-dir=...] [--recon.result-store=...]
```
Runs one reconciliation without the web server, using the same result store (the run can be reviewed in the UI
afterwards, and template rules apply). Local file paths are read directly. Writes `DIR/summary.json` and
`DIR/<feed>.xlsx` per feed.

Exit codes: `0` = match, or every difference explained (EXPECTED / EXPLAINED, e.g. by template rules) and no
threshold breached; `1` = unexplained differences or a threshold breached; `2` = error (bad arguments, missing
file, failed run).

Thresholds file (all optional):
```json
{"maxUnexplainedRows": {"*": 0, "trades": 5},
 "maxRowsWithIssues": {"portfolio": 10},
 "maxAbsTotalDelta": {"portfolio.rwa": 1000000},
 "maxAbsRowDelta": {"trades.rwa": 250000}}
```
`maxUnexplainedRows` is a number or a map by feed id (`*` = default; default 0).

`summary.json`: `startedAt, finishedAt, user, appVersion, jobId, name, template, templateVersion, status, runBy,
rowsWithIssues, unexplained, thresholds, feeds[{id, name, onDemand, status, summary, review}], reasons[], verdict
("MATCH" | "ALL_DIFFERENCES_EXPLAINED" | "UNEXPLAINED_DIFFERENCES" | "ERROR"), exitCode, error?`.

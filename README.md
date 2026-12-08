# Reconciliation Lens: baseline vs test run diff tool

Spring Boot 4 app (Java 21) with a web UI that compares a **baseline (A)** and a **test run (B)** of the same feed
and shows what changed. Built for risk / Basel regression checks: compare portfolio-level numbers
(RWA, PSE, EAD, capital) and drill down into the trades behind any portfolio that moved.

## Run it

**New here? Start with [docs/LOCAL_SETUP.md](docs/LOCAL_SETUP.md)** (install, build, run, try the demo, run the tests on
your own machine). Design: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Requirements and development plan:
[docs/DEVELOPMENT_PLAN.md](docs/DEVELOPMENT_PLAN.md).

Pick whichever fits your infrastructure. All of them start the same app on port 8080; open
http://localhost:8080 and click **Run demo** for a sample Basel reconciliation
(portfolio → trades → collateral → securities, with planted changes to find and explain).
Another port: `--server.port=9090` (or `SERVER_PORT=9090`), e.g. `bin/recon.sh --server.port=9090`.

**Docker**
```bash
docker compose up --build                  # data kept in a volume; ./input is readable as a server folder
docker compose --profile s3 up --build     # also starts MinIO (S3) for trying the S3 result store
```

**Plain Java on a Unix server** (Java 21+, Maven 3.9+ to build)
```bash
mvn -DskipTests package
bin/recon.sh                                # or: java -Xmx48g -jar target/reconciliation-lens-0.1.0.jar
```
A systemd unit is in `deploy/systemd/recon.service`.

**Kubernetes / any cloud**: `deploy/k8s/recon.yaml` (stateless pods, results in S3, OIDC login, health probes).

**Headless / CI**: `bin/recon.sh --cli --setup=my-recon.json --out=out/` exits 0 (`MATCH`,
`ALL_DIFFERENCES_EXPLAINED` or `WITHIN_THRESHOLDS`), 1 (`FAIL_SCHEMA`, `FAIL_DATA_QUALITY`, `FAIL_TRUNCATED`,
`FAIL_UNEXPLAINED`, `FAIL_THRESHOLD`) or 2 (`ERROR`). See "CLI / CI gating" below.

Settings can be given in `config/application.properties`, as `--recon.x=y` arguments, or as environment
variables (`RECON_RESULT_STORE`, `RECON_SECURITY_MODE`, ...). See "Settings" below.

## User guide

How to read a run, drill into causes, review differences, sign off, use templates and the audit trail:
[docs/USER_GUIDE.md](docs/USER_GUIDE.md). UI end-to-end tests: [src/test/e2e/README.md](src/test/e2e/README.md).

## What it does

**Inputs.** CSV, any delimited text file (comma, pipe, tab, semicolon, or any custom delimiter, or auto-detect)
and Excel (.xlsx/.xls, pick the sheet). Baseline and test run can even be different formats.

**Feed definition** (saved by name under *Saved feeds*, reusable next time):
- name, delimiter, Excel sheet
- primary key: one or more columns used to join A and B
- encoding: `auto` (default: UTF-8 / UTF-16 byte-order mark, else UTF-8 if valid, else windows-1252) or any charset
  (`UTF-8`, `ISO-8859-1`, `windows-1252`, ...). A decode error names the file and line.
- per column: compare as **Text**, **Numeric**, **Date**, **DateTime**, **Boolean** or **Ignore**
  - numeric: absolute tolerance (0 = exact), % tolerance (of the baseline, or of max(|A|,|B|)), and with both set
    `ANY` (within either, default) or `ALL` (within both); round to N decimals (`HALF_UP` default, `HALF_EVEN`, `DOWN`)
    or ignore decimals (whole-number part only)
  - number format, per feed and overridable per column: decimal separator `.` or `,`; thousands separator `,` `.`
    space `'` or none (default: the other one of `,`/`.`; groups must have 3 digits, so `1,5` is never read as 15);
    `(12.5)` = -12.5 and trailing `%` allowed (both switchable)
  - nulls: blank and the null tokens (default `NULL`, `N/A`, `NaN`, case-insensitive, configurable) equal each other;
    null vs 0 is a mismatch unless *null = 0* is on
  - a value that does not parse is **never** silently matched: it equals only identical text, and it is counted per
    column and side (*N unparseable values*, with sample cells and line numbers)
  - date / datetime: input formats per column and per side (e.g. `yyyy-MM-dd` and `dd/MM/yyyy`, default ISO),
    tolerance in days / seconds; time-zone offsets are normalised to UTC
  - boolean: `Y/N`, `true/false`, `1/0`, `yes/no`, `T/F` (tokens configurable)
  - value map applied before comparing, for both sides and/or one side (e.g. `AA-` → `AA`, legacy code → new code)
  - totals (rollup): `SUM` or `NONE`; ratio-like names (`*_pct`, `*ratio`, `*rate`) default to `NONE`
  - text: case-insensitive, trim spaces
- data quality, shown next to the diff status as `CLEAN` / `WARNINGS` / `ERRORS`: duplicate keys in unique-key mode
  (the key is flagged DUPLICATE, with the source line numbers), rows with the wrong number of fields (listed by
  line), blank keys, unparseable values
- **schema changes**: a compared column missing from the test run (dropped or renamed) is an `ERRORS` data-quality
  finding and an unexplained issue to review (never `MATCH`; CLI `FAIL_SCHEMA`); new test-run columns are a warning
- **Key is not unique**: rows sharing a key are consolidated into one row per key before comparing.
  A column with one distinct value stays a plain value; several values become a set `{x; y}` and the sets are compared.
  Numeric columns choose an aggregate (sum, average, min, max, set of values, first row). A `row_count` column
  (rows per key) is added and compared too. So 100 rows for key (a,b,c) on each side are checked as a group.

**Results**
- row counts A vs B and the difference
- matching keys, keys fully equal, keys with value differences, keys only in baseline, only in test run, duplicate keys
- per column: mismatch count, match %, and for numeric columns totals of A and B with the difference and % difference
- side-by-side compare grid: `baseline → test run` with Δ and Δ% for numbers, filter by column, search, paging,
  show only differing columns; for value sets it lists what is missing / new in B
- columns present in only one file, ignored columns
- **Export to Excel** of whatever view you are on (summary, columns, differences, cell diffs, only-in-A/B, duplicates)
- **Edit rules and re-run** reuses the uploaded files, so you can tighten / relax tolerances quickly

**Drill-down (two levels).** Tick *Add a drill-down level*, upload the Level 2 files (e.g. trades) and link the
Level 1 key (e.g. `portfolio_id`) to a Level 2 column. Each Level 1 row then shows how many Level 2 rows it has on
each side and how many have issues; click it to see just that portfolio's trade differences (with RWA/PSE totals
for that portfolio). Level 2 can also be viewed as a whole or grouped by portfolio. Trades that moved portfolio are flagged.

## Scaling to large feeds (10M+ rows)

The diff engine (`com.recon.engine`) has no Spring dependency and never holds a whole feed in memory:

1. both files are streamed once and **hash-partitioned by primary key** into binary partition files on disk
   (`recon.engine.partition-target-mb`, default 32 MB of input per partition);
2. partitions are diffed **in parallel** (one partition in memory per thread);
3. partial results are merged: counts, column stats and totals are exact; detail rows are kept up to
   `recon.engine.max-detail-rows` (default 1,000,000 per category) and a heap budget
   (`recon.engine.detail-memory-fraction`, 25% of heap). Rows with differences that are **not kept** cannot be
   reviewed row by row: they count as unexplained (UI, sign-off, Excel, CLI `FAIL_TRUNCATED`) unless the whole dataset
   is reviewed, and the UI says so.

Measured on a 4-core container: 2,000,000 vs 1,998,000 rows (13 columns, 190 MB each) in **14 s**.
10M rows is roughly linear (about a minute on 4 cores, faster with more).

The UI/API only talk to the engine through `DiffRunner` (today `LocalDiffRunner`, same JVM). To split it out later:
- put feed files on shared storage (S3 / NFS) instead of local uploads (`recon.input-root` already lets you point
  at server-side files instead of uploading them);
- add a `RemoteDiffRunner` that sends the `DiffRequest` to a separate diff service and reads back the `DiffResult`;
- because work is already split by key hash, partitions can be spread across several worker nodes
  (each node diffs its partitions, the coordinator merges), so one 60 GB node is not the limit.
  For very large feeds the same partition-and-merge plan maps directly onto Spark if you prefer that route.

See **docs/SIZING.md** for measured throughput and ECS / pod sizing.

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `recon.work-dir` | `./recon-data` | uploads, temp partitions, saved feed definitions |
| `recon.input-root` | (off) | allow using files already on the server under this folder |
| `recon.engine.partition-target-mb` | 32 | input size per partition |
| `recon.engine.threads` | 0 (auto) | diff threads |
| `recon.engine.max-detail-rows` | 1000000 | detail rows kept per category |
| `recon.engine.max-equal-rows` | 200000 | fully matching rows kept for the "all keys" view |
| `recon.engine.detail-memory-fraction` | 0.25 | heap share for kept detail rows per feed (wide feeds hit this first) |
| `recon.max-concurrent-jobs` | 2 | reconciliations running at once per server; more wait as QUEUED |
| `recon.node-id` | host + work dir | stable server id: jobs it left QUEUED / RUNNING are recovered at its restart |
| `recon.job-stale-seconds` | 120 | a job whose server has not written its status for this long is recorded as interrupted |
| `recon.max-jobs` | 20 | reconciliations whose results stay loaded in memory (default for `recon.job-cache-size`) |
| `recon.result-store` | `<work-dir>/results` | where finished jobs are saved: directory (local / NAS) or `s3://bucket/prefix` |
| `recon.source-index` | `partitions` | keep key-hash partitions of the inputs for fast source-row lookups (`none` = re-read the files) |
| `recon.source-cache` | `none` | `memory`: keep a feed's source rows in memory after the first lookup |
| `recon.result-retention-days` | 0 | delete stored jobs older than this (0 = keep) |
| `recon.s3.region` / `recon.s3.endpoint` / `recon.s3.path-style` | | S3 settings; credentials from the default AWS chain |
| `recon.audit.checksums` | true | record SHA-256 of every input (uploads / S3 hashed while written) |
| `recon.signoff.four-eyes` | false | the user who ran a job cannot sign it off |
| `recon.review.cache-seconds` | 5 | annotations by other servers appear within this time |
| `recon.security.mode` | `none` | `none`, `basic` or `oidc` |
| `recon.security.users-file` / `recon.security.users[i].name|password|roles` | | basic: users (BCrypt) and roles |
| `recon.security.oidc.issuer-uri` / `jwk-set-uri` / `audience` / `roles-claim` / `user-claim` / `role-map.*` | | oidc settings |
| `recon.security.allowed-origins` | | extra origins allowed to POST/DELETE when security is on |

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the design (read / diff / save / review / on-demand linked
diffs / scale-out) and all persistence settings.

## REST API

The full contract (every parameter and response field) is in [docs/API.md](docs/API.md). Overview:

| Method | Path | |
|---|---|---|
| GET | `/api/me` | current user, roles, security mode |
| POST | `/api/uploads` (multipart `file`, `delimiter`, `sheet`) | upload a file (hashed while written), returns `uploadId`, headers, preview |
| POST | `/api/uploads/server-file` `{path}` | use a file under `recon.input-root` (symlink-safe) or `s3://bucket/key` |
| GET/POST/DELETE | `/api/feeds` | saved feed definitions |
| POST | `/api/jobs` | start a reconciliation (`ReconSetup` JSON) |
| GET | `/api/jobs` | jobs, newest first (`withSignoff=true` adds sign-off state) |
| GET | `/api/jobs/{id}` | status, who ran it, app version, input fingerprints (SHA-256), summaries with review counts |
| GET/POST | `/api/jobs/{id}/summary` | summary of a feed or scope, with `review` (unexplained rows and deltas) |
| GET/POST | `/api/jobs/{id}/rows` | rows (`tab=compare|issues|onlyA|onlyB|dups|groups`), scopes by link, second link, explicit `keys` |
| GET | `/api/jobs/{id}/row?feed=&key=` | one row with headers |
| GET/POST | `/api/jobs/{id}/explain` | root-cause drivers for a row, rows or whole feed, with reconciliation of the parent change |
| GET | `/api/jobs/{id}/impact?feed=` | changed reference rows and who uses them |
| GET | `/api/jobs/{id}/source?feed=&key=&side=` | original source row(s) |
| GET | `/api/jobs/{id}/export` | Excel report (with audit cover data) of a feed or scope |
| GET/POST | `/api/jobs/{id}/annotations` | review annotations (row, root cause, driver, feed) with history |
| GET | `/api/jobs/{id}/review` | unexplained differences per feed, sign-off state |
| GET/POST | `/api/jobs/{id}/signoff` | approve / reject (optional four-eyes) |
| DELETE | `/api/jobs/{id}` | delete a stored reconciliation |
| POST | `/api/jobs/{id}/cancel` | cancel a queued / running reconciliation (own jobs; ADMIN any) |
| POST | `/api/jobs/{id}/rerun` | run a finished / failed / cancelled reconciliation's setup again |
| GET/POST | `/api/templates`, `/api/templates/{name}`, `/{name}/versions` | versioned reconciliation templates |
| POST | `/api/templates/{name}/run` | run a template on new inputs (`{date}` placeholders) |
| GET/POST/DELETE | `/api/templates/{name}/rules` | explanation rules applied to every new run |
| GET | `/api/audit?jobId=&type=&limit=&format=csv` | append-only audit trail |
| GET | `/actuator/health`, `/actuator/info`, `/actuator/prometheus` | operations |

Feed inputs (`baseline` / `testrun` in `POST /api/jobs`) can be upload ids, server / NAS paths under
`recon.input-root`, or `s3://bucket/key`. A feed with `"onDemand": true` is diffed only for the rows a user drills
into (and for what root-cause analysis needs), not up front.

Example config is in `examples/basel_portfolio.json` and `examples/basel_trades.json` (also created as saved feeds on first start).

## Review, sign-off and templates

- **Annotate** a row, a root cause (e.g. security SEC0005), a driver from `/explain` (e.g. "trades risk-weight
  change"), a schema change (a column missing from the test run) or a whole feed as `EXPECTED`, `EXPLAINED`, `DEFECT` or `OPEN`, with a comment and ticket. History is
  kept (append-only). Every row gets an effective status (row, else driver, else root cause, else feed), and
  summaries show how many differences and how much of each number (e.g. RWA) are still **unexplained**.
- **Sign off** a run (APPROVED / REJECTED). With `recon.signoff.four-eyes=true` the person who ran it cannot
  approve it. An approved run is locked.
- **Templates** save a whole setup (feeds, rules, links, on-demand flags) with versions; run them on tonight's files
  (`{date}` placeholders in paths). An annotation can be saved as a **rule** on the template; later runs are
  annotated automatically, so only new differences remain unexplained.
- **Audit trail**: who ran what, app version, full setup, SHA-256 / size / modified time of every input, every
  annotation, sign-off, template and export, as JSON lines in the result store (`GET /api/audit`).

## CLI / CI gating

```bash
java -jar target/reconciliation-lens-0.1.0.jar --cli --template="Basel RWA" --param=date=2026-12-04 --out=out/
java -jar target/reconciliation-lens-0.1.0.jar --cli --setup=setup.json --source=trades=/data/a.csv,/data/b.csv \
     --thresholds=thresholds.json --out=out/
```
Writes `out/summary.json` (with a `verdict`) and an Excel report per feed. Exit code 0 = `MATCH`,
`ALL_DIFFERENCES_EXPLAINED` or `WITHIN_THRESHOLDS` (unexplained rows within `maxUnexplainedRows` etc.);
1 = verdicts in this order of severity: `FAIL_SCHEMA` (a compared column missing from the test run and not reviewed, unless `"allowSchemaChange": true`;
new columns only with `"allowNewColumns": false`), `FAIL_DATA_QUALITY` (duplicate keys, malformed rows, unparseable
values, unless allowed with `"allowDataQuality"`), `FAIL_TRUNCATED` (rows with differences not kept for row-level
review because of the memory cap, unless `"allowTruncated": true` or a whole-dataset review covers them),
`FAIL_UNEXPLAINED` or `FAIL_THRESHOLD`; 2 = `ERROR`. `--user` is recorded together with the OS / CI user
(`runBy` *alice (via CLI as builder)*); four-eyes treats the run as theirs too. See [docs/API.md](docs/API.md#10-cli--ci-gating).

## Security and operations

Off by default. `recon.security.mode=basic` (users and BCrypt hashes in properties or a users file;
`--hash-password=SECRET` prints a hash) or `oidc` (Bearer JWTs from your identity provider, roles from a claim).
Roles: VIEWER, ANALYST (run, annotate), APPROVER (sign-off), ADMIN (feeds, templates, delete). The UI still loads;
the API answers 401 / 403 as JSON. Actuator: `/actuator/health` (disk, result store, probes), `/actuator/info`
(version), `/actuator/prometheus`.

## Current limits
- Results are saved to the result store when a run finishes and reload after a restart or on another server
  sharing the store; uploads stay on disk in `recon-data/uploads` (put it on a NAS for several servers).
- Excel inputs are read fully (Excel itself caps at ~1M rows); use CSV/text for the big feeds.
- Security is off by default (see above); with `oidc` the bundled UI needs an auth proxy that supplies Bearer tokens.

## Licence and contributing
Licensed under the Apache License 2.0 (see `LICENSE`). Contributions welcome: see `CONTRIBUTING.md` and `SECURITY.md`.
All dependencies are open source (Spring Boot, Apache POI, Apache Commons CSV, AWS SDK for Java v2; all Apache-2.0).

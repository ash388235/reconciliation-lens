# Reconcile: baseline vs test run diff tool

Spring Boot 4 app (Java 21) with a web UI that compares a **baseline (A)** and a **test run (B)** of the same feed
and shows what changed. Built for risk / Basel regression checks: compare portfolio-level numbers
(RWA, PSE, EAD, capital) and drill down into the trades behind any portfolio that moved.

## Run it

```bash
mvn spring-boot:run                     # or: mvn package && java -jar target/reconcile-app-0.1.0.jar
```
Open http://localhost:8080 and click **Run demo** for a sample Basel portfolio + trades reconciliation.

Needs Java 21+ and Maven 3.9+. Give it heap for big feeds, e.g. `java -Xmx48g -jar target/reconcile-app-0.1.0.jar`.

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
   `recon.engine.max-detail-rows` (default 1,000,000 per category).

Measured on a 4-core container: 2,000,000 vs 1,998,000 rows (13 columns, 190 MB each) in **14 s**.
10M rows is roughly linear (about a minute on 4 cores, faster with more).

The UI/API only talk to the engine through `DiffRunner` (today `LocalDiffRunner`, same JVM). To split it out later:
- put feed files on shared storage (S3 / NFS) instead of local uploads (`recon.input-root` already lets you point
  at server-side files instead of uploading them);
- add a `RemoteDiffRunner` that sends the `DiffRequest` to a separate diff service and reads back the `DiffResult`;
- because work is already split by key hash, partitions can be spread across several worker nodes
  (each node diffs its partitions, the coordinator merges), so one 60 GB node is not the limit.
  For very large feeds the same partition-and-merge plan maps directly onto Spark if you prefer that route.

## Settings (`application.properties`)

| Property | Default | Meaning |
|---|---|---|
| `recon.work-dir` | `./recon-data` | uploads, temp partitions, saved feed definitions |
| `recon.input-root` | (off) | allow using files already on the server under this folder |
| `recon.engine.partition-target-mb` | 32 | input size per partition |
| `recon.engine.threads` | 0 (auto) | diff threads |
| `recon.engine.max-detail-rows` | 1000000 | detail rows kept per category |
| `recon.engine.max-equal-rows` | 200000 | fully matching rows kept for the "all keys" view |
| `recon.max-jobs` | 20 | reconciliations whose results stay loaded in memory (default for `recon.job-cache-size`) |
| `recon.result-store` | `<work-dir>/results` | where finished jobs are saved: directory (local / NAS) or `s3://bucket/prefix` |
| `recon.source-index` | `partitions` | keep key-hash partitions of the inputs for fast source-row lookups (`none` = re-read the files) |
| `recon.source-cache` | `none` | `memory`: keep a feed's source rows in memory after the first lookup |
| `recon.result-retention-days` | 0 | delete stored jobs older than this (0 = keep) |
| `recon.s3.region` / `recon.s3.endpoint` / `recon.s3.path-style` | | S3 settings; credentials from the default AWS chain |

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the design (read / diff / save / review / on-demand linked
diffs / scale-out) and all persistence settings.

## REST API

| Method | Path | |
|---|---|---|
| POST | `/api/uploads` (multipart `file`, `delimiter`, `sheet`) | upload a file, returns `uploadId`, headers, preview |
| POST | `/api/uploads/server-file` `{path}` | use a file under `recon.input-root` |
| GET/POST/DELETE | `/api/feeds` | saved feed definitions |
| POST | `/api/jobs` | start a reconciliation (`ReconSetup` JSON: parent/child feed configs, upload ids, link columns) |
| GET | `/api/jobs/{id}` | status and summaries |
| GET | `/api/jobs/{id}/summary?level=parent|child&group=` | summary, optionally for one drill-down group |
| GET | `/api/jobs/{id}/rows?level=&tab=compare|onlyA|onlyB|dups|groups&filter=diffs|all|equal&column=&search=&page=&size=` | rows |
| GET | `/api/jobs/{id}/export?level=&group=` | Excel report |
| GET | `/api/jobs/{id}/source?feed=&key=&side=A\|B` | full original row(s) of a key, read back from the source data |
| DELETE | `/api/jobs/{id}` | delete a stored reconciliation |

Feed inputs (`baseline` / `testrun` in `POST /api/jobs`) can be upload ids, server / NAS paths under
`recon.input-root`, or `s3://bucket/key`. A feed with `"onDemand": true` is diffed only for the rows a user drills
into (and for what root-cause analysis needs), not up front.

Example config is in `examples/basel_portfolio.json` and `examples/basel_trades.json` (also created as saved feeds on first start).

## Current limits
- Results are saved to the result store when a run finishes and reload after a restart or on another server
  sharing the store; uploads stay on disk in `recon-data/uploads` (put it on a NAS for several servers).
- Excel inputs are read fully (Excel itself caps at ~1M rows); use CSV/text for the big feeds.
- No login yet.

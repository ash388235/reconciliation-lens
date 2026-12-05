# Reconcile: architecture and scale-out design

This document describes how a reconciliation ("diff") flows through the system, phase by phase, how results are
kept so a review can be resumed later on any server, how linked (chained) diffs are pulled on demand, and how the
same design scales from one JVM to a stateless cluster that diffs feeds larger than one machine's memory.

Every section says what is **implemented now** (in this repository) and what is the **next step**.

Terms used below:

| Term | Meaning |
|---|---|
| feed | one dataset compared baseline (A) vs test run (B), e.g. portfolio, trades, collateral, securities |
| key | the columns that join A and B (`FeedConfig.keyColumns`); raw key = values joined by `\u001F` |
| link | lineage between feeds: rows of X relate to rows of Y where `X.fromColumns = Y.toColumns` |
| lookup link | a link whose `toColumns` are Y's key (trade -> collateral, collateral -> security: reference data) |
| job | one reconciliation: a `ReconSetup` (feeds + links), its status/log and one `DiffResult` per feed |
| partition | a hash bucket of rows by key; the unit of parallel and distributed work |
| result store | where finished jobs are dumped (local dir, NAS mount, S3) and reloaded from |

---

## 0. Components

```
             +--------------------------- one JVM today ----------------------------+
 browser --> | ApiController (REST)                                                 |
   (UI)      |    |                                                                 |
             |    v                                                                 |
             | JobService ---- SourceResolver ---- UploadStore (local / NAS uploads)|
             |    |   \             |  \__________ s3:// -> local spool             |
             |    |    \            |                                               |
             |    |     DiffRunner (LocalDiffRunner -> DiffEngine, no Spring)       |
             |    |                                                                 |
             |    +-- in-memory job cache (LRU) -- ReconJob -- ResultIndex          |
             |    |                                    \------ ReconGraph (drill /  |
             |    |                                            root-cause, on-demand)|
             |    +-- JobRepository -- ResultStore (LocalDirResultStore | S3)       |
             +----------------------------------------------------------------------+
```

* `com.recon.engine` is plain Java (no Spring). It reads files, partitions, diffs, merges, and can serialise a
  `DiffResult` (`DiffResultCodec`). Anything that can run Java can be a diff worker.
* `com.recon.service` owns jobs, sources, persistence, indexes, linked-feed navigation and attribution.
* The server keeps **no state that cannot be rebuilt** from the result store and the source datasets: the
  in-memory job map is a cache. That is what makes the API tier stateless.

---

## 1. Reading data (sources)

```
 ReconSetup.feeds[i].baseline / testrun   (a "source reference" string)
        |
        v
 SourceResolver.resolve(ref)
   |-- "<uuid>"                      upload id  -> <work-dir>/uploads/<uuid>_<name>   (survives restart)
   |-- "file:/nas/x.csv" or "/nas/x.csv"  must sit under recon.input-root (comma-separated allowed roots)
   |-- "s3://bucket/key.csv"         -> downloaded once to <work-dir>/spool/s3/... (re-used while size+ETag match)
        |
        v
 ResolvedSource(path, fileName, bytes, lastModified, location)  ---> fingerprint saved with the job
        |
        v
 DatasetReaders.open(path)  -> streaming RowReader (CSV / any delimiter / Excel)
```

* Files are **streamed**, never loaded whole (except Excel, which POI loads; Excel caps at ~1M rows anyway).
* The resolved location and a fingerprint (size + last-modified) of every input are stored in the job metadata,
  so later re-reads (source-row lookup, on-demand diffs) read the same dataset and can warn if it changed.
* Implemented now: upload ids, local / NAS paths under `recon.input-root`, `s3://` (AWS SDK v2, optional,
  `recon.s3.*` properties).
* Next step: stream S3 objects directly into the partitioner with ranged GETs (no spool), and read Parquet.

## 2. Diffing (larger than memory)

```
          A file                           B file
            | stream rows                    | stream rows
            v                                v
   [optional filter: keep rows whose link columns are in a value set]   (on-demand diffs, section 5)
            |                                |
            v  hash(key) mod P               v  hash(key) mod P
   a-0 a-1 ... a-(P-1)              b-0 b-1 ... b-(P-1)        binary partition files on local disk
            \______________ zip by partition ______________/
                    |            |              |
                 diff(0)      diff(1)  ...  diff(P-1)          one partition in memory per thread
                    \____________|______________/
                                 v
                          merge (exact counts, column stats, group stats, capped detail rows)
                                 v
                             DiffResult
```

* P = total input bytes / `recon.engine.partition-target-mb` (default 32 MB) so each partition fits comfortably
  in memory; peak heap ~ threads x 12 x partition size. Feed size is bounded by disk, not heap.
* Duplicate keys (`allowDuplicateKeys`) are consolidated per key inside the partition (sets / sums / averages),
  which is correct because every row of a key lands in the same partition.
* Partition files are the **source index** too (section 3): after a partition is diffed it is gzip'd into the
  result store instead of deleted (`recon.source-index=partitions`).
* Detail rows are capped (`recon.engine.max-detail-rows`, default 1M per category, and the heap budget
  `recon.engine.detail-memory-fraction`); counts and totals stay exact. Rows with differences that were not kept
  count as unexplained everywhere (review counts = exact counts minus reviewed kept rows; unexplained amount = exact
  total change minus the change of reviewed kept rows) unless a FEED review covers the whole dataset; CLI
  `FAIL_TRUNCATED` unless `allowTruncated`.

### 2.1 Scale-out beyond one node (next step; the seams exist)

Partitions are independent, so the same three steps distribute with object storage as the shared medium:

```
                         +--------------------+
   POST /api/jobs  --->  |  coordinator       |  (any API node; stateless, job state in the store)
                         +--------------------+
                           | 1. split inputs into byte ranges (CSV: split on newline after offset)
                           v
           +---------------+---------------+--------------- ...  map tasks (N workers)
           | worker: read range, hash rows by key, write P partition files per side to
           |         s3://store/<job>/<feed>/parts/m<task>-{a,b}-<p>.bin.gz
           +---------------+---------------+
                           | 2. barrier: all map tasks done (task manifest in the store)
                           v
           +---------------+---------------+--------------- ...  reduce tasks (one per partition)
           | worker: read every m*-a-p / m*-b-p, diff partition p, write
           |         s3://store/<job>/<feed>/partials/p<p>.diff.gz  (DiffResultCodec)
           +---------------+---------------+
                           | 3. coordinator merges partials -> results/<feed>.diff.gz, writes job.json
                           v
                     job DONE (any API node can now serve it)
```

* Work unit = partition; a failed task is simply re-run (outputs are written under a temp name and renamed /
  overwritten, so retries are idempotent). The coordinator only tracks a task manifest in the store.
* A 10M-row feed at ~200 bytes/row is ~2 GB per side: about 64 partitions; with 8 workers x 4 threads it is a
  few seconds of diff after the map phase. A 1B-row feed needs only more partitions and workers, never a bigger node.
* Implemented now: the engine API (`DiffRequest` -> `DiffResult`), `DiffRunner` seam, binary partition format,
  `DiffResultCodec` (what workers would ship back), `DiffEngine.partitionOf(key, P)` (stable `String.hashCode`).
* Next step: `RemoteDiffRunner` + worker service (Spring Boot app with only `com.recon.engine`, or Kubernetes
  Jobs / AWS Batch); merge step reading partials (the `Merger` already merges partials in memory).
  For very large estates the same map/reduce plan maps onto Spark (`repartition(key)` + `mapPartitions`).

## 3. Saving results (result store)

When a feed finishes, everything needed to serve the review later is written to the result store:

```
 <recon.result-store>/                    local dir, NAS mount, or s3://bucket/prefix
   <jobId>/
     job.json                 setup (feeds, column rules, links), status, message, error, log, created,
                              finished, heartbeat, per-feed status, resolved sources + fingerprints,
                              engine partition count per feed, on-demand coverage
     results/<feedId>.diff.gz DiffResult in DiffResultCodec format (versioned binary, gzip):
                              counts, column stats, totals, group stats, detail rows (keys, compared values,
                              group values), only-in-A/B full rows, duplicate keys
     src/<feedId>/a-<p>.bin.gz key-hash partition files of the raw inputs (all columns, incl. ignored ones)
     src/<feedId>/b-<p>.bin.gz used for source-row lookup; absent when recon.source-index=none
```

* Write order makes the job atomic: results and source partitions first, `job.json` with `status=DONE` last.
  Local writes go to a temp file then an atomic rename. A reader that sees `DONE` sees complete results.
* Size (measured, section 8): a 1M-trade job stores 34 MB of results and a 109 MB source index for 313 MB of
  input; it reloads in ~2 s. The codec writes/reads 300k detail rows of 12 columns in ~1 s each.
* Implemented now: `ResultStore` interface (`LocalDirResultStore`, `S3ResultStore`), `JobRepository`
  (meta JSON + codec), `DiffResultCodec`, source partitions, on-demand partial results persisted as they grow.

### Retention

* `recon.result-retention-days` (0 = keep forever): a daily sweep deletes job folders whose `finished` is older.
  With S3, prefer a bucket lifecycle rule on the prefix (cheaper, no API node involvement).
* Uploads under `<work-dir>/uploads` are not swept automatically (a job may still need them for source lookups);
  next step: reference counting from job metadata.

## 4. Serving a review later (reload)

```
 GET /api/jobs/{id}/...
     |
     v
 JobService.get(id)
     |-- in LRU cache (recon.job-cache-size)? ---------------------> ReconJob
     |-- else JobRepository.load(id): read job.json only ----------> ReconJob (results lazily loaded)
                                                                      |
 ReconJob.result(feed) -- not loaded? -> read results/<feed>.diff.gz  |
 ReconJob.index(feed)  -- ResultIndex built lazily (by key, by group) |
                                                                      v
                                            summary / rows / explain / impact / export
 GET /api/jobs/{id}/source?feed=&key=&side=  (full original row)
     |-- recon.source-cache=memory and loaded? -> in-memory map (key -> rows)
     |-- source index present? -> read ONE partition: src/<feed>/<side>-<partitionOf(key)>.bin.gz
     |-- else -> stream the original dataset (SourceResolver) and pick the key's rows
```

* Any API node can serve any job: the cache is per node and only an optimisation. Put a load balancer in front;
  sticky sessions by job id improve cache hit rate but are not required.
* Running jobs live on the node that runs them; `job.json` is written at start and its `heartbeat` refreshed while
  running, so other nodes show progress, and a job whose heartbeat is stale (node died) is recorded as FAILED
  ("Interrupted … — run again") instead of RUNNING forever. At startup a node (stable id `recon.node-id`, lock on
  `<work-dir>/node.lock`) re-queues the QUEUED jobs it (or a dead node) left behind when their inputs still exist,
  records interrupted RUNNING ones as FAILED (UI: **Run again**), and removes orphan scratch in `<work-dir>/tmp`.
  Queued / running jobs can be cancelled (`POST /api/jobs/{id}/cancel`, status CANCELLED).
* `GET /api/jobs` lists jobs from the store (metadata only), merged with jobs running in this node.
* Implemented now: all of the above.
* Next step: a small metadata DB (Postgres/DynamoDB) for job listing/search once there are thousands of jobs
  (today: directory listing of `job.json`, newest first, capped at `recon.job-list-limit`).

## 5. Connected data and on-demand (chained) diffs

Links make a lineage graph, e.g.

```
 portfolio --(portfolio_id)--> trades --(collateral_id)--> collateral --(security_id)--> securities
                                  \--(account_id)--> accounts        \--(ccy)--> fx_rates
```

A feed can be diffed up front, or marked `"onDemand": true` in the `ReconSetup` (typical for big trade files
and wide reference data). An on-demand feed is not diffed when the job runs; it is diffed **only for the data
points somebody drills into**:

```
 user opens portfolio P003 (DIFF: rwa +2.8M)
    |  drill: link portfolio->trades, group=P003
    v
 trades is onDemand? -- covered(P003)? yes -> reuse stored partial result
    | no
    v
 DiffEngine.run(filter: portfolio_id in {P003, ...already covered values})   (pass 1 collects keys of matching rows
    |                                                                        on either side, pass 2 diffs exactly
    v                                                                        those keys, so moved rows are kept)
 merge -> results/trades.diff.gz + coverage in job.json  (the next node reloads it)
    |
 trades with differences -> follow lookup links the user picks (collateral, securities, accounts, fx...)
    |   values = collateral_id of the changed trades  (batched per hop, one diff per hop, not per row)
    v
 collateral onDemand? -> diff only those collateral ids (filter on key: single pass) -> ... -> securities
    |
    v
 explain(): bucket every changed trade by its deepest changed reference row:
   "SEC0005 price 101.2 -> 93.1 (via collateral COL0005, COL0010) -> trades changed: ead, rwa   +1.2M rwa"
```

* Filter = list of (columns, values). Rows match if any filter matches. If every filter is on the key columns the
  engine needs one pass; otherwise two passes (keys first) so a trade that moved portfolio is still compared.
* Coverage per on-demand feed: `{columns -> values already diffed}`. A request for values not yet covered re-runs
  the filtered diff for the union, replaces the stored partial result, and persists it. Results never double count.
* Responses for on-demand feeds carry `"onDemand": true` and `"diffedValues"`; row link stats for an on-demand
  feed that has not been diffed for that row carry `"diffed": false` and null counts (the UI shows "diff on drill").
* Attribution (`ReconGraph.explain` / `impact` / `usedBy`) pre-fetches on-demand rows level by level before
  walking the graph, so a chain of N hops costs at most N filtered diffs.
* Cost: a filtered diff still scans the whole on-demand source once per new value set (I/O bound, ~1-2 s per GB).
  Next step: on first on-demand use, keep the key-hash partition files of that feed (the source index), so later
  key-filtered diffs only read the partitions that hold the requested keys (lookup links become O(partition)).

## 6. Statelessness and failure handling

| Concern | Now | Next |
|---|---|---|
| API node restart | jobs reload from the store; uploads re-found on disk | uploads dir on NAS/S3 for multi-node |
| node dies mid-job | heartbeat goes stale -> FAILED "interrupted — run again" (persisted); QUEUED jobs re-queued at restart | coordinator re-queues running jobs from their setup |
| worker dies mid-partition | (single JVM) job fails with the error | task retried; idempotent outputs |
| store write fails | job FAILED with the error; partial files not visible (no DONE meta) | retries with backoff |
| source changed after the run | lookup warns `sourceChanged: true` | keep a copy / version id (S3 versioning) |
| corrupt / old result file | codec has magic + version; load error surfaces as 500 with message | migration on read |
| two nodes drill the same job | before an on-demand diff a node merges the coverage another node stored; results stay one union (last writer wins, nothing double counted) | conditional writes (S3 `If-Match`) to avoid repeated work |
| memory pressure | LRU of loaded jobs; detail-row caps; partition size bounds heap | off-heap / mmap'd result columns |

Security notes: server-side paths are restricted to `recon.input-root`; S3 credentials come from the default AWS
credential chain (env, profile, instance/pod role), never from config files in this repo.

## 7. Configuration (persistence and sources)

| Property | Default | Meaning |
|---|---|---|
| `recon.result-store` | `${recon.work-dir}/results` | local/NAS directory or `s3://bucket/prefix` |
| `recon.job-cache-size` | `${recon.max-jobs}` (20) | jobs kept loaded in memory (LRU) |
| `recon.job-list-limit` | 500 | jobs returned by `GET /api/jobs` |
| `recon.result-retention-days` | 0 | delete stored jobs older than this (0 = never) |
| `recon.source-index` | `partitions` | keep key-hash partitions for fast source lookups, or `none` (rescan sources) |
| `recon.source-cache` | `none` | `memory`: load a feed's source rows into memory on first lookup |
| `recon.input-root` | (off) | comma-separated roots allowed for server-side / NAS paths |
| `recon.s3.region` | (SDK default) | AWS region for `s3://` sources and the S3 result store |
| `recon.s3.endpoint` | (AWS) | custom endpoint (MinIO, LocalStack, on-prem S3) |
| `recon.s3.path-style` | false | path-style addressing (MinIO etc.) |
| `recon.job-stale-seconds` | 120 | a running job not re-written for this long is recorded as interrupted |
| `recon.max-concurrent-jobs` | 2 | jobs running at once per node (others QUEUED) |
| `recon.node-id` | host + work dir hash | stable node id used to recover this node's jobs after a restart |

## 8. Measured (4-core container, `-Xmx6g`, local result store)

Demo lineage generated with `tools/generate_demo_data.py /tmp/big --trades 1000000 --portfolios 40`
(1M trades / 313 MB, 143k collateral, 40k securities), feeds given as NAS-style paths under `recon.input-root`.

| Step | Time |
|---|---|
| full job, 4 feeds (partition, diff, save results + source index) | 17 s (trades: 2.4 s + 2.2 s partitioning, ~10 s diff + save) |
| same setup with trades/collateral/securities on demand | 0.1 s (headers only) |
| first drill into one portfolio (25k trades) on the on-demand job: filtered diff of trades (2 passes over 313 MB), then 4,065 collateral and 3,913 securities, full root-cause explain | 7.2 s |
| same drill again (cached) | 0.07 s |
| explain of that portfolio on the fully diffed job | 0.25 s |
| root causes / reconciliation of the on-demand job vs the full job | identical (also asserted by `PersistenceAndOnDemandTest` on the small demo) |
| source-row lookup (one partition of ~16 MB gzip read) | 0.11-0.16 s |
| after a restart: job list / open job (reload 4 results, 34 MB) / explain / on-demand explain | 0.23 s / 2.3 s / 0.24 s / 0.46 s |

The S3 path (sources `s3://...`, result store `s3://bucket/prefix`) was exercised end to end against an
S3-compatible endpoint (moto), including a second server instance with an empty local disk reopening the job,
running further on-demand diffs from the S3 sources and serving source rows from S3.

## 9. API added for this design

| Method | Path | |
|---|---|---|
| GET | `/api/jobs/{id}/source?feed=&key=&side=A\|B` | full original row(s) of a key: `headers`, `row`, `rows`, `found`, `source` (`index` / `dataset` / `memory`), `location`, `sourceChanged` (dataset re-reads only) |
| DELETE | `/api/jobs/{id}` | delete a finished job from memory and the result store |
| POST | `/api/uploads/server-file` `{path}` | now also accepts `s3://bucket/key` (spooled, previewed, returns an `uploadId`) |
| POST | `/api/jobs` | feeds may set `"onDemand": true`; `baseline`/`testrun` may be upload ids, NAS paths or `s3://` URIs |

Additive response fields (existing shapes unchanged): feeds of `GET /api/jobs[/{id}]` carry `onDemand`,
`diffedValues` (`[{columns, values}]`), `diffedCount`, and status `ON_DEMAND` until first drilled into;
`summary`, `rows`, `explain` (top level and per link) carry the same fields for on-demand feeds; row `links`
entries to an on-demand feed not yet diffed for that row have `"diffed": false` and `rowsA`/`rowsB`/`issues` = null.

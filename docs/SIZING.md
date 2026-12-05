# Sizing guide

How big a feed one server / container can diff, and what to give it. **Measured** rows come from runs on a
4 vCPU / 15 GB Linux container (Java 21); everything else is an **estimate** extrapolated from them.

## Measured

| Test | Input | Result |
|---|---|---|
| Engine only, 10M vs 10M trades (18 columns, pipe-delimited) | 1.6 GB per side | **110 s** on 4 threads with `-Xmx4g` (peak RSS 4.3 GB); **115 s** with `-Xmx2g` (peak RSS 2.2 GB) |
| Full app, same 10M feed, from server paths (diff + save results + source-row index) | 1.6 GB per side | **92 s** end to end, results 862 MB on disk |
| Same job, UI/API after it finished | | summary 0.16 s, grid page 0.05 s, sort by biggest RWA change 0.17 s, source-row lookup 0.02 s, reopen after restart 1.8 s |
| Full app, 4 linked feeds (1M trades, 143k collateral, 40k securities) | 313 MB trades | 17–23 s end to end, peak RSS ~2.4 GB |

Key facts behind the numbers:
- **Memory does not grow with file size.** Inputs are hash-partitioned to disk (`recon.engine.partition-target-mb`,
  default 32 MB) and one partition per thread is held in memory. 2 GB of heap was enough for 10M rows.
  Memory grows with the **number of differences kept** for review (up to `recon.engine.max-detail-rows`,
  1M per category by default, roughly 1–2 GB of heap when full).
- **Time is CPU-bound** and roughly linear in input bytes. Rules of thumb, all **per vCPU and per side** (rows of
  the baseline; the test run is read alongside):
  - narrow: 10M × 18 columns on 4 vCPU took 110 s (engine) → 10M / 110 s / 4 ≈ **22.7k rows/s per vCPU per side**
    (1.6 GB / 110 s / 4 ≈ 3.6 MB/s of input per vCPU per side);
  - wide: 1M × 1000 columns on 4 vCPU took 224 s (engine) → 1M / 224 s / 4 ≈ **1.1k rows/s per vCPU per side**
    (9.7 GB / 224 s / 4 ≈ 10.8 MB/s of input per vCPU per side).
  So estimate time ≈ rows per side / (rate × vCPU), e.g. 50M narrow rows on 8 vCPU ≈ 50M / (22.7k × 8) ≈ 4.6 min.
- **Disk:** scratch partitions ≈ 1× input size during the run; saved results + source-row index ≈ 0.25–0.5× input
  (set `recon.source-index=none` to skip the index if you don't need full-row lookups).

## Wide feeds (100-column portfolio, 1000-column trades)

Measured on 4 vCPU, synthetic data: 1% of rows changed in one column, 0.5% removed and 0.5% added; ~75% numeric,
25% text, 10% dates; numeric tolerance 0.01. Generator: `tools/WideGen.java`.

| Test | Input per side | Heap (`-Xmx`) | Result |
|---|---|---|---|
| Portfolio, 1M rows × 100 columns | 0.97 GB | 12 GB | **48 s** end to end (engine 34 s), 19.6k differing rows, all kept |
| Portfolio, same | 0.97 GB | 2 GB | completes; fewer equal rows kept for side-by-side view |
| Trades, 1M rows × 1000 columns | **9.7 GB** | 12 GB (16 GB task) | **5.2 min** end to end (engine 3.7 min); peak scratch disk +24 GB; all 20.2k differing rows kept |
| Trades, same | 9.7 GB | 5 GB (8 GB task) | **5.2 min**; completes; 9.3k of 20.2k differing rows kept in memory (counts/totals exact) |

What width changes:
- **Memory per kept row** grows with columns: a kept 1000-column row costs ~100 KB of heap (both sides), 50–100×
  an 18-column row. The engine now sizes how many detail rows it keeps from the heap
  (`recon.engine.detail-memory-fraction`, default 25% of heap per feed) instead of a fixed row count, so a wide
  feed can't run the task out of memory. Counts, totals and per-column statistics are always exact; rows beyond the
  cap still show in counts and can be looked up from the source.
- **Rows not kept are unexplained.** A row with differences that was not kept cannot be reviewed row by row (nor
  matched by template rules), so it counts as **unexplained** in the review bar, the sign-off dialog, the Excel Summary
  and `summary.json`, and the CLI fails with **`FAIL_TRUNCATED`** unless the thresholds say `{"allowTruncated": true}`
  or the whole dataset is reviewed (FEED review). The overview and dataset page show a notice *N of M rows with issues
  are not kept for row-level review (memory cap)*. For wide feeds with many breaks, **size the task so they fit**: a
  32 GB task keeps ~45k differing 1000-column rows, or raise `recon.engine.detail-memory-fraction` (e.g. 0.4) when the
  task runs one job at a time.
- **Partition memory does not grow with width**: partitions are sized in bytes (32 MB), so peak heap for the diff
  itself is the same as for narrow feeds.
- **Loaded-job cache** is now memory-aware (`recon.job-cache-memory-fraction`, default 50% of heap): wide jobs are
  unloaded sooner and reload from the store when opened.
- **Disk** is the real limit: scratch ≈ 1.25 × (A + B) during the run, plus the source-row index (gzip'd
  partitions, ≈ 0.3–0.5 × input) in the result store unless `recon.source-index=none`.

### Sizing on the standard 4 vCPU / 16 GB task (`-XX:MaxRAMPercentage=75` → 12 GB heap)

| Feed | Input per side | Fits on 4 vCPU / 16 GB? | Time (4 vCPU) | Scratch disk | Detail rows kept in memory |
|---|---|---|---|---|---|
| Portfolio 10k × 100 cols | ~10 MB | yes | seconds | < 1 GB | all |
| Portfolio 1M × 100 cols | ~1 GB | yes (**measured**) | ~50 s | ~3 GB | ~220k |
| Trades 1M × 1000 cols | ~9.7 GB | yes (**measured**) | ~5 min | ~25 GB | ~22k |
| Trades 10M × 1000 cols | ~97 GB | yes for memory (est.) | ~45–55 min (est.) | ~250 GB → **needs an attached EBS volume** (Fargate ephemeral max is 200 GB) | ~22k |
| Same on 4 vCPU / 32 GB | ~97 GB | yes (est.) | same time (CPU-bound) | ~250 GB | ~45k |

So 32 GB does **not** make a wide job faster; it only keeps more differing rows in memory for the side-by-side grid
and lets more jobs stay loaded. Time scales with vCPU (and with a helper pod, later). Use 32 GB when a wide feed is
expected to have more than ~20k differing rows that people want to scroll through, or when several large jobs run
on one task at once (each running job takes up to 25% of heap for its kept rows).

## Recommended ECS task / pod sizes (per reconciliation job)

| Rows per side | Input per side (~18 cols) | vCPU / memory | Ephemeral / scratch disk | Expected time per feed |
|---|---|---|---|---|
| up to 1M | ~160 MB | 2 vCPU / 4 GB | 5 GB | ~20 s (est.) |
| 10M | ~1.6 GB | 4 vCPU / 8 GB | 10 GB | **~1.5 min (measured)** |
| 50M | ~8 GB | 8 vCPU / 16 GB | 30 GB | ~4–5 min (est.) |
| 100M | ~16 GB | 16 vCPU / 32 GB | 60 GB | ~5–8 min (est.) |
| 500M | ~80 GB | 16 vCPU / 64 GB | 200 GB (Fargate max) | ~30–45 min (est.) |

Set the JVM to use the container's memory: `JAVA_OPTS=-XX:MaxRAMPercentage=75` (already the Docker default).

**How many tasks/pods:** results live in S3 (`recon.result-store=s3://...`), so every task is stateless and any task can
serve any job's review. Plan:
- **2 tasks minimum** behind the load balancer for availability (UI/API).
- Each task runs up to `recon.max-concurrent-jobs` jobs at once (default **2**; others wait as QUEUED). Each running
  job may use up to `detail-memory-fraction` (25%) of heap for its kept rows, so raise it only with heap to spare, or
  set it to 1 on a task that must give one wide job all its memory. Add one task per 2 concurrent large reconciliations
  (e.g. a nightly batch of 6 feeds of 10M rows in parallel → 3–4 tasks of 4 vCPU / 8 GB; sequentially they take ~10 min on one).
- One job (one feed pair) currently runs on **one** task. The ceiling is the biggest task you can give it:
  on Fargate (16 vCPU, 120 GB memory, 200 GB ephemeral storage) that is roughly **500M rows per side** (est.).
  Beyond that, use ECS on EC2 / a Unix server with larger local disk, or the planned multi-worker mode
  (partitions spread across tasks; see docs/ARCHITECTURE.md "Scale-out").

## Restarts and task death

A job interrupted by a restart, a redeploy or a killed task never stays RUNNING / QUEUED: at startup the server
re-queues the QUEUED jobs it left (inputs still present) and records RUNNING ones as FAILED *Interrupted (server
restarted) — run again* (one click **Run again** in the UI, or `POST /api/jobs/{id}/rerun`); jobs of a task that died
are recorded the same way once their heartbeat is older than `recon.job-stale-seconds` (120 s). Orphan partition
scratch in `<work-dir>/tmp` is deleted at startup. Give each task its own work dir (the server locks
`<work-dir>/node.lock`); set `recon.node-id` if the host name changes on every start and the work dir is persistent.
Queued / running jobs can be cancelled from the run page (own jobs; ADMIN any).

## Tuning
- More cores → faster, nearly linear until disk I/O saturates (use gp3/NVMe for the work dir).
- `recon.engine.threads` (0 = auto) and `recon.engine.partition-target-mb` (raise to 64–128 MB on big-memory hosts).
- Linked reference feeds can be `onDemand` so only the rows you drill into are diffed.

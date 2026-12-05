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
- **Time is CPU-bound** and roughly linear in rows × columns: about 100k rows/s per vCPU for an 18-column feed.
- **Disk:** scratch partitions ≈ 1× input size during the run; saved results + source-row index ≈ 0.25–0.5× input
  (set `recon.source-index=none` to skip the index if you don't need full-row lookups).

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
- Each task runs up to 2 jobs at once. Add one task per 2 concurrent large reconciliations
  (e.g. a nightly batch of 6 feeds of 10M rows in parallel → 3–4 tasks of 4 vCPU / 8 GB; sequentially they take ~10 min on one).
- One job (one feed pair) currently runs on **one** task. The ceiling is the biggest task you can give it:
  on Fargate (16 vCPU, 120 GB memory, 200 GB ephemeral storage) that is roughly **500M rows per side** (est.).
  Beyond that, use ECS on EC2 / a Unix server with larger local disk, or the planned multi-worker mode
  (partitions spread across tasks; see docs/ARCHITECTURE.md "Scale-out").

## Tuning
- More cores → faster, nearly linear until disk I/O saturates (use gp3/NVMe for the work dir).
- `recon.engine.threads` (0 = auto) and `recon.engine.partition-target-mb` (raise to 64–128 MB on big-memory hosts).
- Linked reference feeds can be `onDemand` so only the rows you drill into are diffed.

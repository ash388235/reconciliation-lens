package com.recon.engine;

/** Tuning knobs for the diff engine. */
public class EngineSettings {
    /** Target input bytes (A+B) per hash partition. One partition is diffed in memory by one thread. */
    public long partitionTargetBytes = 32L * 1024 * 1024;
    /** Worker threads; 0 = auto. */
    public int threads = 0;
    /** Max kept detail rows per category; counts are always exact. */
    public int maxDetailRows = 1_000_000;
    /** Max kept fully-matching rows (for the side-by-side view). */
    public int maxEqualRows = 200_000;
    /**
     * Heap share for kept detail rows of one feed (side-by-side values). Wide feeds (hundreds of columns) hit this
     * long before the row caps: the engine then keeps fewer rows (counts, totals and column stats stay exact, and
     * every row can still be fetched from the source). 0 disables the budget.
     */
    public double detailMemoryFraction = 0.25;
    /** Absolute budget in bytes for kept detail rows; overrides detailMemoryFraction when &gt; 0. */
    public long detailMemoryBytes = 0;

    public long detailBudgetBytes() {
        if (detailMemoryBytes > 0) return detailMemoryBytes;
        if (detailMemoryFraction <= 0) return Long.MAX_VALUE;
        return (long) (Runtime.getRuntime().maxMemory() * detailMemoryFraction);
    }

    public int effectiveThreads() {
        if (threads > 0) return threads;
        int cores = Runtime.getRuntime().availableProcessors();
        // rough: a partition of N bytes needs ~12N of heap while being diffed
        long perPartition = Math.max(1, partitionTargetBytes * 12);
        int byHeap = (int) Math.max(1, Runtime.getRuntime().maxMemory() / 2 / perPartition);
        return Math.max(1, Math.min(cores, byHeap));
    }
}

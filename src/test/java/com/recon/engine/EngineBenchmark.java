package com.recon.engine;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Manual throughput benchmark (not a unit test). Generate data first, e.g.
 *   python3 tools/generate_demo_data.py --trades 1000000 /tmp/bench-data
 * then run: java -cp target/classes:target/test-classes:$(deps) com.recon.engine.EngineBenchmark /tmp/bench-data [runs]
 */
public final class EngineBenchmark {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args.length > 0 ? args[0] : "/tmp/bench-data");
        int runs = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int threads = args.length > 2 ? Integer.parseInt(args[2]) : 0;
        FeedConfig f = new FeedConfig();
        f.name = "basel_trades";
        f.delimiter = "|";
        f.keyColumns = new ArrayList<>(List.of("trade_id"));
        f.ignoreColumns = new ArrayList<>(List.of("load_ts"));
        ColumnRule notional = ColumnRule.of(ColumnRule.Type.NUMERIC);
        notional.ignoreDecimals = true;
        f.columns.put("notional", notional);
        for (String c : List.of("mtm", "addon", "pse", "collateral_value", "ead", "rwa")) {
            ColumnRule r = ColumnRule.of(ColumnRule.Type.NUMERIC);
            r.tolerance = 0.01;
            f.columns.put(c, r);
        }
        f.columns.put("risk_weight_pct", ColumnRule.of(ColumnRule.Type.NUMERIC));
        ColumnRule rating = ColumnRule.of(ColumnRule.Type.TEXT);
        rating.caseInsensitive = true;
        f.columns.put("cpty_rating", rating);
        Path work = Files.createTempDirectory("bench-");
        for (int i = 0; i < runs; i++) {
            DiffRequest r = new DiffRequest();
            r.config = f;
            r.baseline = dir.resolve("trades_baseline.txt");
            r.baselineName = "trades_baseline.txt";
            r.testrun = dir.resolve("trades_testrun.txt");
            r.testrunName = "trades_testrun.txt";
            r.workDir = work;
            r.groupings.put("portfolio", List.of("portfolio_id"));
            r.settings.threads = threads;
            long t0 = System.nanoTime();
            DiffResult res = new DiffEngine().run(r);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            System.out.printf("run %d: %d ms  rowsA=%d rowsB=%d matched=%d withDiffs=%d cells=%d parts=%d threads=%d%n",
                    i, ms, res.rowsA, res.rowsB, res.matchedKeys, res.matchedWithDiffs, res.cellDiffs, res.partitions, res.threads);
        }
    }
}

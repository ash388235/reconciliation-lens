package com.recon.service;

import com.recon.store.LocalDirResultStore;
import com.recon.store.S3Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Service-level tests on the Basel demo data (portfolio -> trades -> collateral -> securities):
 * results survive a "restart" (a second, fresh service on the same result store), source rows can be read back,
 * and on-demand linked feeds give the same drill-down and root causes as feeds diffed up front.
 */
class PersistenceAndOnDemandTest {
    @TempDir Path tmp;
    private final List<JobService> services = new ArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();

    /** One "server": its own in-memory state, sharing work dir (uploads) and result store with the others. */
    private record Node(JobService jobs, SourceLookup lookup, UploadStore uploads, FeedStore feeds) {}

    private Node node(String sourceIndex, String sourceCache) throws Exception {
        String work = tmp.resolve("work").toString();
        UploadStore uploads = new UploadStore(work, "");
        S3Access s3 = new S3Access("", "", false);
        SourceResolver resolver = new SourceResolver(uploads, s3, work);
        JobRepository repo = new JobRepository(new LocalDirResultStore(tmp.resolve("store")), json);
        JobService js = new JobService(new LocalDiffRunner(), uploads, resolver, repo, work,
                32, 2, 1_000_000, 200_000, 0.25, 20, 5, 0.5, 500, sourceIndex, 120, 0);
        services.add(js);
        return new Node(js, new SourceLookup(repo, resolver, sourceCache), uploads, new FeedStore(work, json));
    }

    @AfterEach
    void stop() { services.forEach(JobService::stop); }

    private static ReconJob await(JobService js, String id) throws InterruptedException {
        for (int i = 0; i < 600; i++) {
            ReconJob j = js.get(id);
            if (j.status == ReconJob.Status.DONE) return j;
            if (j.status == ReconJob.Status.FAILED) fail("job failed: " + j.error);
            Thread.sleep(50);
        }
        fail("job did not finish");
        return null;
    }

    private ReconSetup demo(Node n, boolean onDemand) throws Exception {
        ReconSetup s = new DemoData(n.uploads(), n.feeds()).setup();
        if (onDemand) for (ReconSetup.Feed f : s.feeds) if (!f.id.equals("portfolio")) f.onDemand = true;
        return s;
    }

    @Test
    void resultsSurviveRestartAndReloadLazily() throws Exception {
        Node n1 = node("partitions", "none");
        ReconJob j1 = await(n1.jobs(), n1.jobs().submit(demo(n1, false)).id);
        Map<String, Object> explain1 = strip(new ReconGraph(j1).explain("portfolio", null, "rwa"));
        Map<String, Object> sum1 = ResultViews.summary(j1.index("trades"), ResultViews.Scope.ALL);

        Node n2 = node("partitions", "none");                       // a fresh server on the same store
        assertTrue(n2.jobs().list().stream().anyMatch(j -> j.id.equals(j1.id)));
        ReconJob j2 = n2.jobs().get(j1.id);
        assertNotSame(j1, j2);
        assertEquals(ReconJob.Status.DONE, j2.status);
        assertTrue(j2.results.isEmpty(), "results load lazily");
        assertEquals("DIFF", j2.feedStatus("portfolio"));
        assertEquals(j1.logCopy(), j2.logCopy());
        assertEquals(sum1, ResultViews.summary(j2.index("trades"), ResultViews.Scope.ALL));
        assertEquals(explain1, strip(new ReconGraph(j2).explain("portfolio", null, "rwa")));
        assertEquals(4, j2.results.size(), "explain walked all linked feeds");

        j2.unload();
        assertTrue(j2.results.isEmpty());
        assertEquals(sum1, ResultViews.summary(j2.index("trades"), ResultViews.Scope.ALL));

        n2.jobs().delete(j1.id);
        assertThrows(NoSuchElementException.class, () -> node("partitions", "none").jobs().get(j1.id));
    }

    private static List<String> header(Path f, String delim) throws Exception {
        try (BufferedReader r = Files.newBufferedReader(f)) { return List.of(r.readLine().split(java.util.regex.Pattern.quote(delim), -1)); }
    }

    private static String[] sourceRow(Path f, String delim, String key) throws Exception {
        try (BufferedReader r = Files.newBufferedReader(f)) {
            String line;
            while ((line = r.readLine()) != null)
                if (line.startsWith(key + delim)) return line.split(java.util.regex.Pattern.quote(delim), -1);
        }
        return null;
    }

    @Test
    void sourceRowLookupReadsFullOriginalRows() throws Exception {
        for (String[] mode : new String[][]{{"partitions", "none", "index"}, {"none", "none", "dataset"}, {"partitions", "memory", "memory"}}) {
            Node n1 = node(mode[0], "none");
            ReconJob j1 = await(n1.jobs(), n1.jobs().submit(demo(n1, false)).id);
            Node n2 = node(mode[0], mode[1]);
            ReconJob j = n2.jobs().get(j1.id);
            Path tradesB = n2.uploads().get(j.setup.feed("trades").testrun).path();
            String key = ((String[]) j.index("trades").all().get(0).keyValues())[0];

            Map<String, Object> m = n2.lookup().lookup(j, "trades", key, "B");
            assertEquals(mode[2], m.get("source"), "mode " + Arrays.toString(mode));
            assertEquals(true, m.get("found"));
            assertEquals(header(tradesB, "|"), m.get("headers"));
            assertTrue(((List<?>) m.get("headers")).contains("load_ts"), "ignored columns are included");
            assertArrayEquals(sourceRow(tradesB, "|", key), (String[]) m.get("row"));

            Map<String, Object> none = n2.lookup().lookup(j, "trades", "NO_SUCH_TRADE", "A");
            assertEquals(false, none.get("found"));
            assertNull(none.get("row"));
        }
    }

    @Test
    void onDemandFeedsGiveSameDrillDownAndRootCauses() throws Exception {
        Node n = node("partitions", "none");
        ReconJob full = await(n.jobs(), n.jobs().submit(demo(n, false)).id);
        ReconJob od = await(n.jobs(), n.jobs().submit(demo(n, true)).id);

        assertEquals("ON_DEMAND", od.feedStatus("trades"));
        assertEquals(0, od.result("trades").rowsA, "nothing diffed up front");
        assertEquals(full.result("trades").compareColumns, od.result("trades").compareColumns);

        // before drilling, the portfolio row's link to trades is pending
        ReconGraph g = new ReconGraph(od);
        ResultIndex.Entry p1 = od.index("portfolio").byKey("P001");
        Map<String, Object> pending = g.rowLinks("portfolio", p1).get(0);
        assertEquals(false, pending.get("diffed"));
        assertNull(pending.get("rowsA"));

        // root causes per portfolio: identical to the fully diffed job
        for (ResultIndex.Entry e : full.index("portfolio").all()) {
            Map<String, Object> a = strip(new ReconGraph(full).explain("portfolio", e.key(), "rwa"));
            Map<String, Object> b = strip(new ReconGraph(od).explain("portfolio", e.key(), "rwa"));
            assertEquals(a, b, "explain " + e.key());
        }
        Map<String, Object> link = new ReconGraph(od).rowLinks("portfolio", p1).get(0);
        assertEquals(true, link.get("diffed"));
        assertEquals(new ReconGraph(full).rowLinks("portfolio", full.index("portfolio").byKey("P001")).get(0).get("rowsA"), link.get("rowsA"));

        // only what was needed was diffed
        long all = full.result("securities").rowsA, some = od.result("securities").rowsA;
        assertTrue(some > 0 && some < all, "securities diffed " + some + " of " + all);
        ReconJob.FeedState fs = od.feedState("trades");
        assertEquals(List.of("portfolio_id"), fs.coverage.get(0).columns);

        // coverage and partial results are persisted: another server continues from there
        Node n2 = node("partitions", "none");
        ReconJob od2 = n2.jobs().get(od.id);
        assertEquals(od.result("securities").rowsA, od2.result("securities").rowsA);
        assertTrue(od2.covered("trades", List.of("portfolio_id"), List.of("P001")));
        assertEquals(strip(new ReconGraph(full).explain("trades", firstDiff(full, "trades"), null)),
                strip(new ReconGraph(od2).explain("trades", firstDiff(full, "trades"), null)));

        // source lookup on an on-demand feed reads the dataset
        Map<String, Object> src = n2.lookup().lookup(od2, "securities", "SEC0005", "B");
        assertEquals("dataset", src.get("source"));
        assertEquals(true, src.get("found"));
    }

    @Test
    void twoServersDrillingTheSameJobShareOnDemandWork() throws Exception {
        Node n1 = node("partitions", "none");
        String id = await(n1.jobs(), n1.jobs().submit(demo(n1, true)).id).id;
        Node n2 = node("partitions", "none");
        ReconJob a = n1.jobs().get(id), b = n2.jobs().get(id);
        assertNotSame(a, b);

        assertTrue(a.ensure("trades", List.of("portfolio_id"), List.of("P001")));
        int logBefore = b.logCopy().size();
        // server 2 asks for the same portfolio: it adopts server 1's stored result instead of diffing again
        assertTrue(b.ensure("trades", List.of("portfolio_id"), List.of("P001")));
        assertEquals(logBefore, b.logCopy().size(), "no new on-demand diff ran on server 2");
        assertEquals(a.result("trades").rowsA, b.result("trades").rowsA);
        // server 2 asks for another one: its result is the union, so server 1's work is kept
        assertTrue(b.ensure("trades", List.of("portfolio_id"), List.of("P002")));
        assertTrue(b.covered("trades", List.of("portfolio_id"), List.of("P001", "P002")));
        assertEquals(b.result("trades").groups.get(0).keySet().containsAll(Set.of("P001", "P002")), true);
        ReconJob c = node("partitions", "none").jobs().get(id);
        assertTrue(c.covered("trades", List.of("portfolio_id"), List.of("P001", "P002")));
        assertEquals(b.result("trades").rowsA, c.result("trades").rowsA);
    }

    private static String firstDiff(ReconJob j, String feed) {
        return j.index(feed).all().stream().filter(e -> e.kind() == ResultIndex.Kind.DIFF).findFirst().orElseThrow().key();
    }

    /** Remove on-demand bookkeeping fields so results can be compared with a fully diffed job. */
    @SuppressWarnings("unchecked")
    private static <T> T strip(T o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (var e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (k.equals("onDemand") || k.equals("diffed") || k.equals("diffedValues") || k.equals("diffedCount")) continue;
                out.put(k, strip(e.getValue()));
            }
            return (T) out;
        }
        if (o instanceof List<?> l) return (T) l.stream().map(PersistenceAndOnDemandTest::strip).toList();
        if (o instanceof String[] a) return (T) Arrays.asList(a);
        return o;
    }
}

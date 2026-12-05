package com.recon.service;

import com.recon.store.LocalDirResultStore;
import com.recon.store.S3Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Root-cause attribution on the Basel demo against the planted changes of tools/generate_demo_data.py (answer key):
 * dependent columns decide whether a trade changed because of its collateral, rows that also changed their own inputs
 * are MIXED, and stale-dependant warnings use dependent columns too.
 */
class AttributionTest {
    @TempDir Path tmp;
    private final List<JobService> services = new ArrayList<>();
    private final JsonMapper json = JsonMapper.builder().build();

    @AfterEach
    void stop() { services.forEach(JobService::stop); }

    private ReconJob run(boolean declared) throws Exception {
        String work = tmp.resolve("work" + declared).toString();
        UploadStore uploads = new UploadStore(work, "");
        SourceResolver resolver = new SourceResolver(uploads, new S3Access("", "", false), work);
        JobRepository repo = new JobRepository(new LocalDirResultStore(tmp.resolve("store" + declared)), json);
        JobService js = new JobService(new LocalDiffRunner(), uploads, resolver, repo, work,
                32, 2, 1_000_000, 200_000, 0.25, 20, 5, 0.5, 500, "none", 120, 0);
        services.add(js);
        ReconSetup s = new DemoData(uploads, new FeedStore(work, json)).setup();
        if (!declared) for (ReconSetup.Link l : s.links) l.dependentColumns = null;
        String id = js.submit(s).id;
        for (int i = 0; i < 600; i++) {
            ReconJob j = js.get(id);
            if (j.status == ReconJob.Status.DONE) return j;
            if (j.status == ReconJob.Status.FAILED) fail(j.error);
            Thread.sleep(50);
        }
        fail("job did not finish");
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> drivers(Map<String, Object> explain) {
        Map<String, Object> link = ((List<Map<String, Object>>) explain.get("links")).get(0);
        return (List<Map<String, Object>>) link.get("drivers");
    }

    private static Map<String, Object> driver(List<Map<String, Object>> ds, String id) {
        return ds.stream().filter(d -> id.equals(d.get("driverId"))).findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static List<String> keys(Map<String, Object> d) {
        return (List<String>) ((Map<String, Object>) d.get("scope")).get("keys");
    }

    private static BigDecimal md(Map<String, Object> d) { return new BigDecimal((String) d.get("measureDelta")); }

    @Test
    void plantedChangesWithDeclaredDependentColumns() throws Exception { check(run(true)); }

    @Test
    void plantedChangesWithInferredDependentColumns() throws Exception {
        ReconJob j = run(false);
        ReconGraph g = new ReconGraph(j);
        Set<String> dep = g.dependentColumns(j.setup.link("trades__collateral"));
        assertTrue(dep.contains("collateral_value"), dep.toString());       // (ead too: in this data it moves only with collateral)
        assertFalse(dep.contains("rwa") || dep.contains("risk_weight_pct"), dep.toString());
        assertTrue(g.dependentColumns(j.setup.link("collateral__securities")).contains("market_value"));
        assertTrue(g.derivedColumns("trades").contains("rwa"), g.derivedColumns("trades").toString());
        assertFalse(g.derivedColumns("trades").contains("risk_weight_pct"));
        check(j);
    }

    @SuppressWarnings("unchecked")
    private void check(ReconJob j) {
        ReconGraph g = new ReconGraph(j);
        // P001: COL0013 and COL0007 ineligible, SEC0005 price (via COL0010); capped trades (COL0005, COL0023) are not causes
        List<Map<String, Object>> p1 = drivers(g.explain("portfolio", "P001", "rwa"));
        assertEquals(List.of("TRD0000041"), keys(driver(p1, "REF:collateral/COL0013")));
        assertEquals(List.of("TRD0000004"), keys(driver(p1, "REF:collateral/COL0007")));
        assertEquals(List.of("TRD0000034"), keys(driver(p1, "REF:securities/SEC0005")));
        assertEquals(3, p1.size(), "only the three planted causes: " + p1.stream().map(d -> d.get("driverId")).toList());

        // P003: the risk-weight change covers 17 trades (16 own + 1 mixed with SEC0005), ~ +1,024,128.87 RWA
        List<Map<String, Object>> p3 = drivers(g.explain("portfolio", "P003", "rwa"));
        Map<String, Object> own = driver(p3, "OWN:risk_weight_pct,rwa");
        assertNotNull(own, "own risk-weight bucket: " + p3.stream().map(d -> d.get("driverId")).toList());
        assertEquals(16, ((Number) own.get("count")).intValue());
        assertTrue(keys(own).containsAll(List.of("TRD0000133", "TRD0000115", "TRD0000118")), "capped trades are own changes");
        Map<String, Object> mixed = p3.stream().filter(d -> "MIXED".equals(d.get("kind"))).findFirst().orElseThrow();
        assertEquals(List.of("TRD0000136"), keys(mixed));
        assertEquals("MIXED:securities/SEC0005|OWN:risk_weight_pct", mixed.get("driverId"));
        assertEquals(List.of("risk_weight_pct"), mixed.get("ownInputColumns"));
        assertNotNull(mixed.get("splitNote"));
        BigDecimal rw = md(own).add(md(mixed));
        assertEquals(0, rw.compareTo(new BigDecimal("1024128.87")), "risk-weight trades RWA change " + rw);
        assertEquals(List.of("TRD0000134"), keys(driver(p3, "REF:securities/SEC0005")));
        assertNull(driver(p3, "REF:collateral/COL0021"), "COL0021 drives no trade");

        // row level
        Map<String, Object> t133 = g.explain("trades", "TRD0000133", "rwa");
        Map<String, Object> c133 = (Map<String, Object>) t133.get("cause");
        assertEquals("OWN_CHANGE", c133.get("kind"));
        assertEquals(List.of(), t133.get("rootCauses"));
        assertTrue(((List<Map<String, Object>>) t133.get("unaffectedBy")).stream().anyMatch(u -> "COL0021".equals(u.get("key"))));
        Map<String, Object> c136 = (Map<String, Object>) g.explain("trades", "TRD0000136", "rwa").get("cause");
        assertEquals("MIXED", c136.get("kind"));
        assertEquals(List.of("risk_weight_pct"), c136.get("ownInputColumns"));
        Map<String, Object> c034 = (Map<String, Object>) g.explain("trades", "TRD0000034", "rwa").get("cause");
        assertEquals("REFERENCE_CHANGE", c034.get("kind"));
        assertFalse(((List<?>) c034.get("rootChanges")).isEmpty());

        // whole feed: moved trade, removed / added
        List<Map<String, Object>> all = drivers(g.explain("portfolio", null, "rwa"));
        assertEquals(List.of("TRD0000060"), keys(driver(all, "MOVED:P002>P004")));
        assertEquals(6, ((Number) driver(all, "REMOVED").get("count")).intValue());
        assertEquals(3, ((Number) driver(all, "ADDED").get("count")).intValue());

        // stale dependants: COL0021 (own haircut change, no trade recalculated) is flagged; capped upstream ones only "check"
        Map<String, String> level = new HashMap<>();
        for (Map<String, Object> r : g.impact("collateral", 500)) {
            String k = String.join("|", (String[]) r.get("key"));
            for (Map<String, Object> u : (List<Map<String, Object>>) r.get("usedBy"))
                if (u.get("warningLevel") != null) level.put(k, (String) u.get("warningLevel"));
        }
        assertEquals("STALE", level.get("COL0021"), level.toString());
        for (String k : List.of("COL0005", "COL0017", "COL0031", "COL0045")) assertEquals("CHECK", level.get(k), k + " " + level);
        for (String k : List.of("COL0007", "COL0013", "COL0010", "COL0023")) assertNull(level.get(k), k + " " + level);
    }
}

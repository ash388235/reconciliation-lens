package com.recon.web;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** End-to-end API checks on the demo (security off): the UI developer's API gaps, review, audit, actuator. */
@SpringBootTest
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiGapsTest {
    static Path work;

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        work = Files.createTempDirectory("api-gaps");
        r.add("recon.work-dir", () -> work.toString());
    }

    @Autowired MockMvc mvc;
    final JsonMapper json = JsonMapper.builder().build();
    String job;

    @SuppressWarnings("unchecked")
    Map<String, Object> get(String url) throws Exception {
        String body = mvc.perform(MockMvcRequestBuilders_get(url)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readValue(body, Map.class);
    }

    private static org.springframework.test.web.servlet.RequestBuilder MockMvcRequestBuilders_get(String url) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url).header("X-User", "alice");
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> post(String url, String body, String user) throws Exception {
        String res = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(url).header("X-User", user)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readValue(res, Map.class);
    }

    @BeforeAll
    void runDemo() throws Exception {
        job = (String) post("/api/demo", "", "alice").get("id");
        for (int i = 0; i < 400; i++) {
            if ("DONE".equals(get("/api/jobs/" + job).get("status"))) return;
            Thread.sleep(50);
        }
        fail("demo did not finish");
    }

    @Test
    @SuppressWarnings("unchecked")
    void jobInfoRecordsWhoVersionAndChecksums() throws Exception {
        Map<String, Object> j = get("/api/jobs/" + job);
        assertEquals("alice", j.get("runBy"));
        assertNotNull(j.get("appVersion"));
        Map<String, Object> f = ((List<Map<String, Object>>) j.get("feeds")).get(1);
        Map<String, Object> base = (Map<String, Object>) f.get("baseline");
        assertEquals(64, ((String) base.get("sha256")).length());
        assertNotNull(base.get("modifiedAt"));
        assertTrue(((Number) base.get("bytes")).longValue() > 0);
        Map<String, Object> sum = (Map<String, Object>) f.get("summary");
        assertEquals(39, ((Map<String, Object>) sum.get("review")).get("unexplained"));
        assertEquals("PENDING", ((Map<String, Object>) ((Map<String, Object>) j.get("review")).get("signoff")).get("state"));
        List<Map<String, Object>> list = (List<Map<String, Object>>) (Object) json.readValue(
                mvc.perform(MockMvcRequestBuilders_get("/api/jobs")).andReturn().getResponse().getContentAsString(), List.class);
        assertEquals(job, list.get(0).get("id"), "newest first");
    }

    @Test
    @SuppressWarnings("unchecked")
    void singleRowAndHeaders() throws Exception {
        Map<String, Object> r = get("/api/jobs/" + job + "/row?feed=trades&key=TRD0000060");
        assertTrue(r.containsKey("headersA") && r.containsKey("headersB") && r.containsKey("columns"));
        Map<String, Object> row = (Map<String, Object>) r.get("row");
        assertEquals("DIFF", row.get("status"));
        assertNotNull(row.get("cells"));
        assertNotNull(row.get("links"));
        assertTrue(row.containsKey("annotation"));
        // one-sided row: headers of that side
        Map<String, Object> onlyA = get("/api/jobs/" + job + "/rows?feed=trades&tab=onlyA&size=1");
        String k = (String) ((List<Map<String, Object>>) onlyA.get("rows")).get(0).get("rawKey");
        Map<String, Object> one = get("/api/jobs/" + job + "/row?feed=trades&key=" + k);
        assertEquals(one.get("headersA"), one.get("headers"));
        assertEquals("A", ((Map<String, Object>) one.get("row")).get("side"));
        mvc.perform(MockMvcRequestBuilders_get("/api/jobs/" + job + "/row?feed=trades&key=NOPE")).andExpect(status().isNotFound());
        // every /rows response has headersA/headersB
        for (String tab : List.of("compare", "issues", "onlyA", "onlyB")) {
            Map<String, Object> p = get("/api/jobs/" + job + "/rows?feed=trades&tab=" + tab);
            assertTrue(p.containsKey("headersA") && p.containsKey("headersB"), tab);
        }
    }

    @Test
    void keysAndIntersectedScopes() throws Exception {
        // trades in portfolio P003 that use collateral COL0010
        Map<String, Object> both = get("/api/jobs/" + job + "/rows?feed=trades&tab=issues&link=portfolio__trades&group=P003&link2=trades__collateral&dir2=up&group2=COL0010&size=200");
        Map<String, Object> p3 = get("/api/jobs/" + job + "/rows?feed=trades&tab=issues&link=portfolio__trades&group=P003&size=200");
        Map<String, Object> c10 = get("/api/jobs/" + job + "/rows?feed=trades&tab=issues&link=trades__collateral&group=COL0010&size=200");
        int n = ((Number) both.get("total")).intValue();
        assertTrue(n > 0 && n < ((Number) p3.get("total")).intValue() && n <= ((Number) c10.get("total")).intValue());
        Map<String, Object> keys = get("/api/jobs/" + job + "/rows?feed=portfolio&tab=compare&filter=all&keys=P003&keys=P005");
        assertEquals(2, keys.get("total"));
        Map<String, Object> sum = get("/api/jobs/" + job + "/summary?feed=portfolio&keys=P003&keys=P005");
        assertEquals(2, sum.get("rowsA"));
        assertNotNull(sum.get("review"));
        Map<String, Object> viaPost = post("/api/jobs/" + job + "/rows", "{\"feed\":\"trades\",\"tab\":\"issues\",\"keys\":[\"TRD0000060\",\"TRD0000136\"]}", "alice");
        assertEquals(2, viaPost.get("total"));
        int status = mvc.perform(MockMvcRequestBuilders_get("/api/jobs/" + job + "/export?feed=trades&keys=TRD0000060")).andReturn().getResponse().getStatus();
        assertEquals(200, status);
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupsSort() throws Exception {
        Map<String, Object> g = get("/api/jobs/" + job + "/rows?feed=trades&tab=groups&grouping=portfolio__trades&sort=issues");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) g.get("rows");
        assertEquals("P003", rows.get(0).get("display"));
        for (int i = 1; i < rows.size(); i++)
            assertTrue(((Number) rows.get(i - 1).get("issues")).longValue() >= ((Number) rows.get(i).get("issues")).longValue());
        mvc.perform(MockMvcRequestBuilders_get("/api/jobs/" + job + "/rows?feed=trades&tab=groups&sort=bogus")).andExpect(status().isBadRequest());
    }

    @Test
    @SuppressWarnings("unchecked")
    void explainDriversAndReconciliation() throws Exception {
        Map<String, Object> whole = get("/api/jobs/" + job + "/explain?feed=portfolio");
        Map<String, Object> link = ((List<Map<String, Object>>) whole.get("links")).get(0);
        Map<String, Object> rec = (Map<String, Object>) link.get("reconciliation");
        assertEquals("4438701.52", rec.get("parentDelta"));
        assertEquals("0.01", rec.get("unexplained"));
        assertNotNull(rec.get("explainedPct"));
        List<Map<String, Object>> drivers = (List<Map<String, Object>>) link.get("drivers");
        Map<String, Object> moved = drivers.stream().filter(d -> "MOVED".equals(d.get("kind"))).findFirst().orElseThrow();
        assertEquals("P002", moved.get("from"));
        assertEquals("P004", moved.get("to"));
        // REFERENCE_CHANGE buckets are one per root cause; own columns are counted apart, not in the label
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> d : drivers) {
            assertTrue(ids.add((String) d.get("driverId")), "driver ids unique");
            assertNotNull(d.get("ownColumns"));
            Map<String, Object> sc = (Map<String, Object>) d.get("scope");
            assertEquals(d.get("count"), ((List<?>) sc.get("keys")).size());
            if ("REFERENCE_CHANGE".equals(d.get("kind"))) {
                assertTrue(((String) d.get("driverId")).startsWith("REF:"));
                assertFalse(((String) d.get("label")).contains("changed:"));
                assertFalse(((List<?>) d.get("rootCauses")).isEmpty());
            }
        }
        assertEquals(1, drivers.stream().filter(d -> "REF:securities/SEC0005".equals(d.get("driverId"))).count());
        // grouped scope on the top feed
        Map<String, Object> two = get("/api/jobs/" + job + "/explain?feed=portfolio&keys=P003&keys=P005");
        assertEquals(List.of("P003", "P005"), two.get("keys"));
        Map<String, Object> rec2 = (Map<String, Object>) ((List<Map<String, Object>>) two.get("links")).get(0).get("reconciliation");
        assertNotNull(rec2.get("parentDelta"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void annotateShowsOnRowsDriversAndAudit() throws Exception {
        post("/api/jobs/" + job + "/annotations", "{\"type\":\"CAUSE\",\"feed\":\"collateral\",\"key\":\"COL0013\",\"status\":\"DEFECT\",\"comment\":\"should stay eligible\",\"ticket\":\"RISK-7\"}", "bob");
        Map<String, Object> rows = get("/api/jobs/" + job + "/rows?feed=trades&tab=issues&link=trades__collateral&group=COL0013");
        Map<String, Object> a = (Map<String, Object>) ((List<Map<String, Object>>) rows.get("rows")).get(0).get("annotation");
        assertEquals("DEFECT", a.get("status"));
        assertEquals("CAUSE", a.get("via"));
        assertEquals("bob", a.get("author"));
        Map<String, Object> ex = get("/api/jobs/" + job + "/explain?feed=portfolio&key=P001");
        List<Map<String, Object>> drivers = (List<Map<String, Object>>) ((List<Map<String, Object>>) ex.get("links")).get(0).get("drivers");
        Map<String, Object> d = drivers.stream().filter(x -> "REF:collateral/COL0013".equals(x.get("driverId"))).findFirst().orElseThrow();
        assertEquals("DEFECT", ((Map<String, Object>) d.get("annotation")).get("status"));
        Map<String, Object> list = get("/api/jobs/" + job + "/annotations?feed=collateral");
        assertEquals(1, ((List<?>) list.get("annotations")).size());
        List<Map<String, Object>> audit = json.readValue(mvc.perform(MockMvcRequestBuilders_get("/api/audit?jobId=" + job + "&type=ANNOTATION"))
                .andReturn().getResponse().getContentAsString(), List.class);
        assertEquals("bob", audit.get(0).get("user"));
        String csv = mvc.perform(MockMvcRequestBuilders_get("/api/audit?format=csv")).andReturn().getResponse().getContentAsString();
        assertTrue(csv.startsWith("at,type,user,jobId,node,details"));
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/jobs/" + job + "/annotations")
                .contentType(MediaType.APPLICATION_JSON).content("{\"type\":\"ROW\",\"feed\":\"trades\",\"key\":\"TRD0000060\",\"status\":\"EXPECTED\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @SuppressWarnings("unchecked")
    void meAndActuator() throws Exception {
        Map<String, Object> me = get("/api/me");
        assertEquals("alice", me.get("user"));
        assertEquals("none", me.get("securityMode"));
        assertEquals(List.of("VIEWER", "ANALYST", "APPROVER", "ADMIN"), me.get("roles"));
        Map<String, Object> h = get("/actuator/health");
        assertEquals("UP", h.get("status"));
        assertTrue(((Map<String, Object>) h.get("components")).containsKey("resultStore"));
        Map<String, Object> info = get("/actuator/info");
        assertTrue(info.toString().contains("version"));
        String prom = mvc.perform(MockMvcRequestBuilders_get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
        assertTrue(prom.contains("recon_jobs_submitted"), "prometheus exposes recon metrics");
    }
}

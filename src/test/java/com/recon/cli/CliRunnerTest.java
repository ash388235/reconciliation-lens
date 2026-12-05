package com.recon.cli;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Headless runs: exit 0 (match / all explained), 1 (unexplained or threshold breached), 2 (error). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CliRunnerTest {
    static final Path dir;

    static {
        try {
            dir = Files.createTempDirectory("cli");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("recon.work-dir", () -> dir.resolve("work").toString());
    }

    @Autowired CliRunner cli;

    @BeforeAll
    static void data() throws Exception {
        for (String f : List.of("portfolio_baseline.csv", "portfolio_testrun.csv", "trades_baseline.txt", "trades_testrun.txt"))
            try (InputStream in = new ClassPathResource("demo/" + f).getInputStream()) {
                Files.copy(in, dir.resolve(f));
            }
        String setup = """
                {"name":"cli test",
                 "feeds":[
                  {"id":"portfolio","baseline":"%1$s/portfolio_baseline.csv","testrun":"%1$s/portfolio_testrun.csv",
                   "config":{"name":"portfolio","keyColumns":["portfolio_id"],"ignoreColumns":["run_id","load_ts"],
                    "columns":{"trade_count":{"type":"NUMERIC"},"pse":{"type":"NUMERIC","tolerance":1},"collateral_value":{"type":"NUMERIC","tolerance":1},
                     "ead":{"type":"NUMERIC","tolerance":1},"rwa":{"type":"NUMERIC","tolerance":1},"capital_requirement":{"type":"NUMERIC","tolerance":1},
                     "avg_risk_weight_pct":{"type":"NUMERIC","round":2}}}},
                  {"id":"trades","baseline":"%1$s/trades_baseline.txt","testrun":"%1$s/trades_testrun.txt",
                   "config":{"name":"trades","delimiter":"|","keyColumns":["trade_id"]}}],
                 "links":[{"from":"portfolio","to":"trades","fromColumns":["portfolio_id"],"toColumns":["portfolio_id"]}]}
                """.formatted(dir.toString().replace("\\", "/"));
        Files.writeString(dir.resolve("setup.json"), setup);
    }

    private int run(String... args) {
        return cli.run(args, new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
    }

    @Test
    void unexplainedDifferencesExit1AndWriteReports() throws Exception {
        Path out = dir.resolve("out1");
        assertEquals(1, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + out, "--user=ci"));
        assertTrue(Files.exists(out.resolve("summary.json")));
        assertTrue(Files.exists(out.resolve("portfolio.xlsx")));
        assertTrue(Files.exists(out.resolve("trades.xlsx")));
        String s = Files.readString(out.resolve("summary.json"));
        assertTrue(s.contains("\"verdict\" : \"FAIL_UNEXPLAINED\"") && s.contains("\"runBy\" : \"ci (via CLI"), s);
    }

    @Test
    void identicalInputsExit0() throws Exception {
        String p = dir.resolve("portfolio_baseline.csv").toString(), t = dir.resolve("trades_baseline.txt").toString();
        assertEquals(0, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out0"),
                "--source=portfolio=" + p + "," + p, "--source", "trades=" + t + "," + t));
        assertTrue(read("out0").contains("\"verdict\" : \"MATCH\""));
    }

    private static String read(String out) throws java.io.IOException { return Files.readString(dir.resolve(out).resolve("summary.json")); }

    /** Duplicate keys in unique-key mode are issues and a data-quality failure unless explicitly allowed. */
    @Test
    void duplicateKeysFailUnlessAllowed() throws Exception {
        Files.writeString(dir.resolve("dup_a.csv"), "id;name;amt\n1;Cafe;1,5\n2;B;10\n2;B;11\n3;C;7\n");
        Files.writeString(dir.resolve("dup_b.csv"), "id;name;amt\n1;Cafe;1,5\n2;B;10\n3;C;7\n");
        Files.writeString(dir.resolve("dup.json"), """
                {"name":"dup test","feeds":[{"id":"dup","baseline":"%1$s/dup_a.csv","testrun":"%1$s/dup_b.csv",
                 "config":{"name":"positions","delimiter":"auto","decimalSeparator":",","keyColumns":["id"],"columns":{"amt":{"type":"NUMERIC"}}}}]}
                """.formatted(dir.toString().replace("\\", "/")));
        assertEquals(1, run("--cli", "--setup=" + dir.resolve("dup.json"), "--out=" + dir.resolve("dup1")));
        String s = read("dup1");
        assertTrue(s.contains("\"verdict\" : \"FAIL_DATA_QUALITY\"") && s.contains("duplicate key"), s);
        assertTrue(s.contains("\"rowsWithIssues\" : 1"), "the duplicate key is an issue: " + s);
        Files.writeString(dir.resolve("dupok.json"), "{\"allowDataQuality\": \"WARNINGS\", \"maxUnexplainedRows\": 1}");
        assertEquals(0, run("--cli", "--setup=" + dir.resolve("dup.json"), "--out=" + dir.resolve("dup2"), "--thresholds=" + dir.resolve("dupok.json")));
        assertTrue(read("dup2").contains("\"verdict\" : \"WITHIN_THRESHOLDS\""), read("dup2"));
    }

    @Test
    void thresholdsAllowOrBreach() throws Exception {
        Path lenient = dir.resolve("lenient.json");
        Files.writeString(lenient, "{\"maxUnexplainedRows\": 1000}");
        assertEquals(0, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out2"), "--thresholds=" + lenient));
        assertTrue(read("out2").contains("\"verdict\" : \"WITHIN_THRESHOLDS\""), "never ALL_DIFFERENCES_EXPLAINED with unexplained rows");
        Path strict = dir.resolve("strict.json");
        Files.writeString(strict, "{\"maxUnexplainedRows\": 1000, \"maxAbsTotalDelta\": {\"portfolio.rwa\": 1000}}");
        assertEquals(1, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out3"), "--thresholds=" + strict));
        assertTrue(Files.readString(dir.resolve("out3/summary.json")).contains("portfolio.rwa"));
        assertTrue(read("out3").contains("\"verdict\" : \"FAIL_THRESHOLD\""));
    }

    /** Writes the demo trades baseline with its header / columns changed by f (pipe-delimited, all rows). */
    private static Path variant(String name, java.util.function.UnaryOperator<List<String>> f) throws Exception {
        List<String> out = new java.util.ArrayList<>();
        for (String line : Files.readAllLines(dir.resolve("trades_baseline.txt")))
            out.add(String.join("|", f.apply(new java.util.ArrayList<>(List.of(line.split("\\|", -1))))));
        Path p = dir.resolve(name);
        Files.write(p, out);
        return p;
    }

    private Path tradesOnly(String name, Path testrun) throws Exception {
        Path p = dir.resolve(name + ".json");
        Files.writeString(p, """
                {"name":"%2$s","feeds":[{"id":"trades","baseline":"%1$s/trades_baseline.txt","testrun":"%3$s",
                 "config":{"name":"basel_trades","delimiter":"|","keyColumns":["trade_id"],"ignoreColumns":["load_ts"],
                  "columns":{"rwa":{"type":"NUMERIC","tolerance":0.01},"ead":{"type":"NUMERIC","tolerance":0.01}}}}]}
                """.formatted(dir.toString().replace("\\", "/"), name, testrun.toString().replace("\\", "/")));
        return p;
    }

    /** A compared column missing from the test run (dropped or renamed) is a schema change: never MATCH. */
    @Test
    void missingColumnFailsSchemaUnlessAllowed() throws Exception {
        int rwa = List.of(Files.readAllLines(dir.resolve("trades_baseline.txt")).get(0).split("\\|")).indexOf("rwa");
        Path norwa = variant("trades_norwa.txt", r -> { r.remove(rwa); return r; });
        Path setup = tradesOnly("norwa", norwa);
        assertEquals(1, run("--cli", "--setup=" + setup, "--out=" + dir.resolve("s1")));
        String s = read("s1");
        assertTrue(s.contains("\"verdict\" : \"FAIL_SCHEMA\""), s);
        assertTrue(s.contains("column rwa is in the baseline but missing from the test run"), s);
        assertTrue(s.contains("\"schemaChanges\"") && s.contains("\"change\" : \"MISSING_IN_TEST_RUN\""), s);
        assertTrue(s.contains("\"verdict\" : \"ERRORS\"") && s.contains("\"columnsMissingInTestRun\" : [ \"rwa\" ]"), "data quality ERRORS: " + s);
        assertTrue(s.contains("\"unexplained\" : 1"), "counted as an unexplained issue: " + s);
        try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(Files.newInputStream(dir.resolve("s1/trades.xlsx")))) {
            var sh = wb.getSheet("Schema Changes");
            assertNotNull(sh, "Schema Changes sheet");
            assertEquals("rwa", sh.getRow(1).getCell(0).getStringCellValue());
            assertEquals("UNREVIEWED", sh.getRow(1).getCell(4).getStringCellValue());
        }
        Files.writeString(dir.resolve("allow.json"), "{\"allowSchemaChange\": true}");
        assertEquals(0, run("--cli", "--setup=" + setup, "--out=" + dir.resolve("s2"), "--thresholds=" + dir.resolve("allow.json")));
        assertTrue(read("s2").contains("\"verdict\" : \"WITHIN_THRESHOLDS\""), read("s2"));

        // renamed column: one missing (fails), one new (a warning)
        Path renamed = variant("trades_renamed.txt", r -> { if (r.get(0).equals("trade_id")) r.set(rwa, "rwa_amount"); return r; });
        assertEquals(1, run("--cli", "--setup=" + tradesOnly("renamed", renamed), "--out=" + dir.resolve("s3")));
        String s3 = read("s3");
        assertTrue(s3.contains("\"verdict\" : \"FAIL_SCHEMA\"") && s3.contains("column rwa_amount is new in the test run (warning)"), s3);
    }

    /** New test-run columns are a warning by default (shown, not failing, not MATCH); allowNewColumns=false fails. */
    @Test
    void newColumnWarnsByDefault() throws Exception {
        Path extra = variant("trades_extra.txt", r -> { r.add(r.get(0).equals("trade_id") ? "rwa_floor" : "0"); return r; });
        Path setup = tradesOnly("extra", extra);
        assertEquals(0, run("--cli", "--setup=" + setup, "--out=" + dir.resolve("n1")));
        String s = read("n1");
        assertTrue(s.contains("\"verdict\" : \"WITHIN_THRESHOLDS\"") && s.contains("column rwa_floor is new in the test run (warning)"), s);
        Files.writeString(dir.resolve("nonew.json"), "{\"allowNewColumns\": {\"trades\": false}}");
        assertEquals(1, run("--cli", "--setup=" + setup, "--out=" + dir.resolve("n2"), "--thresholds=" + dir.resolve("nonew.json")));
        assertTrue(read("n2").contains("\"verdict\" : \"FAIL_SCHEMA\""), read("n2"));
    }

    @Test
    void errorsExit2() throws Exception {
        assertEquals(2, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out4"), "--source=trades=/no/such.csv,/no/such2.csv"));
        assertEquals(2, run("--cli", "--out=" + dir.resolve("out5")));
        assertEquals(2, run("--cli", "--template=missing", "--out=" + dir.resolve("out6")));
        assertTrue(read("out4").contains("\"verdict\" : \"ERROR\""));
    }
}

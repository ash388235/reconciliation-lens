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
        assertTrue(s.contains("\"verdict\" : \"FAIL_UNEXPLAINED\"") && s.contains("\"runBy\" : \"ci\""), s);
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

    @Test
    void errorsExit2() throws Exception {
        assertEquals(2, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out4"), "--source=trades=/no/such.csv,/no/such2.csv"));
        assertEquals(2, run("--cli", "--out=" + dir.resolve("out5")));
        assertEquals(2, run("--cli", "--template=missing", "--out=" + dir.resolve("out6")));
        assertTrue(read("out4").contains("\"verdict\" : \"ERROR\""));
    }
}

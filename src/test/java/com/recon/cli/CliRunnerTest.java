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
                   "config":{"name":"portfolio","keyColumns":["portfolio_id"],"defaultType":"NUMERIC","columns":{"as_of_date":{"type":"TEXT"}}}},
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
        assertTrue(s.contains("UNEXPLAINED_DIFFERENCES") && s.contains("\"runBy\" : \"ci\""), s);
    }

    @Test
    void identicalInputsExit0() {
        String p = dir.resolve("portfolio_baseline.csv").toString(), t = dir.resolve("trades_baseline.txt").toString();
        assertEquals(0, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out0"),
                "--source=portfolio=" + p + "," + p, "--source", "trades=" + t + "," + t));
    }

    @Test
    void thresholdsAllowOrBreach() throws Exception {
        Path lenient = dir.resolve("lenient.json");
        Files.writeString(lenient, "{\"maxUnexplainedRows\": 1000}");
        assertEquals(0, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out2"), "--thresholds=" + lenient));
        Path strict = dir.resolve("strict.json");
        Files.writeString(strict, "{\"maxUnexplainedRows\": 1000, \"maxAbsTotalDelta\": {\"portfolio.rwa\": 1000}}");
        assertEquals(1, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out3"), "--thresholds=" + strict));
        assertTrue(Files.readString(dir.resolve("out3/summary.json")).contains("portfolio.rwa"));
    }

    @Test
    void errorsExit2() {
        assertEquals(2, run("--cli", "--setup=" + dir.resolve("setup.json"), "--out=" + dir.resolve("out4"), "--source=trades=/no/such.csv,/no/such2.csv"));
        assertEquals(2, run("--cli", "--out=" + dir.resolve("out5")));
        assertEquals(2, run("--cli", "--template=missing", "--out=" + dir.resolve("out6")));
    }
}

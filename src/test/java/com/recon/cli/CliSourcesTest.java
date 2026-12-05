package com.recon.cli;

import com.recon.security.CurrentUser;
import com.recon.service.JobService;
import com.recon.service.ReconJob;
import com.recon.service.ReconSetup;
import com.recon.template.Template;
import com.recon.template.TemplateService;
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
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A CLI run records its inputs by server path when they sit under recon.input-root (so re-run and "save as template"
 * work); other local files fall back to upload ids, and re-run / template save then say what to give instead.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CliSourcesTest {
    static final Path dir, root, outside;

    static {
        try {
            dir = Files.createTempDirectory("cli-src").toRealPath();
            root = Files.createDirectories(dir.resolve("in"));
            outside = Files.createDirectories(dir.resolve("local"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("recon.work-dir", () -> dir.resolve("work").toString());
        r.add("recon.input-root", root::toString);
    }

    @Autowired CliRunner cli;
    @Autowired JobService jobs;
    @Autowired TemplateService templates;

    @BeforeAll
    static void data() throws Exception {
        for (Path d : new Path[]{root, outside})
            for (String f : new String[]{"trades_baseline.txt", "trades_testrun.txt"})
                try (InputStream in = new ClassPathResource("demo/" + f).getInputStream()) {
                    Files.copy(in, d.resolve(f));
                }
        for (Path d : new Path[]{root, outside})
            Files.writeString(dir.resolve(d.getFileName() + ".json"), """
                    {"name":"cli sources","feeds":[{"id":"trades","baseline":"%1$s/trades_baseline.txt","testrun":"%1$s/trades_testrun.txt",
                      "config":{"name":"trades","delimiter":"|","keyColumns":["trade_id"]}}]}
                    """.formatted(d.toString().replace("\\", "/")));
    }

    private ReconJob runCli(String setup) throws Exception {
        Path out = dir.resolve("out-" + setup);
        cli.run(new String[]{"--cli", "--setup=" + dir.resolve(setup + ".json"), "--out=" + out, "--user=ci"},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream()));
        Matcher m = Pattern.compile("\"jobId\" : \"([^\"]+)\"").matcher(Files.readString(out.resolve("summary.json")));
        assertTrue(m.find(), "summary has a job id");
        ReconJob j = jobs.get(m.group(1));
        assertEquals(ReconJob.Status.DONE, j.status, String.valueOf(j.error));
        return j;
    }

    private ReconJob await(ReconJob j) throws Exception {
        for (int i = 0; i < 600 && !j.terminal(); i++) { Thread.sleep(100); j = jobs.get(j.id); }
        return j;
    }

    private static TemplateService.SaveRequest save(String name, String jobId) {
        TemplateService.SaveRequest r = new TemplateService.SaveRequest();
        r.name = name;
        r.fromJob = jobId;
        return r;
    }

    @Test
    void inputsUnderInputRootAreRecordedAsPaths() throws Exception {
        ReconJob job = runCli("in");
        ReconSetup.Feed f = job.setup.feed("trades");
        assertEquals(root.resolve("trades_baseline.txt").toString(), f.baseline);
        assertEquals(root.resolve("trades_testrun.txt").toString(), f.testrun);

        ReconJob again = await(jobs.rerun(job.id, "bob"));
        assertEquals(ReconJob.Status.DONE, again.status, String.valueOf(again.error));

        Template t = CurrentUser.as("bob", () -> templates.save(save("cli-paths", job.id)));
        assertEquals(f.baseline, t.setup.feed("trades").baseline);
        ReconJob fromTemplate = await(CurrentUser.as("bob", () -> jobs.submit(templates.prepare(t, new TemplateService.RunRequest()), "bob")));
        assertEquals(ReconJob.Status.DONE, fromTemplate.status, String.valueOf(fromTemplate.error));
    }

    @Test
    void localFilesOutsideInputRootGiveAClearMessage() throws Exception {
        ReconJob job = runCli("local");
        assertFalse(job.setup.feed("trades").baseline.startsWith("/"), "not readable by the server: an upload id");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> jobs.rerun(job.id, "bob"));
        assertTrue(e.getMessage().contains("local file uploaded by the CLI; give a server path"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> CurrentUser.as("bob", () -> templates.save(save("cli-local", job.id))));
        assertTrue(e.getMessage().contains("local file uploaded by the CLI; give a server path"), e.getMessage());

        // with new sources given for the local inputs, the template is saved
        TemplateService.SaveRequest r = save("cli-local", job.id);
        r.sources = Map.of("trades", Map.of("baseline", root.resolve("trades_baseline.txt").toString(),
                "testrun", root.resolve("trades_testrun.txt").toString()));
        Template t = CurrentUser.as("bob", () -> templates.save(r));
        assertEquals(root.resolve("trades_testrun.txt").toString(), t.setup.feed("trades").testrun);
    }
}

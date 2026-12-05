package com.recon.cli;

import com.recon.review.ReviewService;
import com.recon.security.CurrentUser;
import com.recon.service.*;
import com.recon.template.Template;
import com.recon.template.TemplateService;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * One headless reconciliation (CI gating). Options:
 * <pre>
 *   --template=NAME [--version=N]          run a saved template, or
 *   --setup=FILE.json                      run a ReconSetup from a file
 *   --source=FEED=BASELINE,TESTRUN         override a feed's inputs (repeatable; "--source FEED=A,B" also works)
 *   --param=NAME=VALUE                     placeholder value for template sources, e.g. --param=date=2026-12-04
 *   --out=DIR                              where summary.json and one Excel report per feed are written (required)
 *   --thresholds=FILE.json                 optional pass / fail limits (see docs/API.md, "CLI")
 *   --user=NAME                            recorded as runBy (default: OS user); the OS user and a CI user
 *                                          (CI_USER / GITHUB_ACTOR / BUILD_USER) are recorded with it
 *   --timeout-minutes=N                    give up after N minutes (default 720)
 * </pre>
 * Local file paths are read directly (no recon.input-root needed on the command line). Exit codes: 0 pass,
 * 1 schema change, data quality, rows with differences not kept for review (memory cap), unexplained differences or
 * threshold breached, 2 error.
 */
@Component
public class CliRunner {
    public static final int PASS = 0, FAIL = 1, ERROR = 2;

    private final JobService jobs;
    private final TemplateService templates;
    private final ReviewService review;
    private final UploadStore uploads;
    private final JsonMapper json;

    public CliRunner(JobService jobs, TemplateService templates, ReviewService review, UploadStore uploads, JsonMapper json) {
        this.jobs = jobs;
        this.templates = templates;
        this.review = review;
        this.uploads = uploads;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    /** Parsed command line. */
    static final class Options {
        String template, setup, out, thresholds, user;
        Integer version;
        long timeoutMinutes = 720;
        Map<String, Map<String, String>> sources = new LinkedHashMap<>();
        Map<String, String> params = new LinkedHashMap<>();
    }

    static Options parse(String[] args) {
        Options o = new Options();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String v = a.contains("=") ? a.substring(a.indexOf('=') + 1) : (i + 1 < args.length && !args[i + 1].startsWith("--") ? args[++i] : null);
            String k = a.contains("=") ? a.substring(0, a.indexOf('=')) : a;
            switch (k) {
                case "--cli" -> { if (!a.contains("=") && v != null) i--; }     // flag
                case "--template" -> o.template = v;
                case "--version" -> o.version = Integer.valueOf(req(k, v));
                case "--setup" -> o.setup = v;
                case "--out" -> o.out = v;
                case "--thresholds" -> o.thresholds = v;
                case "--user" -> o.user = v;
                case "--timeout-minutes" -> o.timeoutMinutes = Long.parseLong(req(k, v));
                case "--source" -> {
                    String s = req(k, v);
                    int eq = s.indexOf('=');
                    String[] ab = eq < 0 ? new String[0] : s.substring(eq + 1).split(",", 2);
                    if (eq < 0 || ab.length != 2) throw new IllegalArgumentException("--source must be FEED=BASELINE,TESTRUN, not " + s);
                    o.sources.put(s.substring(0, eq), new LinkedHashMap<>(Map.of("baseline", ab[0].trim(), "testrun", ab[1].trim())));
                }
                case "--param" -> {
                    String s = req(k, v);
                    int eq = s.indexOf('=');
                    if (eq < 0) throw new IllegalArgumentException("--param must be NAME=VALUE");
                    o.params.put(s.substring(0, eq), s.substring(eq + 1));
                }
                default -> {
                    if (!a.contains("=") && v != null) i--;       // unknown flag (Spring --recon.* etc.): do not eat the next arg
                }
            }
        }
        if (o.out == null || o.out.isBlank()) throw new IllegalArgumentException("--out=DIR is required");
        if ((o.template == null) == (o.setup == null)) throw new IllegalArgumentException("Give exactly one of --template=NAME or --setup=FILE.json");
        return o;
    }

    private static String req(String k, String v) {
        if (v == null || v.isBlank()) throw new IllegalArgumentException(k + " needs a value");
        return v;
    }

    public int run(String[] args) {
        return run(args, System.out, System.err);
    }

    public int run(String[] args, PrintStream out, PrintStream err) {
        Options o;
        try {
            o = parse(args);
        } catch (RuntimeException e) {
            err.println("ERROR: " + e.getMessage());
            return ERROR;
        }
        String user = o.user != null && !o.user.isBlank() ? o.user : System.getProperty("user.name", "cli");
        Identity id = identity(o.user, System.getProperty("user.name"), System.getenv());
        return CurrentUser.as(user, () -> execute(o, user, id, out, err));
    }

    /**
     * Who runs a CLI job. --user is self-asserted, so the OS user and a CI user (CI_USER, GITHUB_ACTOR, BUILD_USER,
     * GITLAB_USER_LOGIN) are recorded too: runBy reads "alice (via CLI as builder, CI user bob)" and the four-eyes
     * check treats the job as run by every one of them.
     */
    public record Identity(String runBy, List<String> names) {}

    public static Identity identity(String asserted, String osUser, Map<String, String> env) {
        String os = osUser == null || osUser.isBlank() ? null : osUser;
        String ci = null;
        for (String k : List.of("CI_USER", "GITHUB_ACTOR", "BUILD_USER", "GITLAB_USER_LOGIN")) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) { ci = v.trim(); break; }
        }
        String main = asserted != null && !asserted.isBlank() ? asserted.trim() : os != null ? os : ci != null ? ci : "cli";
        List<String> names = new ArrayList<>();
        for (String n : Arrays.asList(main, os, ci)) if (n != null && names.stream().noneMatch(n::equalsIgnoreCase)) names.add(n);
        List<String> via = new ArrayList<>();
        if (os != null && !os.equalsIgnoreCase(main)) via.add("as " + os);
        if (ci != null && !ci.equalsIgnoreCase(main) && !ci.equalsIgnoreCase(os == null ? "" : os)) via.add("CI user " + ci);
        return new Identity(main + " (via CLI" + (via.isEmpty() ? "" : " " + String.join(", ", via)) + ")", names);
    }

    private int execute(Options o, String user, Identity id, PrintStream out, PrintStream err) {
        Path outDir = Path.of(o.out);
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("startedAt", Instant.now().toString());
        report.put("user", user);
        report.put("runIdentities", id.names());
        report.put("appVersion", AppVersion.version());
        try {
            Files.createDirectories(outDir);
            ReconSetup setup = setup(o);
            localFiles(setup);
            ReconJob job = jobs.submit(setup, id.runBy(), id.names());
            report.put("jobId", job.id);
            out.println("Reconciliation " + job.id + " started: " + setup.name);
            Instant deadline = Instant.now().plus(Duration.ofMinutes(o.timeoutMinutes));
            while (!job.terminal()) {
                if (Instant.now().isAfter(deadline)) throw new IllegalStateException("Timed out after " + o.timeoutMinutes + " minutes");
                Thread.sleep(200);
                job = jobs.get(job.id);
            }
            if (job.status != ReconJob.Status.DONE) throw new IllegalStateException("Reconciliation " + job.status.name().toLowerCase(Locale.ROOT) + ": " + job.error);
            int code = evaluate(job, o, report);
            for (ReconSetup.Feed f : job.setup.feeds) {
                if (job.result(f.id) == null) continue;
                Path x = outDir.resolve(f.id + ".xlsx");
                try (OutputStream os = Files.newOutputStream(x)) {
                    ExcelExporter.write(job, f.id, ResultViews.Scope.ALL, null, review.snapshot(job.id),
                            review.counts(job, f.id, ResultViews.Scope.ALL), os);
                }
            }
            report.put("exitCode", code);
            write(outDir, report);
            out.println((code == PASS ? "PASS" : "FAIL") + ": " + report.get("verdict") + " (job " + job.id + ", report in " + outDir.toAbsolutePath() + ")");
            for (Object r : (List<?>) report.get("reasons")) out.println("  - " + r);
            return code;
        } catch (Throwable e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            err.println("ERROR: " + msg);
            report.put("exitCode", ERROR);
            report.put("verdict", "ERROR");
            report.put("error", msg);
            try { write(outDir, report); } catch (Exception ignored) { }
            return ERROR;
        }
    }

    private void write(Path outDir, Map<String, Object> report) throws java.io.IOException {
        report.put("finishedAt", Instant.now().toString());
        Files.write(outDir.resolve("summary.json"), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
    }

    private ReconSetup setup(Options o) throws Exception {
        TemplateService.RunRequest rr = new TemplateService.RunRequest();
        rr.sources = o.sources;
        rr.params = o.params;
        rr.version = o.version;
        if (o.template != null) {
            Template t = templates.store().get(o.template, o.version);
            return templates.prepare(t, rr);
        }
        ReconSetup s = json.readValue(Path.of(o.setup).toFile(), ReconSetup.class);
        s.normalise();
        Template t = new Template();
        t.name = s.name == null ? "cli" : s.name;
        t.setup = s;
        ReconSetup p = templates.prepare(t, rr);       // same source overrides and placeholders as a template
        p.template = null;
        p.templateVersion = null;
        p.name = s.name != null ? s.name : p.name;
        return p;
    }

    /**
     * Local paths given on the command line are read directly (no recon.input-root needed headless). A file under
     * recon.input-root is recorded by its absolute path, so the job's setup can be re-run or saved as a template; any
     * other local file is registered under a temporary upload id (a re-run or template of it then asks for a server
     * path or S3 location).
     */
    private void localFiles(ReconSetup s) throws Exception {
        for (ReconSetup.Feed f : s.feeds) {
            f.baseline = local(f.baseline);
            f.testrun = local(f.testrun);
        }
    }

    private String local(String ref) throws Exception {
        if (ref == null || SourceResolver.isS3(ref)) return ref;
        String p = ref.startsWith("file:") ? ref.substring(5) : ref;
        Path path = Path.of(p);
        if (!Files.isRegularFile(path)) {
            if (SourceResolver.isPath(ref) || p.contains("/") || p.contains("\\") || p.contains("."))
                throw new IllegalArgumentException("Input file not found: " + ref);
            return ref;                                   // an upload id
        }
        Path real = path.toRealPath();
        try {
            return uploads.allowedServerPath(real.toString()).toString();     // the server can read it: keep the path
        } catch (IllegalArgumentException notUnderInputRoot) {
            // fall through: a local file only this CLI process can read
        }
        return uploads.register(real, real.getFileName().toString(), "file:" + real).id();
    }

    /** Verdicts written to summary.json (exit code 0 for the first three, 1 for FAIL_* (most severe first: schema,
     *  data quality, truncated detail rows, unexplained, threshold), 2 for ERROR). */
    public static final String MATCH = "MATCH", EXPLAINED = "ALL_DIFFERENCES_EXPLAINED", WITHIN = "WITHIN_THRESHOLDS",
            FAIL_UNEXPLAINED = "FAIL_UNEXPLAINED", FAIL_THRESHOLD = "FAIL_THRESHOLD", FAIL_DATA_QUALITY = "FAIL_DATA_QUALITY",
            FAIL_SCHEMA = "FAIL_SCHEMA", FAIL_TRUNCATED = "FAIL_TRUNCATED";

    /** Verdict, reasons and per-feed numbers; returns the exit code. */
    @SuppressWarnings("unchecked")
    int evaluate(ReconJob job, Options o, Map<String, Object> report) throws Exception {
        Map<String, Object> th = o.thresholds == null ? Map.of() : json.readValue(Path.of(o.thresholds).toFile(), Map.class);
        Map<String, Object> rv = review.jobReview(job);
        List<String> reasons = new ArrayList<>();
        Set<String> failures = new LinkedHashSet<>();
        List<Map<String, Object>> feeds = new ArrayList<>();
        List<Map<String, Object>> schemaChanges = new ArrayList<>();
        long warnNew = 0, truncatedAllowed = 0;
        for (ReconSetup.Feed f : job.setup.feeds) {
            if (job.result(f.id) == null) continue;
            Map<String, Object> sum = ResultViews.summary(job.index(f.id), ResultViews.Scope.ALL);
            Map<String, Object> fr = (Map<String, Object>) ((Map<String, Object>) rv.get("feeds")).get(f.id);
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id);
            fm.put("name", f.config.name);
            fm.put("onDemand", f.onDemand);
            fm.put("status", job.feedStatus(f.id));
            if (f.onDemand) fm.put("partial", true);
            fm.put("summary", sum);
            fm.put("review", fr);
            feeds.add(fm);
            // schema: a compared column missing from the test run fails the run unless reviewed (expected / explained)
            // or allowed with {"allowSchemaChange": true}; new test-run columns only with {"allowNewColumns": false}
            boolean allowSchema = flag(th.get("allowSchemaChange"), f.id, false);
            boolean allowNew = flag(th.get("allowNewColumns"), f.id, true);
            long schemaIssues = n(fr.get("schemaIssues")), schemaUn = n(fr.get("schemaUnexplained"));
            for (Map<String, Object> sc : (List<Map<String, Object>>) fr.getOrDefault("schema", List.of())) {
                Map<String, Object> x = new LinkedHashMap<>(sc);
                x.put("feed", f.id);
                schemaChanges.add(x);
                boolean missing = "MISSING_IN_TEST_RUN".equals(sc.get("change"));
                boolean explained = Boolean.TRUE.equals(sc.get("explained"));
                if (explained) continue;
                String col = (String) sc.get("column");
                if (missing && !allowSchema) {
                    reasons.add(f.id + ": column " + col + " is in the baseline but missing from the test run (schema change); review it as "
                            + "expected, or allow with thresholds {\"allowSchemaChange\": true}");
                    failures.add(FAIL_SCHEMA);
                } else if (!missing && !allowNew) {
                    reasons.add(f.id + ": column " + col + " is new in the test run (schema change, not allowed by {\"allowNewColumns\": false})");
                    failures.add(FAIL_SCHEMA);
                } else if (!missing) {
                    reasons.add(f.id + ": column " + col + " is new in the test run (warning)");
                    warnNew++;
                } else reasons.add(f.id + ": column " + col + " is missing from the test run (allowed by allowSchemaChange)");
            }
            // data quality of the rows: errors / warnings fail the run unless the thresholds allow them (schema: above)
            String dq = job.result(f.id).rowDataQuality();
            String allowDq = text(th.get("allowDataQuality"), f.id);
            int allowed = allowDq == null ? 0 : switch (allowDq.toUpperCase(Locale.ROOT)) {
                case "WARNINGS" -> 1;
                case "ERRORS", "ALL" -> 2;
                default -> 0;
            };
            int level = "ERRORS".equals(dq) ? 2 : "WARNINGS".equals(dq) ? 1 : 0;
            if (level > allowed) {
                reasons.add(f.id + ": data quality " + dq + " (" + dqDetail((Map<String, Object>) sum.get("dataQuality"))
                        + "); allow with thresholds {\"allowDataQuality\": \"" + dq + "\"}");
                failures.add(FAIL_DATA_QUALITY);
            }
            long unexplained = ((Number) fr.get("unexplained")).longValue() - schemaUn;     // schema issues are judged above
            // rows with differences that the engine counted but did not keep (memory cap) cannot be reviewed row by
            // row: FAIL_TRUNCATED unless a whole-feed review covers them or the thresholds allow it
            long notKept = n(fr.get("rowsNotKept")), notKeptUn = n(fr.get("notKeptUnexplained"));
            if (notKeptUn > 0) {
                if (flag(th.get("allowTruncated"), f.id, false)) {
                    reasons.add(f.id + ": " + notKeptUn + " of " + fr.get("rowsWithIssues") + " row(s) with differences were not kept for row-level review "
                            + "(memory cap) and could not be checked against reviews; allowed by {\"allowTruncated\": true}");
                    unexplained -= notKeptUn;
                    truncatedAllowed += notKeptUn;
                } else {
                    reasons.add(f.id + ": " + notKeptUn + " of " + fr.get("rowsWithIssues") + " row(s) with differences were not kept for row-level review "
                            + "(memory cap), so they are unexplained; give the job more memory or raise recon.engine.detail-memory-fraction, "
                            + "review the whole dataset, or allow with thresholds {\"allowTruncated\": true}");
                    failures.add(FAIL_TRUNCATED);
                    unexplained -= notKeptUn;           // judged here, not again as FAIL_UNEXPLAINED
                }
            } else if (notKept > 0) {
                reasons.add(f.id + ": " + notKept + " row(s) with differences were not kept for row-level review (memory cap); covered by the review of the whole dataset");
            }
            long issues = ((Number) fr.get("rowsWithIssues")).longValue() - schemaIssues;
            Long maxUn = limit(th.get("maxUnexplainedRows"), f.id);
            long allowedUn = maxUn == null ? 0 : maxUn;
            if (unexplained > allowedUn) {
                reasons.add(f.id + ": " + unexplained + " row(s) with unexplained differences (allowed " + allowedUn + ")");
                failures.add(FAIL_UNEXPLAINED);
            }
            Long maxIssues = limit(th.get("maxRowsWithIssues"), f.id);
            if (maxIssues != null && issues > maxIssues) {
                reasons.add(f.id + ": " + issues + " row(s) with differences (allowed " + maxIssues + ")");
                failures.add(FAIL_THRESHOLD);
            }
            for (Map<String, Object> c : (List<Map<String, Object>>) sum.get("columns")) {
                String col = (String) c.get("column");
                BigDecimal maxTotal = decimal(th.get("maxAbsTotalDelta"), f.id + "." + col);
                if (maxTotal != null && c.get("totalDiff") != null) {
                    BigDecimal d = new BigDecimal((String) c.get("totalDiff")).abs();
                    if (d.compareTo(maxTotal) > 0) {
                        reasons.add(f.id + "." + col + ": |total change| " + d.toPlainString() + " exceeds " + maxTotal.toPlainString());
                        failures.add(FAIL_THRESHOLD);
                    }
                }
                BigDecimal maxRow = decimal(th.get("maxAbsRowDelta"), f.id + "." + col);
                if (maxRow != null) {
                    ResultIndex ix = job.index(f.id);
                    BigDecimal worst = BigDecimal.ZERO;
                    String at = null;
                    for (ResultIndex.Entry e : ix.all()) {
                        if (!e.hasIssue()) continue;
                        BigDecimal d = ix.delta(e, col);
                        if (d != null && d.abs().compareTo(worst) > 0) { worst = d.abs(); at = ResultViews.display(e.key()); }
                    }
                    if (worst.compareTo(maxRow) > 0) {
                        reasons.add(f.id + "." + col + ": row " + at + " changed by " + worst.toPlainString() + " (allowed " + maxRow.toPlainString() + ")");
                        failures.add(FAIL_THRESHOLD);
                    }
                }
            }
        }
        long totalUn = ((Number) rv.get("unexplained")).longValue();
        long totalIssues = ((Number) rv.get("rowsWithIssues")).longValue();
        report.put("name", job.setup.name);
        report.put("template", job.setup.template);
        report.put("templateVersion", job.setup.templateVersion);
        report.put("status", job.status.name());
        report.put("runBy", job.runBy);
        report.put("rowsWithIssues", totalIssues);
        report.put("unexplained", totalUn);
        report.put("thresholds", th);
        report.put("schemaChanges", schemaChanges);
        report.put("feeds", feeds);
        report.put("reasons", reasons);
        report.put("failures", new ArrayList<>(failures));
        report.put("rowsNotKept", rv.get("rowsNotKept"));
        report.put("notKeptUnexplained", rv.get("notKeptUnexplained"));
        // schema, then data quality, then rows not kept (they could not be reviewed at all), then unexplained, then
        // thresholds; never MATCH with a schema change left open
        String verdict = !failures.isEmpty() ? List.of(FAIL_SCHEMA, FAIL_DATA_QUALITY, FAIL_TRUNCATED, FAIL_UNEXPLAINED, FAIL_THRESHOLD).stream()
                .filter(failures::contains).findFirst().orElseThrow()
                : totalIssues == 0 && warnNew == 0 ? MATCH : totalUn == 0 && warnNew == 0 ? EXPLAINED : WITHIN;
        if (verdict.equals(WITHIN) && totalUn - truncatedAllowed > 0)
            reasons.add((totalUn - truncatedAllowed) + " issue(s) still unexplained, within the thresholds (" + th.get("maxUnexplainedRows") + ")");
        report.put("verdict", verdict);
        return failures.isEmpty() ? PASS : FAIL;
    }

    private static String dqDetail(Map<String, Object> dq) {
        if (dq == null) return "";
        List<String> p = new ArrayList<>();
        long dk = n(dq.get("duplicateKeysA")) + n(dq.get("duplicateKeysB"));
        if (dk > 0 && !Boolean.TRUE.equals(dq.get("duplicateKeysExpected"))) p.add(dk + " duplicate key(s)");
        long br = n(dq.get("badRowsA")) + n(dq.get("badRowsB"));
        if (br > 0) p.add(br + " malformed row(s)");
        long pe = n(dq.get("parseErrorsA")) + n(dq.get("parseErrorsB"));
        if (pe > 0) p.add(pe + " unparseable value(s)");
        long bk = n(dq.get("blankKeysA")) + n(dq.get("blankKeysB"));
        if (bk > 0) p.add(bk + " blank key(s)");
        return String.join(", ", p);
    }

    private static long n(Object o) { return o instanceof Number x ? x.longValue() : 0; }

    /** A boolean, or a map by feed id with "*" as default. */
    @SuppressWarnings("unchecked")
    private static boolean flag(Object spec, String feed, boolean dflt) {
        if (spec instanceof Map<?, ?> m) spec = ((Map<String, Object>) m).containsKey(feed) ? m.get(feed) : m.get("*");
        if (spec == null) return dflt;
        return spec instanceof Boolean b ? b : Boolean.parseBoolean(spec.toString());
    }

    /** A string, or a map by feed id with "*" as default. */
    @SuppressWarnings("unchecked")
    private static String text(Object spec, String feed) {
        if (spec == null) return null;
        if (spec instanceof Map<?, ?> m) {
            Object v = ((Map<String, Object>) m).containsKey(feed) ? m.get(feed) : m.get("*");
            return v == null ? null : v.toString();
        }
        return spec.toString();
    }

    /** A number, or a map by feed id with "*" as default. */
    @SuppressWarnings("unchecked")
    private static Long limit(Object spec, String feed) {
        if (spec == null) return null;
        if (spec instanceof Number n) return n.longValue();
        if (spec instanceof Map<?, ?> m) {
            Object v = ((Map<String, Object>) m).containsKey(feed) ? m.get(feed) : m.get("*");
            return v instanceof Number n ? n.longValue() : null;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static BigDecimal decimal(Object spec, String feedColumn) {
        if (!(spec instanceof Map<?, ?> m)) return null;
        Object v = ((Map<String, Object>) m).get(feedColumn);
        return v == null ? null : new BigDecimal(v.toString());
    }
}

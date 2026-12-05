package com.recon.template;

import com.recon.audit.AuditLog;
import com.recon.security.CurrentUser;
import com.recon.service.JobService;
import com.recon.service.ReconJob;
import com.recon.service.ReconSetup;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Saved reconciliation templates (versioned) and running them on new inputs. */
@Service
public class TemplateService {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_]+)(?::([^}]+))?}");

    private final TemplateStore store;
    private final JobService jobs;
    private final AuditLog audit;
    private final CurrentUser user;
    private final JsonMapper json;

    public TemplateService(TemplateStore store, JobService jobs, AuditLog audit, CurrentUser user, JsonMapper json) {
        this.store = store;
        this.jobs = jobs;
        this.audit = audit;
        this.user = user;
        this.json = json.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    }

    public TemplateStore store() { return store; }

    /** Body of POST /api/templates: a setup, or the id of a job whose setup to save. */
    public static class SaveRequest {
        public String name;
        public String comment;
        public ReconSetup setup;
        public String fromJob;
        /**
         * Optional new default sources per feed id, e.g. {"trades": {"baseline": "/nas/{date:yyyyMMdd}/trades_a.csv",
         * "testrun": "s3://risk/{date}/trades_b.csv"}}: paths with placeholders, so the template runs on tonight's files.
         */
        public Map<String, Map<String, String>> sources;
    }

    public Template save(SaveRequest req) {
        if (req.name == null || req.name.isBlank()) throw new IllegalArgumentException("Template name is required");
        ReconSetup s = req.setup;
        ReconJob from = null;
        if (s == null && req.fromJob != null) s = (from = jobs.get(req.fromJob)).setup;
        if (s == null) throw new IllegalArgumentException("Give setup (a ReconSetup) or fromJob (a reconciliation id)");
        s = copy(s);
        s.normalise();
        if (s.feeds.isEmpty()) throw new IllegalArgumentException("A template needs at least one feed");
        if (req.sources != null)
            for (var e : req.sources.entrySet()) {
                ReconSetup.Feed f = s.feed(e.getKey());
                if (f == null) throw new IllegalArgumentException("No feed " + e.getKey() + " in this setup");
                for (String side : List.of("baseline", "testrun")) {
                    String v = e.getValue() == null ? null : e.getValue().get(side);
                    if (v == null || v.isBlank()) continue;
                    if (v.chars().filter(c -> c == '{').count() != v.chars().filter(c -> c == '}').count())
                        throw new IllegalArgumentException(e.getKey() + " " + side + ": unbalanced { } in " + v);
                    if (side.equals("baseline")) f.baseline = v.trim(); else f.testrun = v.trim();
                }
            }
        if (from != null) jobs.requireReusableSources(from, s);   // e.g. local files of a CLI run: ask for paths now
        s.template = null;
        s.templateVersion = null;
        Template t = new Template();
        t.name = req.name.trim();
        t.comment = req.comment;
        t.savedBy = user.name();
        t.savedAt = java.time.Instant.now().toString();
        t.setup = s;
        try {
            store.save(t);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save template: " + e.getMessage(), e);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("template", t.name);
        d.put("version", t.version);
        d.put("comment", t.comment);
        d.put("fromJob", req.fromJob);
        d.put("setup", t.setup);
        audit.record("TEMPLATE_SAVED", req.fromJob, t.savedBy, d);
        return t;
    }

    private ReconSetup copy(ReconSetup s) {
        return json.readValue(json.writeValueAsBytes(s), ReconSetup.class);
    }

    /** Summary of every template: name, latest version, versions, savedBy/At of the latest, feeds, rule count. */
    public List<Map<String, Object>> list() throws IOException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : store.index().entrySet()) {
            List<Integer> vs = e.getValue();
            Template t;
            try {
                t = store.get(e.getKey(), vs.get(vs.size() - 1));
            } catch (Exception ex) {
                continue;
            }
            out.add(summary(t, vs));
        }
        return out;
    }

    public Map<String, Object> summary(Template t, List<Integer> versions) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", t.name);
        m.put("version", t.version);
        m.put("versions", versions);
        m.put("savedBy", t.savedBy);
        m.put("savedAt", t.savedAt);
        m.put("comment", t.comment);
        m.put("feeds", t.setup == null ? List.of() : t.setup.feeds.stream().map(f -> {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id);
            fm.put("name", f.config == null ? f.id : f.config.name);
            fm.put("baseline", f.baseline);
            fm.put("testrun", f.testrun);
            fm.put("onDemand", f.onDemand);
            return fm;
        }).toList());
        m.put("rules", store.rules(t.name).size());
        return m;
    }

    /** Body of POST /api/templates/{name}/run. */
    public static class RunRequest {
        /** Template version (default latest). */
        public Integer version;
        /** New inputs per feed id: {"trades": {"baseline": "...", "testrun": "..."}}; feeds not listed keep the template's. */
        public Map<String, Map<String, String>> sources = new LinkedHashMap<>();
        /** Placeholder values: {date} (default today, yyyy-MM-dd) and any {name} used in source references. */
        public Map<String, String> params = new LinkedHashMap<>();
        /** Name of the run (default: template name + date). */
        public String name;
    }

    public ReconJob run(String name, RunRequest req) {
        Template t;
        try {
            t = store.get(name, req.version);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ReconSetup s = prepare(t, req);
        return jobs.submit(s, user.name());
    }

    /** The setup a template run will use: copy, new sources, placeholders resolved, template recorded. */
    public ReconSetup prepare(Template t, RunRequest req) {
        ReconSetup s = copy(t.setup);
        Map<String, String> params = new LinkedHashMap<>(req.params == null ? Map.of() : req.params);
        params.putIfAbsent("date", LocalDate.now().toString());
        if (req.sources != null)
            for (var e : req.sources.entrySet()) {
                ReconSetup.Feed f = s.feed(e.getKey());
                if (f == null) throw new IllegalArgumentException("Template " + t.name + " has no feed " + e.getKey() + " (feeds: "
                        + s.feeds.stream().map(x -> x.id).toList() + ")");
                if (e.getValue().get("baseline") != null) f.baseline = e.getValue().get("baseline");
                if (e.getValue().get("testrun") != null) f.testrun = e.getValue().get("testrun");
            }
        for (ReconSetup.Feed f : s.feeds) {
            f.baseline = resolve(f.baseline, params);
            f.testrun = resolve(f.testrun, params);
        }
        s.template = t.name;
        s.templateVersion = t.version;
        s.name = req.name != null && !req.name.isBlank() ? req.name : t.name + " " + params.get("date");
        return s;
    }

    /** Replaces {date}, {date:yyyyMMdd} and {param} placeholders. */
    static String resolve(String ref, Map<String, String> params) {
        if (ref == null) return null;
        Matcher m = PLACEHOLDER.matcher(ref);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String k = m.group(1), fmt = m.group(2);
            String v = params.get(k);
            if (v == null) throw new IllegalArgumentException("No value for placeholder {" + k + "} in " + ref + " (pass it in params)");
            if (fmt != null) {
                try {
                    v = LocalDate.parse(v).format(DateTimeFormatter.ofPattern(fmt));
                } catch (Exception e) {
                    throw new IllegalArgumentException("Cannot format {" + k + ":" + fmt + "} with value " + v + ": " + e.getMessage());
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    public void delete(String name) {
        try {
            List<Integer> vs = store.versions(name);
            store.delete(name);
            audit.record("TEMPLATE_DELETED", null, Map.of("template", name, "versions", vs));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public boolean deleteRule(String name, String ruleId) {
        try {
            synchronized (store) {
                List<TemplateRule> rules = store.rules(name);
                Optional<TemplateRule> r = rules.stream().filter(x -> x.id.equals(ruleId)).findFirst();
                if (r.isEmpty()) throw new NoSuchElementException("Template " + name + " has no rule " + ruleId);
                rules.remove(r.get());
                store.saveRules(name, rules);
                audit.record("RULE_DELETED", null, Map.of("template", name, "rule", r.get()));
            }
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

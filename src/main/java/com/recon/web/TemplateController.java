package com.recon.web;

import com.recon.review.ReviewEvent;
import com.recon.review.ReviewService;
import com.recon.template.Template;
import com.recon.template.TemplateRule;
import com.recon.template.TemplateService;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.*;

/** Saved reconciliation templates: versions, runs on new inputs, explanation rules. */
@RestController
@RequestMapping("/api/templates")
public class TemplateController {
    private final TemplateService templates;
    private final ReviewService review;
    private final JobJson jobJson;

    public TemplateController(TemplateService templates, ReviewService review, JobJson jobJson) {
        this.templates = templates;
        this.review = review;
        this.jobJson = jobJson;
    }

    @GetMapping
    public List<Map<String, Object>> list() throws IOException { return templates.list(); }

    /** Save a new version: {name, comment, setup} or {name, comment, fromJob}. */
    @PostMapping
    public Map<String, Object> save(@RequestBody TemplateService.SaveRequest req) throws IOException {
        Template t = templates.save(req);
        return templates.summary(t, templates.store().versions(t.name));
    }

    /** One version (default latest) with its full setup. */
    @GetMapping("/{name}")
    public Template get(@PathVariable String name, @RequestParam(required = false) Integer version) throws IOException {
        return templates.store().get(name, version);
    }

    @GetMapping("/{name}/versions")
    public List<Map<String, Object>> versions(@PathVariable String name) throws IOException {
        List<Integer> vs = templates.store().versions(name);
        if (vs.isEmpty()) throw new NoSuchElementException("No template " + name);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = vs.size() - 1; i >= 0; i--) {
            Template t = templates.store().get(name, vs.get(i));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", t.version);
            m.put("savedBy", t.savedBy);
            m.put("savedAt", t.savedAt);
            m.put("comment", t.comment);
            m.put("feeds", t.setup == null ? 0 : t.setup.feeds.size());
            m.put("links", t.setup == null ? 0 : t.setup.links.size());
            out.add(m);
        }
        return out;
    }

    @DeleteMapping("/{name}")
    public Map<String, Object> delete(@PathVariable String name) {
        templates.delete(name);
        return Map.of("deleted", name);
    }

    /** Run a template: {version?, sources: {feedId: {baseline, testrun}}, params: {date: ...}, name?}. */
    @PostMapping("/{name}/run")
    public Map<String, Object> run(@PathVariable String name, @RequestBody(required = false) TemplateService.RunRequest req) {
        return jobJson.map(templates.run(name, req == null ? new TemplateService.RunRequest() : req), false);
    }

    @GetMapping("/{name}/rules")
    public List<TemplateRule> rules(@PathVariable String name) throws IOException {
        if (templates.store().versions(name).isEmpty()) throw new NoSuchElementException("No template " + name);
        return templates.store().rules(name);
    }

    /** A rule added by hand: needs a per-row band on a measure (measure + minDelta and/or maxDelta); expires optional. */
    public record RuleRequest(ReviewEvent.Target target, String status, String comment, String ticket,
                              String measure, Double minDelta, Double maxDelta, String expires) {}

    @PostMapping("/{name}/rules")
    public TemplateRule addRule(@PathVariable String name, @RequestBody RuleRequest req) {
        if (req.target() == null) throw new IllegalArgumentException("target is required");
        return review.addRule(name, req.target(), req.status(), req.comment(), req.ticket(),
                req.measure(), req.minDelta(), req.maxDelta(), req.expires());
    }

    @DeleteMapping("/{name}/rules/{ruleId}")
    public Map<String, Object> deleteRule(@PathVariable String name, @PathVariable String ruleId) {
        templates.deleteRule(name, ruleId);
        return Map.of("deleted", ruleId);
    }
}

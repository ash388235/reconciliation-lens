package com.recon.web;

import com.recon.review.ReviewService;
import com.recon.service.ReconJob;
import com.recon.service.ReconSetup;
import com.recon.service.ResultViews;
import org.springframework.stereotype.Component;

import java.util.*;

/** JSON view of a job, shared by the job and template endpoints. */
@Component
public class JobJson {
    private final ReviewService review;

    public JobJson(ReviewService review) { this.review = review; }

    public Map<String, Object> map(ReconJob j, boolean full) { return map(j, full, false); }

    public Map<String, Object> map(ReconJob j, boolean full, boolean withSignoff) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.id);
        m.put("name", j.setup.name);
        m.put("status", j.status);
        m.put("message", j.message);
        m.put("error", j.error);
        m.put("created", j.created.toString());
        m.put("started", j.started == null ? null : j.started.toString());
        m.put("finished", j.finished == null ? null : j.finished.toString());
        m.put("runBy", j.runBy);
        if (!j.runIdentities.isEmpty()) m.put("runIdentities", j.runIdentities);
        if (j.cancelledBy != null) m.put("cancelledBy", j.cancelledBy);
        m.put("appVersion", j.appVersion);
        m.put("template", j.setup.template);
        m.put("templateVersion", j.setup.templateVersion);
        Map<String, Object> rv = null;
        if (full && j.status == ReconJob.Status.DONE) rv = review.jobReview(j);
        List<Map<String, Object>> feeds = new ArrayList<>();
        for (ReconSetup.Feed f : j.setup.feeds) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("id", f.id);
            fm.put("name", f.config.name);
            fm.put("keyColumns", f.config.keyColumns);
            String st = j.feedStatus(f.id);
            if (st != null) fm.put("status", st);
            Map<String, Object> od = j.onDemandInfo(f.id);
            if (od != null) fm.putAll(od);
            if (full) {
                ReconJob.FeedState fs = j.feeds.get(f.id);
                if (fs != null) {
                    fm.put("baseline", fs.baseline);
                    fm.put("testrun", fs.testrun);
                }
            }
            if (full && j.status == ReconJob.Status.DONE && j.result(f.id) != null) {
                Map<String, Object> sm = ResultViews.summary(j.index(f.id), ResultViews.Scope.ALL);
                if (od != null) {
                    sm.putAll(od);
                    sm.put("status", j.feedStatus(f.id));
                    sm.put("partial", true);
                }
                Object fr = rv == null ? null : ((Map<?, ?>) rv.get("feeds")).get(f.id);
                if (fr != null) sm.put("review", fr);
                fm.put("summary", sm);
            }
            feeds.add(fm);
        }
        m.put("feeds", feeds);
        m.put("links", j.setup.links);
        if (rv != null) {
            Map<String, Object> r = new LinkedHashMap<>(rv);
            r.remove("feeds");
            m.put("review", r);
        } else if (withSignoff && j.status == ReconJob.Status.DONE) {
            m.put("signoff", review.signoffSummary(j));
        }
        if (full) {
            m.put("setup", j.setup);
            m.put("log", j.logCopy());
        }
        return m;
    }
}

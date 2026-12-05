package com.recon.audit;

import com.recon.service.JobService;
import com.recon.service.ReconJob;
import com.recon.service.ReconSetup;
import org.springframework.stereotype.Component;

import java.util.*;

/** Writes JOB_SUBMITTED and JOB_FINISHED audit events (who, version, full setup, input fingerprints). */
@Component
public class JobAuditListener implements JobService.JobListener {
    private final AuditLog audit;

    public JobAuditListener(AuditLog audit, JobService jobs) {
        this.audit = audit;
        jobs.addListener(this);
    }

    @Override
    public void submitted(ReconJob job) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", job.setup.name);
        d.put("appVersion", job.appVersion);
        if (!job.runIdentities.isEmpty()) d.put("runIdentities", job.runIdentities);
        if (job.setup.template != null) {
            d.put("template", job.setup.template);
            d.put("templateVersion", job.setup.templateVersion);
        }
        d.put("setup", job.setup);
        audit.record("JOB_SUBMITTED", job.id, job.runBy, d);
    }

    @Override
    public void finished(ReconJob job) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("status", job.status.name());
        if (job.error != null) d.put("error", job.error);
        if (job.cancelledBy != null) d.put("cancelledBy", job.cancelledBy);
        d.put("started", job.started == null ? null : job.started.toString());
        d.put("finished", job.finished == null ? null : job.finished.toString());
        Map<String, Object> feeds = new LinkedHashMap<>();
        for (ReconSetup.Feed f : job.setup.feeds) {
            ReconJob.FeedState fs = job.feeds.get(f.id);
            if (fs == null) continue;
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("status", fs.status);
            fm.put("baseline", fs.baseline);
            fm.put("testrun", fs.testrun);
            feeds.put(f.id, fm);
        }
        d.put("feeds", feeds);
        audit.record("JOB_FINISHED", job.id, job.runBy, d);
    }
}

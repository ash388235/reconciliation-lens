package com.recon.audit;

import com.recon.security.CurrentUser;
import com.recon.store.NodeIdentity;
import com.recon.store.ResultStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Append-only audit trail (JSON lines) in the result store, next to the jobs it describes:
 * {@code _audit/events/<yyyy-MM-dd>/<node>.jsonl}. Each server appends only to its own file, so several servers can
 * share a NAS or S3 store. Events: JOB_SUBMITTED, JOB_FINISHED, JOB_DELETED, ANNOTATION, SIGNOFF, TEMPLATE_SAVED,
 * TEMPLATE_DELETED, RULE_SAVED, RULE_DELETED, RULE_APPLIED, FEED_SAVED, FEED_DELETED, EXPORT.
 * Nothing is ever rewritten or deleted through the API (deleting a job keeps its audit events).
 */
@Service
public class AuditLog {
    private static final Logger log = LoggerFactory.getLogger(AuditLog.class);
    public static final String AREA = "_audit";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC);

    private final ResultStore store;
    private final JsonMapper json;
    private final CurrentUser user;

    public AuditLog(ResultStore store, JsonMapper json, CurrentUser user) {
        this.store = store;
        this.json = json;
        this.user = user;
    }

    /** Records an event by the current user. Never throws (a failure is logged). */
    public Map<String, Object> record(String type, String jobId, Map<String, Object> details) {
        return record(type, jobId, user.name(), details);
    }

    public Map<String, Object> record(String type, String jobId, String who, Map<String, Object> details) {
        Map<String, Object> e = new LinkedHashMap<>();
        Instant now = Instant.now();
        e.put("at", now.toString());
        e.put("type", type);
        e.put("user", who);
        if (jobId != null) e.put("jobId", jobId);
        e.put("node", NodeIdentity.NAME);
        if (details != null) e.put("details", details);
        try {
            byte[] line = (json.writeValueAsString(e) + "\n").getBytes(StandardCharsets.UTF_8);
            synchronized (this) {
                store.append(AREA, "events/" + DAY.format(now) + "/" + NodeIdentity.NAME + ".jsonl", line);
            }
        } catch (Exception ex) {
            log.error("Could not write audit event {} for {}: {}", type, jobId, ex.toString());
        }
        return e;
    }

    /** Newest first, optionally only one job's / one type's events. */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> read(String jobId, String type, int limit) throws IOException {
        List<String> files = new ArrayList<>(store.list(AREA, "events/"));
        Map<String, List<String>> byDay = new TreeMap<>(Comparator.reverseOrder());
        for (String f : files) {
            String[] p = f.split("/");
            if (p.length == 3) byDay.computeIfAbsent(p[1], k -> new ArrayList<>()).add(f);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (List<String> day : byDay.values()) {
            List<Map<String, Object>> events = new ArrayList<>();
            for (String f : day) {
                try (InputStream in = store.open(AREA, f);
                     BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (line.isBlank()) continue;
                        try {
                            Map<String, Object> e = json.readValue(line, Map.class);
                            if (jobId != null && !jobId.equals(e.get("jobId"))) continue;
                            if (type != null && !type.equalsIgnoreCase(String.valueOf(e.get("type")))) continue;
                            events.add(e);
                        } catch (Exception bad) {
                            log.debug("Skipping unreadable audit line in {}", f);
                        }
                    }
                }
            }
            events.sort(Comparator.comparing((Map<String, Object> e) -> String.valueOf(e.get("at"))).reversed());
            out.addAll(events);
            if (out.size() >= limit) break;
        }
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }
}

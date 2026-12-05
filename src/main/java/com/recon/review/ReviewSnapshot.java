package com.recon.review;

import java.util.*;
import java.util.function.Supplier;

/** Current review state of one job (latest annotation per target, latest sign-off), built from its review log. */
public final class ReviewSnapshot {
    public static final List<String> STATUSES = List.of("EXPECTED", "EXPLAINED", "DEFECT", "OPEN");
    public static final ReviewSnapshot EMPTY = new ReviewSnapshot(List.of());

    /** Effective review state of a row: the annotation that applies and through which target type. */
    public record Effective(String status, String via, ReviewEvent annotation) {
        public boolean explained() { return "EXPECTED".equals(status) || "EXPLAINED".equals(status); }

        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", status);
            m.put("via", via);
            if (annotation != null) {
                m.put("id", annotation.id);
                m.put("comment", annotation.comment);
                m.put("ticket", annotation.ticket);
                m.put("author", annotation.author);
                m.put("at", annotation.at);
                if (annotation.ruleId != null) m.put("ruleId", annotation.ruleId);
            }
            return m;
        }
    }

    /** How a row is explained by /explain: its driver id and the ids ("feed/displayKey") of its root-cause rows. */
    public record DriverInfo(String driverId, List<String> rootIds) {}

    private final List<ReviewEvent> events;
    private final Map<String, Map<String, ReviewEvent>> rows = new HashMap<>();
    private final Map<String, ReviewEvent> feeds = new HashMap<>();
    private final Map<String, Map<String, ReviewEvent>> drivers = new HashMap<>();
    private final Map<String, ReviewEvent> causes = new HashMap<>();
    private ReviewEvent signoff;

    public ReviewSnapshot(List<ReviewEvent> events) {
        this.events = List.copyOf(events);
        for (ReviewEvent e : events) {
            if (ReviewEvent.SIGNOFF.equals(e.kind)) { signoff = e; continue; }
            if (e.target == null || e.target.feed == null) continue;
            switch (e.target.type) {
                case "ROW" -> rows.computeIfAbsent(e.target.feed, k -> new HashMap<>()).put(e.target.key, e);
                case "FEED" -> feeds.put(e.target.feed, e);
                case "DRIVER" -> drivers.computeIfAbsent(e.target.feed, k -> new HashMap<>()).put(e.target.driver, e);
                case "CAUSE" -> causes.put(causeId(e.target.feed, e.target.key), e);
                default -> { }
            }
        }
    }

    /** Id of a root-cause row as used in driver ids: feed + "/" + key with values joined by '|'. */
    public static String causeId(String feed, String rawKey) {
        return feed + "/" + (rawKey == null ? "" : rawKey.replace('\u001F', '|'));
    }

    public List<ReviewEvent> events() { return events; }

    public ReviewEvent signoff() { return signoff; }

    public boolean approved() { return signoff != null && "APPROVED".equals(signoff.decision); }

    /** True if any DRIVER or CAUSE annotation exists (rows then need their driver to know their status). */
    public boolean needsDrivers() { return !drivers.isEmpty() || !causes.isEmpty(); }

    public boolean isEmpty() { return rows.isEmpty() && feeds.isEmpty() && drivers.isEmpty() && causes.isEmpty(); }

    public ReviewEvent row(String feed, String key) {
        Map<String, ReviewEvent> m = rows.get(feed);
        return m == null ? null : m.get(key);
    }

    public ReviewEvent feed(String feed) { return feeds.get(feed); }

    public ReviewEvent driver(String feed, String driverId) {
        Map<String, ReviewEvent> m = drivers.get(feed);
        return m == null || driverId == null ? null : m.get(driverId);
    }

    public ReviewEvent cause(String causeId) { return causes.get(causeId); }

    /**
     * Combined CAUSE annotation over a set of root causes: applies only when every root is annotated;
     * a DEFECT or OPEN root wins over EXPLAINED / EXPECTED. Null otherwise.
     */
    public Effective causes(List<String> rootIds) {
        if (rootIds == null || rootIds.isEmpty() || causes.isEmpty()) return null;
        ReviewEvent worst = null;
        for (String id : rootIds) {
            ReviewEvent e = causes.get(id);
            if (e == null) return null;
            if (worst == null || rank(e.status) > rank(worst.status)) worst = e;
        }
        return new Effective(worst.status, "CAUSE", worst);
    }

    private static int rank(String s) {
        return switch (s) { case "DEFECT" -> 3; case "OPEN" -> 2; case "EXPLAINED" -> 1; default -> 0; };
    }

    /** Effective status of a row: ROW annotation, else its DRIVER, else its CAUSEs, else the FEED. Null if none. */
    public Effective effective(String feed, String key, Supplier<DriverInfo> driver) {
        ReviewEvent r = row(feed, key);
        if (r != null) return new Effective(r.status, "ROW", r);
        if (needsDrivers() && driver != null) {
            DriverInfo d = driver.get();
            if (d != null) {
                ReviewEvent dr = driver(feed, d.driverId());
                if (dr != null) return new Effective(dr.status, "DRIVER", dr);
                Effective c = causes(d.rootIds());
                if (c != null) return c;
            }
        }
        ReviewEvent f = feeds.get(feed);
        return f == null ? null : new Effective(f.status, "FEED", f);
    }

    /** Counts by effective status over rows with issues. */
    public static final class Counter {
        private final Map<String, Long> by = new LinkedHashMap<>();
        private long issues, unexplained;

        public Counter() {
            for (String s : STATUSES) by.put(s, 0L);
            by.put("UNREVIEWED", 0L);
        }

        public void add(Effective e) {
            issues++;
            by.merge(e == null ? "UNREVIEWED" : e.status(), 1L, Long::sum);
            if (e == null || !e.explained()) unexplained++;
        }

        public long unexplained() { return unexplained; }

        public Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>(by);
            m.put("rowsWithIssues", issues);
            m.put("unexplained", unexplained);
            m.put("explained", issues - unexplained);
            return m;
        }
    }
}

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
    public record DriverInfo(String driverId, List<String> rootIds, String selfId, List<String> ownInputs, Set<String> derived) {
        public DriverInfo(String driverId, List<String> rootIds) { this(driverId, rootIds, null, null, null); }

        /** A row that changed because of reference rows (rootIds) AND its own input columns (ownInputs). */
        public static DriverInfo mixed(String driverId, List<String> refRoots, String selfId, List<String> ownInputs, Set<String> derived) {
            return new DriverInfo(driverId, refRoots, selfId, ownInputs, derived);
        }

        public boolean isMixed() { return ownInputs != null; }
    }

    private final List<ReviewEvent> events;
    private final Map<String, Map<String, ReviewEvent>> rows = new HashMap<>();
    private final Map<String, ReviewEvent> feeds = new HashMap<>();
    private final Map<String, Map<String, ReviewEvent>> drivers = new HashMap<>();
    private final Map<String, ReviewEvent> causes = new HashMap<>();
    /** Reviews of stale-data warnings: feed + key + warning id (driver field, e.g. STALE:trades__collateral). */
    private final Map<String, ReviewEvent> warnings = new HashMap<>();
    /** Reviews of schema changes: feed + column (key field), e.g. a column missing from the test run. */
    private final Map<String, ReviewEvent> schema = new HashMap<>();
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
                case "WARNING" -> warnings.put(e.target.feed + "\u0000" + e.target.key + "\u0000" + e.target.driver, e);
                case "SCHEMA" -> schema.put(e.target.feed + "\u0000" + e.target.key, e);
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

    /** Effective review of a schema change (a column of a feed): its SCHEMA review, else the FEED review. Null if none. */
    public Effective schema(String feed, String column) {
        ReviewEvent e = schema.get(feed + "\u0000" + column);
        return e != null ? new Effective(e.status, "SCHEMA", e) : feedEffective(feed);
    }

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

    /** Latest review of a stale-data warning on a reference row (null if none). */
    public ReviewEvent warning(String feed, String key, String warningId) {
        return warnings.get(feed + "\u0000" + key + "\u0000" + warningId);
    }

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
        Effective own = effectiveOwn(feed, key, driver);
        return own != null ? own : feedEffective(feed);
    }

    /** ROW annotation, else DRIVER, else CAUSEs (without the FEED fallback). Null if none. */
    public Effective effectiveOwn(String feed, String key, Supplier<DriverInfo> driver) {
        ReviewEvent r = row(feed, key);
        if (r != null) return new Effective(r.status, "ROW", r);
        if (needsDrivers() && driver != null) {
            DriverInfo d = driver.get();
            if (d != null) {
                ReviewEvent dr = driver(feed, d.driverId());
                if (dr != null) return new Effective(dr.status, "DRIVER", dr);
                if (d.isMixed()) return mixed(feed, d);
                Effective c = causes(d.rootIds());
                if (c != null) return c;
            }
        }
        return null;
    }

    /**
     * A MIXED row is explained by its parts: every reference root has a CAUSE review AND its own change is reviewed,
     * either as a CAUSE on the row itself or by a DRIVER review of an own-change bucket with the same own input columns
     * (e.g. OWN:risk_weight_pct,rwa covers own input risk_weight_pct when rwa is derived). The worse status wins.
     */
    private Effective mixed(String feed, DriverInfo d) {
        Effective ref = causes(d.rootIds());
        if (ref == null) return null;
        ReviewEvent own = d.selfId() == null ? null : causes.get(d.selfId());
        if (own == null) {
            Map<String, ReviewEvent> m = drivers.get(feed);
            Set<String> want = new HashSet<>(d.ownInputs());
            if (m != null) for (Map.Entry<String, ReviewEvent> x : m.entrySet()) {
                if (!x.getKey().startsWith("OWN:")) continue;
                Set<String> cols = new HashSet<>(Arrays.asList(x.getKey().substring(4).split(",")));
                if (d.derived() != null) cols.removeAll(d.derived());
                if (cols.equals(want) && (own == null || x.getValue().at.compareTo(own.at) > 0)) own = x.getValue();
            }
        }
        if (own == null) return null;
        return rank(own.status) > rank(ref.status()) ? new Effective(own.status, "CAUSE", own) : ref;
    }

    /** The FEED annotation of a feed as an effective status (null if none). */
    public Effective feedEffective(String feed) {
        ReviewEvent f = feeds.get(feed);
        return f == null ? null : new Effective(f.status, "FEED", f);
    }

    static int severity(String s) { return rank(s); }

    /** Counts by effective status over rows with issues. */
    public static final class Counter {
        private final Map<String, Long> by = new LinkedHashMap<>();
        private long issues, unexplained;

        public Counter() {
            for (String s : STATUSES) by.put(s, 0L);
            by.put("UNREVIEWED", 0L);
        }

        public void add(Effective e) { add(e, 1); }

        /** n rows with the same effective review (e.g. rows not kept as detail rows, covered only by a FEED review). */
        public void add(Effective e, long n) {
            if (n <= 0) return;
            issues += n;
            by.merge(e == null ? "UNREVIEWED" : e.status(), n, Long::sum);
            if (e == null || !e.explained()) unexplained += n;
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

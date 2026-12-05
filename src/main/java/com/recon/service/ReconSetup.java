package com.recon.service;

import com.recon.engine.FeedConfig;

import java.util.ArrayList;
import java.util.List;

/**
 * One reconciliation: a set of feeds (each diffed baseline vs test run) and the links between them.
 *
 * A link from feed X to feed Y says "a row of X relates to the rows of Y whose toColumns equal X's fromColumns".
 * That covers both directions of a data lineage:
 *   portfolio -> trades     fromColumns [portfolio_id] (portfolio key)   toColumns [portfolio_id] on trades  (one to many)
 *   trades    -> collateral fromColumns [collateral_id] on trades        toColumns [collateral_id] (collateral key) (many to one)
 *   collateral-> securities fromColumns [security_id]                    toColumns [security_id]
 * The first feed is the top level (where users start), drill-down follows the links.
 */
public class ReconSetup {
    public String name;
    /** Set when the job was started from a saved template: its name and version (rules of that template apply). */
    public String template;
    public Integer templateVersion;
    public List<Feed> feeds = new ArrayList<>();
    public List<Link> links = new ArrayList<>();

    public static class Feed {
        /** Short id used in links and URLs, e.g. "portfolio". Defaults to the feed config name. */
        public String id;
        public FeedConfig config;
        /**
         * Source references of the two inputs: an upload id, a server / NAS path under recon.input-root
         * ("file:/nas/x.csv" or "/nas/x.csv"), or an S3 object ("s3://bucket/key.csv").
         */
        public String baseline;
        public String testrun;
        /**
         * Not diffed when the job runs; diffed only for the rows somebody drills into (rows linked to the
         * requested values), and the partial result grows as more is requested. For big linked / reference feeds.
         */
        public boolean onDemand;
        /**
         * Optional: columns of this feed computed from other columns of the same row (e.g. ead, rwa from
         * collateral_value and risk_weight_pct). A row whose only changes besides a reference-driven column are these is
         * explained by the reference; any other changed column is an own (input) change. Null = inferred (see
         * docs/USER_GUIDE.md, "How causes are attributed").
         */
        public List<String> derivedColumns;
        /**
         * Columns only in the test run (not ignored): WARN (default) shows them as a schema warning without counting
         * them as an issue; ERROR counts each as an unexplained schema issue (like a column missing from the test run).
         * A compared column missing from the test run is always a schema issue.
         */
        public String newColumns;

        /** True when new test-run columns count as schema issues (newColumns = ERROR). */
        public boolean newColumnsAreIssues() { return newColumns != null && newColumns.trim().equalsIgnoreCase("ERROR"); }
    }

    public static class Link {
        public String id;
        public String from;
        public String to;
        public List<String> fromColumns = new ArrayList<>();
        public List<String> toColumns = new ArrayList<>();
        /** Optional label shown in the UI, e.g. "trades in portfolio" or "collateral used". */
        public String label;
        /**
         * Optional, for reference (lookup) links: the columns of the FROM feed whose values depend on the referenced
         * row, e.g. trades -> collateral: [collateral_value]; collateral -> securities: [market_value, adjusted_value].
         * A referencing row counts as changed by the reference only when one of these changed. Null or empty = inferred
         * from the data (columns that change almost only in rows whose referenced row changed).
         */
        public List<String> dependentColumns;
    }

    // ---- legacy two-level shape (still accepted by the API) ----
    public FeedConfig parent;
    public FeedConfig child;
    public List<String> linkColumns;
    public String parentBaseline, parentTestrun, childBaseline, childTestrun;

    public Feed feed(String id) {
        for (Feed f : feeds) if (f.id.equals(id)) return f;
        return null;
    }

    public Link link(String id) {
        for (Link l : links) if (l.id.equals(id)) return l;
        return null;
    }

    /** Converts the legacy parent/child shape and fills in default ids. */
    public void normalise() {
        if (feeds.isEmpty() && parent != null) {
            Feed p = new Feed();
            p.config = parent; p.baseline = parentBaseline; p.testrun = parentTestrun;
            feeds.add(p);
            if (child != null) {
                Feed c = new Feed();
                c.config = child; c.baseline = childBaseline; c.testrun = childTestrun;
                feeds.add(c);
            }
        }
        for (int i = 0; i < feeds.size(); i++) {
            Feed f = feeds.get(i);
            if (f.config == null) throw new IllegalArgumentException("Feed " + (i + 1) + " has no configuration");
            if (f.id == null || f.id.isBlank()) f.id = f.config.name != null && !f.config.name.isBlank() ? f.config.name : "feed" + (i + 1);
            f.id = f.id.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        }
        if (links.isEmpty() && child != null && feeds.size() == 2 && linkColumns != null && !linkColumns.isEmpty()) {
            Link l = new Link();
            l.from = feeds.get(0).id; l.to = feeds.get(1).id;
            l.fromColumns = new ArrayList<>(parent.keyColumns);
            l.toColumns = new ArrayList<>(linkColumns);
            links.add(l);
        }
        for (Link l : links) {
            if (l.id == null || l.id.isBlank()) l.id = l.from + "__" + l.to;
            l.id = l.id.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        }
        parent = null; child = null; linkColumns = null;
        parentBaseline = parentTestrun = childBaseline = childTestrun = null;
    }

    public List<Link> linksFrom(String feedId) {
        return links.stream().filter(l -> l.from.equals(feedId)).toList();
    }

    public List<Link> linksTo(String feedId) {
        return links.stream().filter(l -> l.to.equals(feedId)).toList();
    }

    /** Grouping name on the "to" feed of a link. */
    public static String toGrouping(Link l) { return l.id; }

    /** Grouping name on the "from" feed of a link (reverse lookup: which rows of X point at a given Y key). */
    public static String fromGrouping(Link l) { return l.id + "~from"; }
}

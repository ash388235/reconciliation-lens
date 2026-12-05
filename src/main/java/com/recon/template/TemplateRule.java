package com.recon.template;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.recon.review.ReviewEvent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An explanation rule saved on a template: on every new run of the template, the matching target
 * (feed + row key, feed + root cause, feed + driver id, or a whole feed) is annotated automatically, but only when
 * the difference is still the one that was reviewed.
 *
 * <ul>
 *   <li>{@link #rows}: the reviewed values per row key (captured when the rule is saved from a review). A row of a new
 *   run gets the rule's status only if it has the same kind of difference (changed / removed / added), the same changed
 *   columns and, per changed column, the same baseline and test-run values (exact), or a change (B - A) within
 *   {@link #band} of the reviewed change. Otherwise it is annotated OPEN ("rule matched but difference changed").
 *   ROW and CAUSE rules hold one key; DRIVER and FEED rules hold the rows they covered when reviewed (other rows of
 *   that cause stay unexplained).</li>
 *   <li>Rules added by hand (no reviewed values) need a per-row band on a measure: {@link #measure} with
 *   {@link #minDelta} / {@link #maxDelta}; rows outside the band are annotated OPEN.</li>
 *   <li>{@link #expires}: ISO date after which the rule is no longer applied.</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TemplateRule {
    public String id;
    public ReviewEvent.Target target;
    /** Status given to matches (default EXPECTED). */
    public String status = "EXPECTED";
    public String comment;
    public String ticket;
    public String author;
    public String created;
    /** Job the rule was created from (if saved from an annotation). */
    public String sourceJob;
    /** Annotation the rule was created from (if saved from an existing annotation). */
    public String sourceAnnotation;

    /** Reviewed values: raw key -> values (null for rules added by hand). */
    public Map<String, RowValues> rows;
    /** Tolerance around the reviewed change; null = the same values exactly. */
    public Band band;
    /** Rules added by hand: numeric column whose per-row change (B - A) must lie in [minDelta, maxDelta]. */
    public String measure;
    public Double minDelta, maxDelta;
    /** Last day the rule applies (yyyy-MM-dd), or null. */
    public String expires;

    /** What a reviewed row looked like: its status (DIFF, ONLY_A, ONLY_B, DUPLICATE) and column -> [A, B]. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RowValues {
        public String status;
        public Map<String, String[]> values = new LinkedHashMap<>();
    }

    /** A new change (B - A) matches when |new - reviewed| <= max(abs, pct% of |reviewed|). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Band {
        public Double abs;
        public Double pct;
    }
}

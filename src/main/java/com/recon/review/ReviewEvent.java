package com.recon.review;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One entry of a job's append-only review log: an annotation (kind ANNOTATION) or a sign-off decision
 * (kind SIGNOFF). Nothing is ever changed or removed; the latest entry for a target is its current state.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ReviewEvent {
    public static final String ANNOTATION = "ANNOTATION";
    public static final String SIGNOFF = "SIGNOFF";

    public String id;
    public String kind;
    public String jobId;
    public String at;
    public String author;

    // ---- annotation
    public Target target;
    /** EXPECTED | EXPLAINED | DEFECT | OPEN */
    public String status;
    public String comment;
    public String ticket;
    /** Set when the annotation was created automatically by a template rule. */
    public String ruleId;
    public String template;

    // ---- sign-off
    /** APPROVED | REJECTED */
    public String decision;

    /** What an annotation is about. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Target {
        /** ROW (feed + key), CAUSE (a root-cause row: feed + key), DRIVER (feed + driver id), FEED (feed). */
        public String type;
        public String feed;
        /** Raw key (values joined by U+001F) for ROW and CAUSE. */
        public String key;
        /** Driver id from /explain (driverId) for DRIVER. */
        public String driver;

        public Target() {}

        public Target(String type, String feed, String key, String driver) {
            this.type = type; this.feed = feed; this.key = key; this.driver = driver;
        }

        public String id() {
            return type + "\u0000" + feed + "\u0000" + (key == null ? "" : key) + "\u0000" + (driver == null ? "" : driver);
        }
    }
}

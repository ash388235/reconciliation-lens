package com.recon.template;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.recon.review.ReviewEvent;

/**
 * An explanation rule saved on a template: on every new run of the template, the matching target
 * (feed + row key, feed + root cause, feed + driver id, or a whole feed) is annotated automatically.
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
}

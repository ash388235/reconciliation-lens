package com.recon.template;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.recon.service.ReconSetup;

/** One saved version of a reconciliation template: a whole ReconSetup (feeds, rules, links, on-demand flags). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Template {
    public String name;
    public int version;
    public String savedBy;
    public String savedAt;
    public String comment;
    /**
     * The setup. Feed baseline / testrun are default source references (upload id, server path, s3:// URI) and may
     * contain placeholders: {date} (run date, yyyy-MM-dd), {date:yyyyMMdd} (any java.time pattern), {param} for any
     * run parameter.
     */
    public ReconSetup setup;
}

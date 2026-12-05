package com.recon.web;

import com.recon.audit.AuditLog;
import com.recon.security.CurrentUser;
import com.recon.security.SecurityProperties;
import com.recon.review.ReviewService;
import com.recon.service.AppVersion;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

/** Audit trail and the current user. */
@RestController
@RequestMapping("/api")
public class AuditController {
    private final AuditLog audit;
    private final CurrentUser user;
    private final SecurityProperties security;
    private final ReviewService review;
    private final JsonMapper json;

    public AuditController(AuditLog audit, CurrentUser user, SecurityProperties security, ReviewService review, JsonMapper json) {
        this.audit = audit;
        this.user = user;
        this.security = security;
        this.review = review;
        this.json = json;
    }

    /** Audit events newest first; format=csv for a CSV download. */
    @GetMapping("/audit")
    public ResponseEntity<?> audit(@RequestParam(required = false) String jobId, @RequestParam(required = false) String type,
                                   @RequestParam(defaultValue = "200") int limit, @RequestParam(defaultValue = "json") String format) throws IOException {
        List<Map<String, Object>> ev = audit.read(jobId == null || jobId.isBlank() ? null : jobId,
                type == null || type.isBlank() ? null : type, Math.min(Math.max(limit, 1), 10_000));
        if (!"csv".equalsIgnoreCase(format)) return ResponseEntity.ok(ev);
        StringBuilder sb = new StringBuilder("at,type,user,jobId,node,details\n");
        for (Map<String, Object> e : ev)
            sb.append(csv(e.get("at"))).append(',').append(csv(e.get("type"))).append(',').append(csv(e.get("user"))).append(',')
                    .append(csv(e.get("jobId"))).append(',').append(csv(e.get("node"))).append(',')
                    .append(csv(e.get("details") == null ? "" : json.writeValueAsString(e.get("details")))).append('\n');
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"audit.csv\"")
                .contentType(MediaType.parseMediaType("text/csv")).body(sb.toString());
    }

    private static String csv(Object o) {
        String s = o == null ? "" : o.toString();
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;      // no spreadsheet formulas
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    /** Who am I: user, roles, whether authenticated, security mode, four-eyes sign-off, app version. */
    @GetMapping("/me")
    public Map<String, Object> me() {
        CurrentUser.User u = user.get();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user", u.name());
        m.put("roles", u.roles());
        m.put("authenticated", u.authenticated());
        m.put("securityMode", security.modeName());
        m.put("fourEyes", review.fourEyes());
        m.put("appVersion", AppVersion.version());
        return m;
    }
}

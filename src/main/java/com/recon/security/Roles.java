package com.recon.security;

import java.util.*;

/** Application roles. ADMIN implies all others; ANALYST and APPROVER each imply VIEWER. */
public final class Roles {
    private Roles() {}

    public static final String VIEWER = "VIEWER";
    public static final String ANALYST = "ANALYST";
    public static final String APPROVER = "APPROVER";
    public static final String ADMIN = "ADMIN";
    public static final List<String> ALL = List.of(VIEWER, ANALYST, APPROVER, ADMIN);

    public static final String HIERARCHY = """
            ROLE_ADMIN > ROLE_ANALYST
            ROLE_ADMIN > ROLE_APPROVER
            ROLE_ANALYST > ROLE_VIEWER
            ROLE_APPROVER > ROLE_VIEWER
            """;

    /** The given roles plus every role they imply, in canonical order. */
    public static List<String> expand(Collection<String> roles) {
        Set<String> s = new HashSet<>();
        for (String r : roles) {
            String x = r.toUpperCase(Locale.ROOT).replaceFirst("^ROLE_", "");
            s.add(x);
            if (x.equals(ADMIN)) s.addAll(ALL);
            if (x.equals(ANALYST) || x.equals(APPROVER)) s.add(VIEWER);
        }
        return ALL.stream().filter(s::contains).toList();
    }
}

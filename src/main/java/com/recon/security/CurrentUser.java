package com.recon.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.*;

/**
 * Who is calling. Security on: the authenticated principal and its roles. Security off (mode none): the X-User
 * request header (free text, for the audit trail only) or "anonymous", with every role.
 */
@Component
public class CurrentUser {
    public record User(String name, List<String> roles, boolean authenticated) {}

    private static final ThreadLocal<String> OVERRIDE = new ThreadLocal<>();

    private final SecurityProperties props;

    public CurrentUser(SecurityProperties props) { this.props = props; }

    /** Runs code as a given user outside a web request (CLI, scheduled runs). */
    public static <T> T as(String user, java.util.function.Supplier<T> body) {
        String old = OVERRIDE.get();
        OVERRIDE.set(user);
        try {
            return body.get();
        } finally {
            if (old == null) OVERRIDE.remove(); else OVERRIDE.set(old);
        }
    }

    public User get() {
        String forced = OVERRIDE.get();
        if (forced != null) return new User(forced, Roles.ALL, true);
        if (!props.enabled()) return new User(headerUser(), Roles.ALL, false);
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null || !a.isAuthenticated() || "anonymousUser".equals(a.getName()))
            return new User("anonymous", List.of(), false);
        List<String> roles = new ArrayList<>();
        for (GrantedAuthority g : a.getAuthorities())
            if (g.getAuthority() != null && g.getAuthority().startsWith("ROLE_")) roles.add(g.getAuthority().substring(5));
        String name = a.getName();
        if (a.getPrincipal() instanceof org.springframework.security.oauth2.jwt.Jwt jwt) {
            String c = jwt.getClaimAsString(props.getOidc().getUserClaim());
            if (c != null && !c.isBlank()) name = c;
        }
        return new User(name, Roles.expand(roles), true);
    }

    public String name() { return get().name(); }

    public boolean has(String role) { return get().roles().contains(role); }

    public void require(String role, String what) {
        if (!has(role)) throw new ForbiddenException(what + " needs role " + role + " (you are " + name() + " with " + get().roles() + ")");
    }

    private static String headerUser() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes sra) {
            HttpServletRequest r = sra.getRequest();
            String u = r.getHeader("X-User");
            if (u != null) {
                u = u.replaceAll("[\\p{Cntrl}]", "").trim();
                if (u.length() > 64) u = u.substring(0, 64);
                if (!u.isEmpty()) return u;
            }
            return "anonymous";
        }
        return System.getProperty("user.name", "system");
    }
}

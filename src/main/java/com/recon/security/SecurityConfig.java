package com.recon.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * recon.security.mode:
 * <ul>
 *   <li>none (default): no login; the X-User header (or "anonymous") is recorded as the user; every role.</li>
 *   <li>basic: HTTP Basic against users from recon.security.users[*] and/or recon.security.users-file (BCrypt).</li>
 *   <li>oidc: OAuth2 resource server; Bearer JWTs from recon.security.oidc.issuer-uri; roles from a claim.</li>
 * </ul>
 * The static UI always loads; /api answers 401 / 403 as JSON {"error": ...}. Health and info stay public.
 */
@Configuration
@EnableWebSecurity
@ConditionalOnWebApplication
public class SecurityConfig {
    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    @Bean
    static RoleHierarchy roleHierarchy() { return RoleHierarchyImpl.fromHierarchy(Roles.HIERARCHY); }

    @Bean
    PasswordEncoder passwordEncoder() { return PasswordEncoderFactories.createDelegatingPasswordEncoder(); }

    @Bean
    UserDetailsService users(SecurityProperties props) throws IOException {
        List<UserDetails> list = new ArrayList<>();
        if ("basic".equals(props.modeName())) {
            for (SecurityProperties.UserDef u : props.getUsers()) list.add(user(u.getName(), u.getPassword(), u.getRoles()));
            if (props.getUsersFile() != null && !props.getUsersFile().isBlank()) list.addAll(readUsersFile(Path.of(props.getUsersFile())));
            if (list.isEmpty()) log.warn("recon.security.mode=basic but no users are defined: nobody can log in");
            else log.info("Basic authentication with {} user(s)", list.size());
        }
        return new InMemoryUserDetailsManager(list);
    }

    /** Lines "name:password-hash:ROLE1,ROLE2"; blank lines and # comments ignored. */
    static List<UserDetails> readUsersFile(Path file) throws IOException {
        List<UserDetails> out = new ArrayList<>();
        int n = 0;
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            n++;
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#")) continue;
            String[] p = l.split(":", 3);
            if (p.length < 3) throw new IllegalArgumentException(file + " line " + n + ": expected name:password-hash:ROLES");
            out.add(user(p[0].trim(), p[1].trim(), Arrays.stream(p[2].split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList()));
        }
        return out;
    }

    static UserDetails user(String name, String password, List<String> roles) {
        if (name == null || name.isBlank() || password == null || password.isBlank())
            throw new IllegalArgumentException("A recon.security user needs a name and a password hash");
        String pw = password.startsWith("$2") ? "{bcrypt}" + password : password;
        if (!pw.startsWith("{")) throw new IllegalArgumentException("Password of user " + name
                + " must be a BCrypt hash ($2a$...), {bcrypt}... or {noop}... (generate one with: java -jar reconciliation-lens.jar --hash-password=SECRET)");
        List<String> r = Roles.expand(roles);
        if (r.isEmpty()) throw new IllegalArgumentException("User " + name + " has no known role (one of " + Roles.ALL + ")");
        return User.withUsername(name).password(pw).roles(r.toArray(String[]::new)).build();
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, SecurityProperties props) throws Exception {
        String mode = props.modeName();
        http.csrf(c -> c.disable());           // JSON API without cookies-only auth; cross-site writes blocked by OriginCheck
        http.formLogin(f -> f.disable());
        http.logout(l -> l.disable());
        http.requestCache(c -> c.disable());
        http.headers(h -> h.frameOptions(f -> f.sameOrigin()));
        http.exceptionHandling(e -> e
                .authenticationEntryPoint((req, res, ex) -> json(res, 401, "Authentication required",
                        "basic".equals(mode) ? "Basic realm=\"Reconcile\"" : "oidc".equals(mode) ? "Bearer" : null))
                .accessDeniedHandler((req, res, ex) -> json(res, 403, "Forbidden: your roles do not allow " + req.getMethod() + " " + req.getRequestURI(), null)));
        switch (mode) {
            case "none" -> {
                http.authorizeHttpRequests(a -> a.anyRequest().permitAll());
                http.httpBasic(b -> b.disable());
                http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
                return http.build();
            }
            case "basic" -> {
                // after the first successful Basic login the session carries the identity (no BCrypt check per call)
                http.httpBasic(b -> b.realmName("Reconcile").securityContextRepository(new HttpSessionSecurityContextRepository())
                        .authenticationEntryPoint((req, res, ex) -> json(res, 401, "Authentication required", "Basic realm=\"Reconcile\"")));
                http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED));
            }
            case "oidc" -> {
                http.httpBasic(b -> b.disable());
                http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS));
                http.oauth2ResourceServer(o -> o.jwt(j -> j.decoder(new LazyJwtDecoder(props.getOidc()))
                        .jwtAuthenticationConverter(new RolesConverter(props.getOidc())))
                        .authenticationEntryPoint((req, res, ex) -> json(res, 401, "Authentication required: " + ex.getMessage(), "Bearer")));
            }
            default -> throw new IllegalArgumentException("recon.security.mode must be none, basic or oidc, not " + mode);
        }
        http.addFilterBefore(new OriginCheck(props.getAllowedOrigins()), BasicAuthenticationFilter.class);
        http.authorizeHttpRequests(a -> a
                .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                .requestMatchers("/actuator/**").hasRole(Roles.ADMIN)
                .requestMatchers("/api/me").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/jobs/*/signoff").hasRole(Roles.APPROVER)
                .requestMatchers(HttpMethod.POST, "/api/jobs/*/annotations/*/rule").hasRole(Roles.APPROVER)
                .requestMatchers(HttpMethod.POST, "/api/jobs/*/annotations").hasRole(Roles.ANALYST)
                .requestMatchers(HttpMethod.POST, "/api/jobs/*/rows", "/api/jobs/*/summary", "/api/jobs/*/explain").hasRole(Roles.VIEWER)
                .requestMatchers(HttpMethod.DELETE, "/api/jobs/**").hasRole(Roles.ADMIN)
                .requestMatchers(HttpMethod.POST, "/api/templates/*/run").hasRole(Roles.ANALYST)
                .requestMatchers(HttpMethod.POST, "/api/templates", "/api/templates/**").hasRole(Roles.ADMIN)
                .requestMatchers(HttpMethod.DELETE, "/api/templates/**").hasRole(Roles.ADMIN)
                .requestMatchers(HttpMethod.POST, "/api/feeds", "/api/feeds/**").hasRole(Roles.ADMIN)
                .requestMatchers(HttpMethod.DELETE, "/api/feeds/**").hasRole(Roles.ADMIN)
                .requestMatchers(HttpMethod.GET, "/api/**").hasRole(Roles.VIEWER)
                .requestMatchers(HttpMethod.POST, "/api/**").hasRole(Roles.ANALYST)
                .requestMatchers("/api/**").hasRole(Roles.ADMIN)
                .anyRequest().permitAll());                       // the static UI
        return http.build();
    }

    static void json(HttpServletResponse res, int status, String msg, String challenge) throws IOException {
        if (res.isCommitted()) return;
        res.setStatus(status);
        if (challenge != null) res.setHeader("WWW-Authenticate", challenge);
        res.setContentType("application/json");
        res.setCharacterEncoding("UTF-8");
        String m = msg == null ? "" : msg.replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("[\\p{Cntrl}]", " ");
        res.getWriter().write("{\"error\":\"" + m + "\",\"status\":" + status + "}");
    }

    /**
     * Blocks cross-site state-changing requests (CSRF): a browser sends Origin on POST/PUT/DELETE; it must be this
     * server (Host header) or one of recon.security.allowed-origins. Non-browser clients send no Origin and pass.
     */
    static final class OriginCheck extends OncePerRequestFilter {
        private final Set<String> allowed = new HashSet<>();

        OriginCheck(List<String> allowed) {
            for (String o : allowed) if (o != null && !o.isBlank()) this.allowed.add(o.trim().toLowerCase(Locale.ROOT).replaceAll("/+$", ""));
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
            String m = req.getMethod();
            if (!(m.equals("GET") || m.equals("HEAD") || m.equals("OPTIONS"))) {
                String origin = req.getHeader("Origin");
                if (origin != null && !origin.equals("null") && !sameOrigin(origin, req)) {
                    json(res, 403, "Cross-site request refused (Origin " + origin + ")", null);
                    return;
                }
                if ("cross-site".equals(req.getHeader("Sec-Fetch-Site")) && origin == null) {
                    json(res, 403, "Cross-site request refused", null);
                    return;
                }
            }
            chain.doFilter(req, res);
        }

        private boolean sameOrigin(String origin, HttpServletRequest req) {
            String o = origin.toLowerCase(Locale.ROOT).replaceAll("/+$", "");
            if (allowed.contains(o)) return true;
            try {
                URI u = URI.create(o);
                String host = req.getHeader("Host");
                if (host == null) return false;
                String hp = u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
                String h = host.toLowerCase(Locale.ROOT);
                if (h.equals(hp)) return true;
                // default ports: Origin http://x and Host x:80
                int def = "https".equals(u.getScheme()) ? 443 : 80;
                return u.getPort() < 0 && h.equals(u.getHost() + ":" + def);
            } catch (Exception e) {
                return false;
            }
        }
    }

    /** Builds the JWT decoder on first use, so the server starts even when the identity provider is unreachable. */
    static final class LazyJwtDecoder implements JwtDecoder {
        private final SecurityProperties.Oidc cfg;
        private volatile JwtDecoder delegate;

        LazyJwtDecoder(SecurityProperties.Oidc cfg) {
            this.cfg = cfg;
            if (blank(cfg.getIssuerUri()) && blank(cfg.getJwkSetUri()))
                throw new IllegalArgumentException("recon.security.mode=oidc needs recon.security.oidc.issuer-uri (or jwk-set-uri)");
        }

        @Override
        public Jwt decode(String token) throws JwtException {
            JwtDecoder d = delegate;
            if (d == null) {
                synchronized (this) {
                    if (delegate == null) delegate = build();
                    d = delegate;
                }
            }
            return d.decode(token);
        }

        private JwtDecoder build() {
            NimbusJwtDecoder d;
            List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
            if (!blank(cfg.getJwkSetUri())) {
                d = NimbusJwtDecoder.withJwkSetUri(cfg.getJwkSetUri()).build();
                validators.add(blank(cfg.getIssuerUri()) ? JwtValidators.createDefault() : JwtValidators.createDefaultWithIssuer(cfg.getIssuerUri()));
            } else {
                d = (NimbusJwtDecoder) JwtDecoders.fromIssuerLocation(cfg.getIssuerUri());
                validators.add(JwtValidators.createDefaultWithIssuer(cfg.getIssuerUri()));
            }
            if (!blank(cfg.getAudience())) {
                String aud = cfg.getAudience();
                validators.add(jwt -> jwt.getAudience() != null && jwt.getAudience().contains(aud)
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Token audience is not " + aud, null)));
            }
            d.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
            return d;
        }
    }

    /** Roles from a (possibly nested, dotted) claim, mapped through recon.security.oidc.role-map. */
    static final class RolesConverter implements Converter<Jwt, AbstractAuthenticationToken> {
        private final SecurityProperties.Oidc cfg;

        RolesConverter(SecurityProperties.Oidc cfg) { this.cfg = cfg; }

        @Override
        public AbstractAuthenticationToken convert(Jwt jwt) {
            List<String> roles = new ArrayList<>();
            for (String v : claimValues(jwt.getClaims(), cfg.getRolesClaim())) {
                String mapped = null;
                for (var e : cfg.getRoleMap().entrySet()) if (e.getKey().equalsIgnoreCase(v)) mapped = e.getValue();
                String r = (mapped != null ? mapped : v).toUpperCase(Locale.ROOT).replaceFirst("^ROLE_", "");
                if (Roles.ALL.contains(r)) roles.add(r);
            }
            List<GrantedAuthority> auth = new ArrayList<>();
            for (String r : Roles.expand(roles)) auth.add(new SimpleGrantedAuthority("ROLE_" + r));
            String name = jwt.getClaimAsString(cfg.getUserClaim());
            if (name == null || name.isBlank()) name = jwt.getSubject();
            return new JwtAuthenticationToken(jwt, auth, name);
        }

        @SuppressWarnings("unchecked")
        static List<String> claimValues(Map<String, Object> claims, String path) {
            Object cur = claims;
            for (String part : path.split("\\.")) {
                if (!(cur instanceof Map<?, ?> m)) return List.of();
                cur = ((Map<String, Object>) m).get(part);
            }
            List<String> out = new ArrayList<>();
            if (cur instanceof Collection<?> c) for (Object o : c) out.add(String.valueOf(o));
            else if (cur instanceof String s) for (String x : s.split("[ ,]+")) if (!x.isBlank()) out.add(x);
            return out;
        }
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}

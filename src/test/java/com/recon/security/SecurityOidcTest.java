package com.recon.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** recon.security.mode=oidc: Bearer tokens required, roles from a (nested) claim mapped through role-map. */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityOidcTest {
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        String work = Files.createTempDirectory("sec-oidc").toString();
        r.add("recon.work-dir", () -> work);
        r.add("recon.security.mode", () -> "oidc");
        r.add("recon.security.oidc.jwk-set-uri", () -> "https://idp.invalid/jwks");   // decoder is built lazily
        r.add("recon.security.oidc.roles-claim", () -> "realm_access.roles");
        r.add("recon.security.oidc.role-map.risk-approvers", () -> "APPROVER");
    }

    @Autowired MockMvc mvc;

    @Test
    void bearerTokenRequired() throws Exception {
        mvc.perform(get("/api/jobs")).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer")))
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(get("/index.html")).andExpect(status().isOk());
        mvc.perform(get("/api/jobs").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_VIEWER")))).andExpect(status().isOk());
        mvc.perform(post("/api/demo").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_VIEWER")))).andExpect(status().isForbidden());
    }

    @Test
    void rolesFromNestedClaimAndRoleMap() {
        SecurityProperties.Oidc cfg = new SecurityProperties.Oidc();
        cfg.setRolesClaim("realm_access.roles");
        cfg.setRoleMap(Map.of("risk-approvers", "APPROVER"));
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject("u1").claim("preferred_username", "jane")
                .claim("realm_access", Map.of("roles", List.of("risk-approvers", "analyst", "unrelated")))
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        var auth = new SecurityConfig.RolesConverter(cfg).convert(jwt);
        assertEquals("jane", auth.getName());
        assertEquals(List.of("ROLE_VIEWER", "ROLE_ANALYST", "ROLE_APPROVER"),
                auth.getAuthorities().stream().map(a -> a.getAuthority()).toList());
    }
}

package com.recon.web;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** recon.security.mode=basic: users from properties and from a users file (BCrypt), roles enforced, JSON errors. */
@SpringBootTest
@AutoConfigureMockMvc
class SecurityBasicTest {
    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) throws Exception {
        Path work = Files.createTempDirectory("sec-basic");
        Path users = work.resolve("users.txt");
        // approver's password "secret" as a real BCrypt hash; admin uses {noop} for brevity
        String hash = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("secret");
        Files.writeString(users, "# test users\napprover:" + hash + ":APPROVER\nadmin:{noop}pw:ADMIN\n");
        r.add("recon.work-dir", () -> work.toString());
        r.add("recon.security.mode", () -> "basic");
        r.add("recon.security.users-file", users::toString);
        r.add("recon.security.users[0].name", () -> "viewer");
        r.add("recon.security.users[0].password", () -> "{noop}pw");
        r.add("recon.security.users[0].roles", () -> "VIEWER");
        r.add("recon.security.users[1].name", () -> "analyst");
        r.add("recon.security.users[1].password", () -> "{noop}pw");
        r.add("recon.security.users[1].roles", () -> "ANALYST");
    }

    @Autowired MockMvc mvc;

    @Test
    void unauthenticatedGets401JsonButUiLoads() throws Exception {
        mvc.perform(get("/api/jobs")).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", containsString("Basic")))
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(get("/api/jobs").with(httpBasic("viewer", "wrong"))).andExpect(status().isUnauthorized());
        mvc.perform(get("/index.html")).andExpect(status().isOk());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/me")).andExpect(status().isOk()).andExpect(jsonPath("$.authenticated").value(false));
    }

    @Test
    void rolesAreEnforced() throws Exception {
        mvc.perform(get("/api/jobs").with(httpBasic("viewer", "pw"))).andExpect(status().isOk());
        // read-only POST queries are allowed to viewers (404: no such job, but past the role check)
        mvc.perform(post("/api/jobs/abc/rows").with(httpBasic("viewer", "pw")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/jobs/abc/explain").with(httpBasic("viewer", "pw")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/demo").with(httpBasic("viewer", "pw"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(post("/api/feeds").with(httpBasic("analyst", "pw")).contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"x\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/jobs/abc/signoff").with(httpBasic("analyst", "pw")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/jobs/abc").with(httpBasic("approver", "secret"))).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/prometheus").with(httpBasic("admin", "pw"))).andExpect(status().isOk());
        mvc.perform(post("/api/demo").with(httpBasic("analyst", "pw"))).andExpect(status().isOk());
        mvc.perform(get("/api/me").with(httpBasic("approver", "secret"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.user").value("approver"))
                .andExpect(jsonPath("$.roles[0]").value("VIEWER"))
                .andExpect(jsonPath("$.roles[1]").value("APPROVER"));
        mvc.perform(get("/api/me").with(httpBasic("admin", "pw"))).andExpect(jsonPath("$.roles.length()").value(4));
    }

    @Test
    void crossSiteWritesAreRefused() throws Exception {
        mvc.perform(post("/api/demo").with(httpBasic("analyst", "pw")).header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden());
    }
}

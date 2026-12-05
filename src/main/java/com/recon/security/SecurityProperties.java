package com.recon.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** recon.security.* settings. Security is off (mode none) by default. */
@ConfigurationProperties(prefix = "recon.security")
public class SecurityProperties {
    /** none | basic | oidc */
    private String mode = "none";
    /** basic: file with one user per line "name:password-hash:ROLE1,ROLE2" (BCrypt hash, "{bcrypt}..." or "{noop}..."). */
    private String usersFile = "";
    /** basic: users defined in properties (recon.security.users[0].name / password / roles). */
    private List<UserDef> users = new ArrayList<>();
    /** Extra origins (scheme://host:port) allowed to send state-changing requests when security is on. */
    private List<String> allowedOrigins = new ArrayList<>();
    private Oidc oidc = new Oidc();

    public static class UserDef {
        private String name;
        private String password;
        private List<String> roles = new ArrayList<>();

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public List<String> getRoles() { return roles; }
        public void setRoles(List<String> roles) { this.roles = roles; }
    }

    public static class Oidc {
        /** Issuer (e.g. https://login.microsoftonline.com/<tenant>/v2.0); its discovery document gives the keys. */
        private String issuerUri = "";
        /** Optional: JWK set URI instead of discovery. */
        private String jwkSetUri = "";
        /** Optional expected audience (aud claim). */
        private String audience = "";
        /** Claim holding the roles / groups; dotted path for nested claims (e.g. realm_access.roles). */
        private String rolesClaim = "roles";
        /** Claim holding the user name. */
        private String userClaim = "preferred_username";
        /** Maps claim values (groups) to app roles, e.g. recon.security.oidc.role-map.risk-approvers=APPROVER. */
        private Map<String, String> roleMap = new LinkedHashMap<>();

        public String getIssuerUri() { return issuerUri; }
        public void setIssuerUri(String issuerUri) { this.issuerUri = issuerUri; }
        public String getJwkSetUri() { return jwkSetUri; }
        public void setJwkSetUri(String jwkSetUri) { this.jwkSetUri = jwkSetUri; }
        public String getAudience() { return audience; }
        public void setAudience(String audience) { this.audience = audience; }
        public String getRolesClaim() { return rolesClaim; }
        public void setRolesClaim(String rolesClaim) { this.rolesClaim = rolesClaim; }
        public String getUserClaim() { return userClaim; }
        public void setUserClaim(String userClaim) { this.userClaim = userClaim; }
        public Map<String, String> getRoleMap() { return roleMap; }
        public void setRoleMap(Map<String, String> roleMap) { this.roleMap = roleMap; }
    }

    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public String getUsersFile() { return usersFile; }
    public void setUsersFile(String usersFile) { this.usersFile = usersFile; }
    public List<UserDef> getUsers() { return users; }
    public void setUsers(List<UserDef> users) { this.users = users; }
    public List<String> getAllowedOrigins() { return allowedOrigins; }
    public void setAllowedOrigins(List<String> allowedOrigins) { this.allowedOrigins = allowedOrigins; }
    public Oidc getOidc() { return oidc; }
    public void setOidc(Oidc oidc) { this.oidc = oidc; }

    public boolean enabled() { return !"none".equalsIgnoreCase(mode == null ? "none" : mode.trim()); }

    public String modeName() { return mode == null || mode.isBlank() ? "none" : mode.trim().toLowerCase(); }
}

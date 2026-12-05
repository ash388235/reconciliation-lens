# Security

Please report vulnerabilities privately to the maintainers (do not open a public issue). Include steps to reproduce.

Deployment notes:
- Security is **off by default** (`recon.security.mode=none`) so the demo works out of the box. For any shared or production use set `basic` or `oidc` (see README, "Security").
- With security on, set `management.endpoint.health.show-details=when-authorized`.
- `recon.input-root` limits which server folders users may read; paths are resolved symlink-safe.
- Uploaded files and results may contain sensitive data: put `recon.work-dir` and the result store on encrypted storage and set `recon.result-retention-days`.

# Contributing

Thanks for helping. The project aims to stay easy to download, build and run anywhere (laptop, Unix server, any cloud).

## Build and test
```bash
mvn package            # compiles and runs the full test suite
mvn -DskipTests package && java -jar target/reconciliation-lens-*.jar   # run locally on :8080
```
The S3 store test runs only when an S3 endpoint is configured (see `ResultStoreTest`).

## Layout
| Path | What |
|---|---|
| `src/main/java/com/recon/engine` | the diff engine. Pure Java, no Spring. Keep it that way so it can run in a worker / Spark job. |
| `src/main/java/com/recon/service` | jobs, lineage graph, root-cause attribution, persistence |
| `src/main/java/com/recon/{review,template,audit,security,cli,ops,store}` | sign-off, templates, audit log, auth, CLI, metrics, result stores |
| `src/main/java/com/recon/web` | REST API (contract: `docs/API.md`) |
| `src/main/resources/static` | the web UI: plain JS/CSS, no build step, no CDN (works offline) |
| `tools/generate_demo_data.py` | dummy Basel data with planted changes; `--trades 1000000` for load tests |
| `docs/` | architecture, API contract, product review |

## Rules of thumb
- Every behaviour change needs a test. Engine changes: add to `src/test/java/com/recon/engine`.
- Never silently match: if a value cannot be parsed or a row is dropped, it must be counted and visible.
- Keep API changes additive; document them in `docs/API.md`.
- Only add dependencies with an OSI-approved licence compatible with Apache-2.0.
- No credentials, hostnames or real client data in code, tests or sample files.

## Pull requests
Small, focused PRs with a description of the user-visible change and how you tested it.

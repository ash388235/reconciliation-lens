# Local setup and testing

How to get Reconciliation Lens running on your own machine (Windows, macOS or Linux), try it with the demo and
sample data, and run the test suites. For servers and the cloud see the README ("Run it") and `docs/SIZING.md`.

## 1. Prerequisites

| Tool | Version | Needed for | Check |
|---|---|---|---|
| Java (JDK) | 21 or newer | build and run | `java -version` |
| Maven | 3.9 or newer | build | `mvn -v` |
| Git | any | getting the code | `git --version` |
| Node.js + Playwright + Chrome | Node 18+ | UI end-to-end tests only | `node -v` |
| Python 3 | 3.9+ | regenerating the demo data only (optional) | `python3 --version` |
| Docker | any | Docker route only (optional) | `docker -v` |

Install hints:
- **Windows**: `winget install EclipseAdoptium.Temurin.21.JDK` and `winget install Apache.Maven` (or unzip Maven from
  https://maven.apache.org/download.cgi and add its `bin` to `PATH`). Set `JAVA_HOME` to the JDK folder.
- **macOS**: `brew install openjdk@21 maven`
- **Ubuntu/Debian**: `sudo apt install openjdk-21-jdk maven` (if your release ships an older Maven, use the Apache zip).

Memory: the app runs in 2 GB for the demo; give it 4–8 GB for files with millions of rows
(1000-column feeds: 12 GB, see `docs/SIZING.md`).

## 2. Get the code and build

```bash
git clone https://github.com/ash388235/reconciliation-lens
cd reconciliation-lens
mvn -DskipTests package          # first build downloads dependencies (a few minutes)
```
The runnable jar is `target/reconciliation-lens-0.1.0.jar` (it contains the web UI; no separate front-end build).

## 3. Run it

Linux / macOS:
```bash
bin/recon.sh                                     # or: java -Xmx4g -jar target/reconciliation-lens-0.1.0.jar
```
Windows (Command Prompt or PowerShell):
```bat
bin\recon.cmd                                    & rem or: java -Xmx4g -jar target\reconciliation-lens-0.1.0.jar
```
Docker (no Java/Maven needed):
```bash
docker compose up --build
```

Open **http://localhost:8080**. Useful options (append to any of the commands above):

| Option | Meaning |
|---|---|
| `--server.port=9090` | another port |
| `--server.address=127.0.0.1` | only reachable from this machine (recommended while login is off) |
| `--recon.work-dir=./recon-data` | where uploads, results and the audit log are kept (default `./recon-data`) |
| `--recon.input-root=/data/feeds` | folder(s) whose files can be used by path instead of uploading (comma-separated) |
| `--recon.security.mode=basic` | turn on login (see README "Security and operations") |

Stop it with Ctrl+C (or `Stop-Process -Id <pid>` / `kill <pid>` if started in the background).

## 4. Try it

### 4.1 Demo (1 click)
Click **Run demo** in the top bar. It reconciles four linked Basel datasets (portfolio → trades → collateral →
securities) with planted changes. Things to look at:
1. **Overview**: the portfolio RWA change, the ranked causes (collateral eligibility, a security price, a risk-weight
   change, removed/added/moved trades) and how much of the change is explained.
2. Click portfolio **P003** → its trades → a trade → **Why?** to see the root-cause chain down to collateral and
   security prices.
3. Review a cause as *Expected*, then sign off; export to Excel.

The demo files are in `src/main/resources/demo/` (regenerate with `python3 tools/generate_demo_data.py`).

### 4.2 Your own files
**New reconciliation** → upload the baseline and test-run files (CSV, any delimited text, or Excel), or give a path
under `--recon.input-root`. The wizard guesses the delimiter, key columns, column types and number formats; check
them, set tolerances or ignored columns, and run. Add more datasets and link them (e.g. trades `portfolio_id` →
portfolio key) to get drill-down and root-cause attribution. Step-by-step help: `docs/USER_GUIDE.md`.

### 4.3 Large and wide sample data
`tools/WideGen.java` writes synthetic baseline/test-run pairs (1% changed rows, 0.5% removed, 0.5% added):
```bash
mkdir -p data/wide
java tools/WideGen.java data/wide portfolio100 1000000 100     # 1M rows x 100 cols, ~1 GB per side
java tools/WideGen.java data/wide trades1k 100000 1000         # 100k rows x 1000 cols, ~1 GB per side
java tools/WideGen.java data/wide trades1k 1000000 1000        # 1M x 1000 cols, ~10 GB per side + ~25 GB scratch
```
Start the app with `--recon.input-root=data` (and `-Xmx12g` for 1000 columns), then in the wizard enter the server
paths `wide/trades1k_A.csv` / `wide/trades1k_B.csv`, key `trade_id` (portfolio: `portfolio_id`).

### 4.4 Headless (CLI) run
```bash
java -jar target/reconciliation-lens-0.1.0.jar --cli --setup=my-recon.json --out=out/
```
A setup JSON can be saved from the UI ("Save as template" / the setup page) or written by hand (format in
`docs/API.md`, `POST /api/jobs`). Exit code 0 = pass, 1 = fail (reason printed), 2 = error. `out/` gets
`summary.json` and an Excel report per dataset.

## 5. Run the tests

### 5.1 Unit and integration tests (JUnit)
```bash
mvn test
```
About 77 tests, ~1–2 minutes: engine semantics, persistence and reload, attribution, review/templates/audit,
security modes, CLI verdicts, truncation and restart recovery.

### 5.2 UI end-to-end tests (Playwright, headless Chrome)
```bash
npm install -g playwright && npx playwright install chromium     # once
mvn -q -DskipTests package
src/test/e2e/start-servers.sh        # starts test servers on ports 8081, 8086 and 8087
node src/test/e2e/run-all.js         # 24 scenarios; screenshots in /tmp/recon-e2e
```
Set `PLAYWRIGHT_PATH` to the installed `playwright` package folder if it is not
`/opt/node22/lib/node_modules/playwright` (e.g. `$(npm root -g)/playwright`), and `CHROME_PATH` if Chrome is
elsewhere. Details and the scenario list: `src/test/e2e/README.md`. (The scripts are bash; on Windows use WSL or
Git Bash.)

### 5.3 Performance check
`src/test/java/com/recon/engine/EngineBenchmark.java` (run explicitly) and the measured numbers in
`docs/SIZING.md`.

## 6. Troubleshooting

| Symptom | Fix |
|---|---|
| `UnsupportedClassVersionError` | Java older than 21: check `java -version` / `JAVA_HOME` |
| `Port 8080 was already in use` | add `--server.port=9090` |
| Build fails with PKIX / certificate errors | a corporate proxy intercepts TLS: import its CA into the JDK truststore or set Maven's mirror |
| `OutOfMemoryError` on a big file | raise `-Xmx` (Windows: `set RECON_HEAP=8g`; Linux: `JAVA_OPTS`/`-Xmx`), see `docs/SIZING.md` |
| "Detail rows were capped" | counts are exact; give more heap or raise `recon.engine.detail-memory-fraction` |
| A file path is refused | the path must be under `--recon.input-root` |

## 7. Project docs

| Doc | Contents |
|---|---|
| `README.md` | overview, deployment options, settings, API and CLI summary |
| `docs/USER_GUIDE.md` | using the UI step by step |
| `docs/ARCHITECTURE.md` | architecture and design per phase (read, diff larger than memory, save, review, connected data) |
| `docs/DEVELOPMENT_PLAN.md` | full requirements specification and phased development plan |
| `docs/API.md` | REST API and data formats |
| `docs/SIZING.md` | measured performance, task/pod sizing |

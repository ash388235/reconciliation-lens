# Reconcile user guide

The web UI answers one question for a regression run: **what changed between the baseline (A) and the test run (B),
why, and how much of it is still unexplained?** This guide walks through it with the bundled demo
(portfolio → trades → collateral → securities). Click **Run demo** in the header to follow along.

## 1. Who you are

The button at the right of the header shows your name and roles.

- **Security off** (default): click it and enter your name. The name is stored in your browser and sent with every
  request (`X-User`), so your reviews, sign-offs and runs are attributed in the audit trail.
- **Basic / OIDC login**: it shows the signed-in user and roles. Buttons you cannot use are hidden or disabled with a
  tooltip naming the role you need: *Viewer* reads, *Analyst* runs and reviews, *Approver* signs off, *Admin* manages
  templates, saved feeds and deletes runs. If the server needs a login and you are not signed in, a yellow bar offers
  **Sign in**.

## 2. Overview of a run

- **Review bar** (top): rows with differences still unexplained, how much of the headline measure (e.g. RWA) is still
  unexplained, the same per dataset, and the sign-off state.
- **Datasets and how they link**: one box per dataset with rows A/B, changed, removed/added, and unexplained rows.
  Datasets diffed *on demand* have a dashed border and show how many keys were diffed so far. A *data errors /
  warnings* tag means the data-quality check found something (section 6).
- **Headline measures**: total change of each measure of the top dataset. Click one to list the rows behind it.
- **What changed and why**: the top dataset's change split into ranked **causes**, e.g. *Collateral COL0013: eligible
  Y → N*, *Securities SEC0005: price 101.63 → 93.50 (via collateral COL0010, COL0023)*, *trades values changed with no
  linked reference change (risk_weight_pct, rwa)*, *removed / added*, *moved P002 → P004*. The boxes above the list
  reconcile the change: attributed to causes, not attributed (rounding / aggregation), and **still unexplained** (not
  yet reviewed as expected or explained). Open a cause for the path it travelled, the rows it affects and buttons to
  **Show these rows**, **Review this cause…**, explain the root row or see the impact of all changes of that reference data.
- **Run details and input files**: who ran it, when, app version, template and version, and for every input file its
  location, size, modification time and SHA-256 (with a copy button).

## 3. Drilling down

Every grid row has **linked data** buttons: down (a portfolio's trades, a trade's collateral) and up (the portfolio a
trade belongs to). A dashed button saying **diff on drill** points at a dataset diffed on demand: it is compared when
you open it. The breadcrumb at the top keeps the path you took.

A dataset page shows counts (click a card to filter), columns with totals (ratio columns show *no total*) and
unparseable-value counts, the data-quality panel, and the rows grid:

- **All issues** lists changed, removed and added rows in one grid. Removed rows show the baseline value struck
  through, added rows the test-run value in purple.
- Other tabs: changed only, removed, added, unchanged, all matched, duplicate keys, and *by link column* (e.g. trades
  grouped by portfolio).
- Sort by a numeric column to see the biggest changes first; *show unchanged columns* widens the grid.
- **Why?** opens the row page: what changed, the root-cause chain to the reference row that changed, the share of the
  parent's change (e.g. 97% of portfolio P001's RWA change), and **Show full source rows (A / B)**: every column as read
  from the files, side by side, including columns that are not compared.

## 4. Reviewing differences

Mark differences as **Expected** (intended), **Explained** (understood, acceptable), **Defect** (a bug) or **Open**
(being investigated), with a comment (required except for Open) and an optional ticket. Nothing is overwritten: a new
review supersedes the previous one and the history is kept (*History* on a row).

| Review | Where | Covers |
|---|---|---|
| a row | row page **Review this row…**, or tick rows in a grid and **Review selected…** / **Review all N rows in this view…** | those rows |
| a cause | **Review this cause…** in an opened cause | every row that cause explains |
| a root cause | **Review this cause** on the red root-cause box (e.g. security SEC0005) | every row whose root causes are all reviewed |
| a dataset | **Review whole dataset…** on the dataset page | every row of it without a more specific review |

Badges show the effective review of each row and cause (*Expected · cause* means it comes from the cause review), and
counts like *3 of 10 unexplained*. The review bar and the "still unexplained" box update immediately.

## 5. Sign-off

The **Review and sign-off** panel on the overview shows the state, who signed and the history. An approver can
**Approve and lock** (asks for confirmation if differences are still unexplained) or **Reject** (comment required).
An approved run is locked: reviews are disabled until an approver rejects it. With four-eyes on, the person who ran the
reconciliation sees why they cannot sign it off.

## 6. Data quality

Each dataset gets a verdict, **CLEAN**, **WARNINGS** (duplicate keys in unique-key mode, blank keys) or **ERRORS**
(rows with the wrong number of fields, unparseable values). The panel lists the encoding each file was read with,
duplicate keys with their source line numbers, malformed rows, blank keys and unparseable values per column. Duplicate
keys are flagged *duplicate* in the grid (only the first row of such a key is compared). Nothing is silently dropped or
guessed.

## 7. Setting up a reconciliation

**New reconciliation** walks through datasets → links → review and run.

- Per dataset: name, delimiter, Excel sheet (a list of sheets for Excel files), encoding, the baseline and test-run
  file (upload, or a server / NAS path or `s3://bucket/key`), the key columns, and a rule per column: *Text, Number,
  Date, Date + time, Yes / no* or *Ignore*, with tolerance (days for dates, seconds for date + time), % tolerance,
  rounding, ignore decimals, case-insensitive.
- **Key is not unique** consolidates rows sharing a key (sets of values, sums / averages, row count) before comparing.
- **Diff on demand** (not for the first dataset): the dataset is compared only for the rows someone drills into or a
  root-cause analysis needs. Use it for large detail or reference data.
- **Advanced** (collapsed): decimal and thousands separators, null tokens, null = 0, negative numbers in parentheses,
  trailing %, tolerance mode (ANY / ALL), what % tolerance is measured against, rounding mode, default date formats.
- **More…** on a column: per-column overrides of the above, totals (rollup SUM / none), date formats for both sides or
  each side, yes/no tokens, and **value maps** (`AA- => AA`, per side or both).
- **Links**: suggested from matching column names; a dataset can link to several reference datasets (accounts,
  securities, FX rates).
- **Edit rules and re-run** on a finished run reopens the wizard with the same files and settings.

## 8. Templates

**Save as template** (admin) on a run stores its whole setup as a versioned template. On the template page:

- **Run this template**: pick a version, a run name and the date, and per file keep the template's source, upload a
  new file, or give a path with placeholders: `{date}`, `{date:yyyyMMdd}` or any `{param}` (you are asked for a value).
- **Explanation rules**: reviews applied automatically to every new run, so only new differences remain unexplained.
  Create one by ticking **Also save as a rule** when reviewing in a template run (approver or admin), or add one on
  the template page (admin) by cause id (e.g. `OWN:risk_weight_pct,rwa`), root-cause key, row key or whole dataset.
  Rule-made reviews carry a *rule* tag.

## 9. Audit trail and history

**Audit trail** lists every run, finished run (with file fingerprints), review, sign-off, template, rule and export,
newest first; filter by run id or event type, expand *details*, or **Download CSV**. **Reconciliations** lists runs
newest first with who ran them, the template and the sign-off state; admins can delete a run (the deletion is audited).
Every view has an **Export to Excel** button for the dataset or scope on screen.

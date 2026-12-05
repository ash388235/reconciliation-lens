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
- **What changed and why**: the top dataset's change split into ranked **causes** (section 3a), e.g. *Collateral
  COL0013: eligible Y → N*, *Securities SEC0005: price 101.6274 → 93.4972 (via collateral COL0010)*, *Basel trades own
  change (risk_weight_pct, rwa)*, *Securities SEC0005 … + own change (risk_weight_pct)* (a **Reference + own change**),
  *removed / added*, *moved P002 → P004*. The boxes above the list reconcile the change: attributed to causes, not
  attributed (rounding / aggregation), and **still unexplained** (not yet reviewed as expected or explained). Open a
  cause for the path it travelled, the rows it affects and buttons to **Show these rows**, **Review this cause (its N rows)…**,
  explain the root row or see the impact of all changes of that reference data.
- **Shares are of the gross change**: a cause's share is the size of its change divided by the sum of the sizes of all
  causes' changes, so shares are always 0–100% and add up to 100%, also when causes push in opposite directions and the
  net change is close to zero (a share of the net change would then read 108,077%). When causes offset each other a
  one-line note (with a tooltip) says so. The Excel *Causes* sheet uses the same number (*share of gross change %*).
- **Rows not kept for review** (yellow notice): on very wide feeds with many differences the server keeps only as many
  difference rows as its memory budget allows. The notice says e.g. *1,073 of 2,073 rows with issues are not kept for
  row-level review (memory cap); counts and totals are exact*. Those rows still count, and they count as
  **unexplained** everywhere (review bar, dataset boxes, sign-off, Excel, CLI) because nobody can look at them row by
  row; only **Review whole dataset…** covers them. The headline *unexplained* amount is then the exact total change
  minus what the reviewed kept rows explain (the line under it says how much sits in rows not kept). To review them
  row by row, re-run on a bigger task, raise `recon.engine.detail-memory-fraction`, or mark the dataset *diff on
  demand* and drill into the part you need.
- **Headline tiles** show the known measures (RWA, EAD, …) that changed first, then the numeric columns with the most
  differing rows, so a 1000-column feed shows the columns that matter, not its first six.
- **Schema change** (red banner, under the review bar): a column the baseline compares is **missing from the test
  run** (dropped, or renamed: a rename shows as one missing and one new column). The banner names the columns per
  dataset; the column cannot be compared, so the dataset is never *MATCH*, its data quality is *ERRORS*, and each
  missing column counts as one **unexplained issue** until it is reviewed (**Review…** next to the column: *Expected* if
  the schema change is intended, *Defect* if not; tick *Also save as a rule* in a template run to accept the same change
  in later runs). A headline measure that is missing shows a tile *RWA – missing in test run* instead of disappearing.
  Columns that are only **new in the test run** are shown as a warning (data quality *WARNINGS*, not counted as an
  issue); set `newColumns: "ERROR"` on the dataset to count them too.
- **Possible stale data** (red): a reference row changed its own values (e.g. collateral COL0021's haircut) but none of
  the rows using it changed the columns that depend on it, so they may not have been recalculated. **Worth a check**
  (blue, lower priority): the reference row only changed because of other reference data upstream, and its users did
  not move; usually caps or floors. Each warning can be reviewed on its row (**Review this warning…**): Expected /
  Explained dismiss it (the overview then just counts *N stale-data warnings reviewed*), Defect / Open keep it.
- **Run details and input files**: who ran it, when, app version, template and version, and for every input file its
  location, size, modification time and SHA-256 (with a copy button).

## 3a. How changes are attributed to causes

A row is blamed on a changed reference row only when the reference change actually reached it:

- Each lookup link (a trade → its collateral, a collateral → its security) has **dependent columns**: the columns of
  the *from* row that are computed from the reference row (a trade's `collateral_value` depends on its collateral).
  A trade whose collateral changed but whose `collateral_value` did not move is **not** blamed on the collateral; its
  row page says so (*linked reference data changed too, but … is not the cause*). Set them in the wizard on the link
  (*Columns … that depend on this reference*) or leave them empty: they are then inferred from the run (columns that
  change in at least 80% of the rows whose reference row changed; same-named columns as a fallback).
- Each dataset can have **calculated columns** (e.g. `rwa`, `ead`): they move with everything and are never counted as
  the row's own change. Also inferred when not set.
- Every changed row then gets one kind:
  - **Reference data**: only dependent / calculated columns moved, and a changed reference row explains them.
  - **Own change**: input columns of the row itself changed (e.g. `risk_weight_pct`) and no linked reference change
    reached it. The cause is named by those columns, e.g. `OWN:risk_weight_pct,rwa`.
  - **Explained by linked rows** (*linked change*, aggregate rows such as a portfolio): the row's change comes from its
    linked detail rows (its trades), so it is never called an own change. The label lists the top causes of those rows
    with their share of the row's change, e.g. *Explained by linked basel_trades: collateral COL0013: eligible Y → N
    (1 row, rwa +2760215.39, 97.34%); …*, and names any changed columns the detail rows do not have (counts, averages).
    The row page, `/explain` and the Excel export use the same wording (driver id `LINKED:trades`).
  - **Reference + own change** (*mixed*): both happened on the same row. The change is shown in full on this cause,
    not split between the parts. The row is explained when its reference root causes are reviewed **and** its own
    change is (a review of the matching own-change cause, or of the row), or when this cause is reviewed as a whole.
  - Removed, added, moved between groups, and **duplicate key** (section 6).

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
- **Wide feeds**: the key column(s) stay visible while you scroll sideways; each row lists its **Changed columns**; the
  grid shows the 30 differing columns with the most mismatches (with a *Columns* picker: all differing here, all
  columns, and a column-name filter). The **Columns** table sorts by *Rows differing*, *Change* or name (click the
  header; wide feeds open sorted by rows differing).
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
| a cause | **Review this cause (its N rows)…** in an opened cause | every row that cause explains |
| a root cause | **Review root cause (all rows it reaches)…** on the red root-cause box (e.g. security SEC0005) | every row whose root causes are all reviewed, wherever the change travelled |
| a dataset | **Review whole dataset…** on the dataset page | every row of it without a more specific review, **including rows not kept for row-level review** (the only review that covers those) |

Badges show the effective review of each row and cause (*Expected · cause* means it comes from the cause review), and
counts like *3 of 10 unexplained*. The review bar and the "still unexplained" box update immediately.

- **Schema changes** are reviewed on the banner of the overview or the dataset page (one review per column). They are
  part of the *unexplained* count (the review bar says e.g. *1 schema change still unexplained*), so a run that lost a
  column is never shown as *No differences*.
- **Explained via its children**: an aggregate row (a portfolio) with no review of its own counts as explained when every
  child row with a difference (its trades) is expected or explained and the children's changes add up to its change
  (within tolerance). Its badge says *via its explained child rows*. A review on the portfolio itself always wins.
- One definition everywhere: *unexplained* = changed, removed, added or duplicate-key rows whose effective review is not
  Expected or Explained. The review bar, the dataset cards, the reconciliation box and the CLI use the same count.
- Click **Unexplained** on a dataset page (or the unexplained count on the overview) to list exactly those rows; the
  **Review status** filter of the grid also shows not reviewed, defect, open, expected or explained rows, and
  **Review all N rows in this view…** reviews the filtered rows.

## 5. Sign-off

The **Review and sign-off** panel on the overview shows the state, who signed and the history. An approver can
**Approve and lock** (if differences are still unexplained, a dialog names how many rows and how much of the headline
measure, e.g. *RWA +1,192,512.99 of +4,438,701.52 unexplained in Basel portfolio*, and how many of them are reviewed as
**Defect**, are schema changes or were **not kept for row-level review**; the dialog also warns when rows were not kept
even if a whole-dataset review covers them) or **Reject** (comment required).
An approved run is locked: reviews are disabled until an approver rejects it. With four-eyes on, the person who ran the
reconciliation sees why they cannot sign it off.

## 6. Data quality

Each dataset gets a verdict, **CLEAN**, **WARNINGS** (duplicate keys in unique-key mode, blank keys, columns new in
the test run) or **ERRORS** (rows with the wrong number of fields, unparseable values, a compared column missing from
the test run: see *Schema change* in section 2). The panel lists the encoding each file was read with,
duplicate keys with their side (A / B) and source line numbers, malformed rows, blank keys, unparseable values per
column and sample unparseable values (side, column, key, line, value). Nothing is silently dropped or guessed.

- **Duplicate keys are issues.** In unique-key mode only the first row of a duplicated key is compared; the key shows
  as *duplicate key* in the grid and in **All issues** (also when its first rows are equal), counts as unexplained until
  reviewed, is counted on the **All issues** tab and card, and is listed in the Excel export. Tick **Key is not unique** to consolidate such rows instead.
- **Totals exclude unparseable values**, and say so: *⚠ 3 values excluded* next to the total of that column and on
  the headline measure.
- **CSV vs Excel**: typed numbers in an Excel sheet are read with the decimal separator of the column (or dataset), so a
  European CSV (`101,25`, `;`-delimited, decimal separator `,`) compares cleanly against an Excel export of the same data.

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
  securities, FX rates). A lookup link (to the full key of the reference) has an optional **dependent columns** field
  and each dataset with lookup links an optional **calculated columns** field (section 3a).
- **First guesses** when files are added, listed in a *Guessed from the files* box so you can check them: technical
  columns ignored (load_ts, run_id …); a business key (`<name>_id`, a trade / deal id, or identifiers such as account +
  isin) rather than a technical row id such as `lot_id`, with a hint if the key is not unique in the sample; numbers
  with a decimal comma (`101,25`, `1.234,50`) set the dataset's decimal separator to `,` (or per column when other
  columns use a dot); a `;` delimiter without such values suggests checking the separator; dates and their formats
  (`2026-11-28`, `28/11/2026`, `28.11.2026`); price / rate / ratio columns get *no total* (rollup none). With **Key is
  not unique**, prices are averaged per key, and any column averaged (or min / max) per key has no total, so it is
  never a headline measure.
- **Edit rules and re-run** on a finished run reopens the wizard with the same files and settings.

## 8. Templates

**Save as template** (admin) on a run stores its whole setup as a versioned template. The dialog asks, per dataset and
side, for a **path pattern** such as `/nas/{date:yyyyMMdd}/trades_a.csv` or `s3://risk/{date}/trades_b.csv` (a path
from this run with its date in it is pre-filled as a pattern); empty keeps this run's file. On the template page:

- **Run this template**: pick a version, a run name and the date, and per file keep the template's source, upload a
  new file, or give a path with placeholders: `{date}`, `{date:yyyyMMdd}` or any `{param}` (you are asked for a value).
- **Explanation rules**: reviews applied automatically to new runs, so only *new* differences remain unexplained.
  - **From a review**: tick **Also save as a rule** when reviewing a row, several rows, a cause, a root cause or a
    warning in a template run (approver or admin). The rule stores the **reviewed A and B values** of every row the
    review covered (up to 10,000). In a later run a row gets the rule's status only if its difference is the same,
    or within the **allowed drift** chosen in the dialog (± an amount or ± a % of the reviewed difference). A row the
    rule targets whose difference changed is marked **Open** with *rule matched but the difference changed: …*, so a
    changed quantity is never hidden by last month's review. Optional **expiry** date: an expired rule is skipped.
  - **By hand** on the template page (admin): by cause id (e.g. `OWN:risk_weight_pct,rwa`), root-cause key, row key or
    whole dataset, with a required **band** on a measure (e.g. rwa change between 0 and 5,000 per row) and optional
    expiry. Rows outside the band are marked Open.
  - When several rules match a row, a rule whose values match beats one whose difference changed, then the most
    specific target wins (row / root cause / warning, then cause, then dataset). Rule-made reviews carry a *rule* tag,
    and the run's audit trail records which rules applied to how many rows (RULE_APPLIED).
  - Rules saved before reviewed values were kept (no values, no band) no longer approve anything: matching rows are
    marked Open (*has no reviewed values*). Re-save them from a review.

## 9. Audit trail and history

**Runs that do not finish**: a queued or running reconciliation can be **cancelled** on its page (by whoever started
it, or an admin); it ends as *CANCELLED*. When the server restarts or its task dies, a queued run is queued again
automatically and a running one is marked *Interrupted (server restarted) — run again*; **Run again** starts the same
setup as a new run.

**Audit trail** lists every run, finished run (with file fingerprints), review, sign-off, template, rule and export,
newest first; filter by run id or event type, expand *details*, or **Download CSV**. **Reconciliations** lists runs
newest first with who ran them, the template and the sign-off state; admins can delete a run (the deletion is audited).
Every view has an **Export to Excel** button for the dataset or scope on screen. The workbook is review evidence:
numbers are real numbers; a cover sheet with the run, files (SHA-256), sign-off state and history, review counts and
unexplained amounts; and per difference row its status, review, where the review came from (row / cause / root cause /
dataset / children / rule), comment, ticket, reviewer, time, rule id and root cause. A **Causes** sheet lists the drivers
(cause, kind, rows, measure change, share of the change, review state) for the whole dataset and, for an aggregate
dataset such as the portfolio, for each changed row; a **Schema Changes** sheet lists missing / new columns and their
review. The download is made by the page
itself, so with security off it is attributed to the name you set.

## 10. CLI verdicts

`--cli` runs write `summary.json` with one **verdict**: `MATCH` (no differences, no schema change),
`ALL_DIFFERENCES_EXPLAINED` (every difference reviewed, e.g. by template rules), `WITHIN_THRESHOLDS` (unexplained
differences within the thresholds file, an allowed schema change, or a new-column warning; the reasons say which), or a
failure: `FAIL_SCHEMA` (a compared column is missing from the test run and not reviewed as expected),
`FAIL_DATA_QUALITY`, `FAIL_TRUNCATED` (rows with differences not kept for row-level review because of the memory cap;
they cannot be checked against reviews or rules), `FAIL_UNEXPLAINED`, `FAIL_THRESHOLD` (exit code 1, in this order of
severity), `ERROR` (exit code 2). Rows not kept fail the run unless the whole dataset is reviewed or the thresholds say
`{"allowTruncated": true}` (then `WITHIN_THRESHOLDS` with a reason line). `--user` is recorded with the OS user and a
CI user (`CI_USER`, `GITHUB_ACTOR`, `BUILD_USER`): *alice (via CLI as builder)*, and four-eyes treats each of them as
the person who ran it. A schema change fails
the run unless the thresholds say `{"allowSchemaChange": true}`; new test-run columns only fail with
`{"allowNewColumns": false}`. `summary.json` lists them under `schemaChanges`. Data-quality findings fail the run unless the thresholds allow them:
`{"allowDataQuality": "WARNINGS"}` (or `"ERRORS"`, or per dataset `{"trades": "WARNINGS", "*": "NONE"}`).

#!/usr/bin/env python3
"""
reconcile.py - compare a baseline dataset (A) with a test-run dataset (B).

Inputs can be CSV, delimited text (.txt/.dat/.psv/.tsv...) or Excel (.xlsx/.xls).
Each feed in the config file gives its name, delimiter, primary key column(s),
column types (text / numeric), numeric tolerance, ignore-decimals, and columns
to ignore.

Usage:
    python reconcile.py --config config.yaml                 # all feeds
    python reconcile.py --config config.yaml --feed trades   # one feed
    python reconcile.py --baseline a.csv --testrun b.csv --key id   # quick ad-hoc run

Outputs (per feed) into --out (default ./reports):
    <feed>_reconcile_<timestamp>.xlsx   Summary, column summary, value diffs, only-in-A/B, duplicates
    <feed>_reconcile_<timestamp>.html   Same, readable in a browser
Exit code: 0 = all feeds match, 1 = differences found, 2 = error.
"""
import argparse
import html
import json
import math
import os
import sys
from datetime import datetime

import pandas as pd

EXCEL_EXT = {".xlsx", ".xlsm", ".xls"}


# --------------------------------------------------------------------------- loading
def load_config(path):
    with open(path, encoding="utf-8") as f:
        if path.lower().endswith((".yaml", ".yml")):
            import yaml
            return yaml.safe_load(f)
        return json.load(f)


def _delim(d):
    if d is None:
        return ","
    return {"\\t": "\t", "tab": "\t", "pipe": "|"}.get(str(d).lower(), d)


def read_dataset(spec, feed, base_dir):
    """spec: a path string or {path, delimiter, sheet, encoding, skip_rows}."""
    if isinstance(spec, str):
        spec = {"path": spec}
    path = spec["path"]
    if not os.path.isabs(path):
        path = os.path.join(base_dir, path)
    ext = os.path.splitext(path)[1].lower()
    if ext in EXCEL_EXT:
        df = pd.read_excel(path, sheet_name=spec.get("sheet", 0), dtype=str,
                           keep_default_na=False, skiprows=spec.get("skip_rows"))
    else:
        df = pd.read_csv(path, sep=_delim(spec.get("delimiter", feed.get("delimiter"))),
                         dtype=str, keep_default_na=False, engine="python",
                         encoding=spec.get("encoding", feed.get("encoding", "utf-8")),
                         skiprows=spec.get("skip_rows"))
    df.columns = [str(c).strip() for c in df.columns]
    return df, path


# --------------------------------------------------------------------------- comparison
def _norm_text(s, rules):
    s = s.astype(str)
    if rules.get("trim", True):
        s = s.str.strip()
    if rules.get("case_insensitive", False):
        s = s.str.upper()
    return s


def compare_column(a, b, rules):
    """Return (mismatch_mask, abs_diff_or_None). a/b are aligned string Series."""
    ctype = rules.get("type", "text")
    if ctype == "numeric":
        na = pd.to_numeric(a.astype(str).str.strip().str.replace(",", "", regex=False), errors="coerce")
        nb = pd.to_numeric(b.astype(str).str.strip().str.replace(",", "", regex=False), errors="coerce")
        if rules.get("ignore_decimals", False):
            na, nb = na.apply(lambda x: math.trunc(x) if pd.notna(x) else x), nb.apply(lambda x: math.trunc(x) if pd.notna(x) else x)
        elif rules.get("round") is not None:
            na, nb = na.round(int(rules["round"])), nb.round(int(rules["round"]))
        tol = float(rules.get("tolerance", 0) or 0)
        diff = (na - nb).abs()
        both_nan = na.isna() & nb.isna()
        one_nan = na.isna() ^ nb.isna()
        mismatch = one_nan | (~both_nan & (diff > tol + 1e-12))
        # both unparsable (e.g. "N/A" vs "NULL"): fall back to text compare
        mismatch |= both_nan & (_norm_text(a, rules) != _norm_text(b, rules))
        return mismatch, (na - nb)
    ta, tb = _norm_text(a, rules), _norm_text(b, rules)
    return ta != tb, None


def reconcile(feed, base_dir="."):
    name = feed["name"]
    keys = feed["primary_key"]
    keys = [keys] if isinstance(keys, str) else list(keys)
    ignore = set(feed.get("ignore_columns", []) or [])
    col_cfg = feed.get("columns", {}) or {}
    defaults = {"type": feed.get("default_type", "text"),
                "tolerance": feed.get("default_tolerance", 0),
                "trim": feed.get("trim", True),
                "case_insensitive": feed.get("case_insensitive", False)}

    A, pa = read_dataset(feed["baseline"], feed, base_dir)
    B, pb = read_dataset(feed["testrun"], feed, base_dir)
    for side, df in (("baseline", A), ("testrun", B)):
        missing = [k for k in keys if k not in df.columns]
        if missing:
            raise ValueError(f"[{name}] key column(s) {missing} not in {side} file. Columns: {list(df.columns)}")

    def keyify(df):
        df = df.copy()
        for k in keys:
            df[k] = df[k].astype(str).str.strip()
        return df
    A, B = keyify(A), keyify(B)

    dupA = A[A.duplicated(keys, keep=False)].assign(_side="baseline")
    dupB = B[B.duplicated(keys, keep=False)].assign(_side="testrun")
    A1 = A.drop_duplicates(keys, keep="first").set_index(keys)
    B1 = B.drop_duplicates(keys, keep="first").set_index(keys)

    only_a_idx = A1.index.difference(B1.index)
    only_b_idx = B1.index.difference(A1.index)
    common_idx = A1.index.intersection(B1.index)

    cols_a = [c for c in A1.columns if c not in ignore]
    cols_b = [c for c in B1.columns if c not in ignore]
    common_cols = [c for c in cols_a if c in cols_b]
    schema = {"only_in_baseline": [c for c in cols_a if c not in cols_b],
              "only_in_testrun": [c for c in cols_b if c not in cols_a],
              "ignored": sorted(c for c in ignore if c in A.columns or c in B.columns)}

    Ac, Bc = A1.loc[common_idx], B1.loc[common_idx]
    col_summary, diff_frames = [], []
    row_has_diff = pd.Series(False, index=common_idx)
    for c in common_cols:
        rules = {**defaults, **(col_cfg.get(c) or {})}
        mism, delta = compare_column(Ac[c], Bc[c], rules)
        n = int(mism.sum())
        row_has_diff |= mism
        rule_txt = rules["type"]
        if rules["type"] == "numeric":
            if rules.get("ignore_decimals"):
                rule_txt += " (ignore decimals)"
            else:
                if rules.get("round") is not None:
                    rule_txt += f" (round {rules['round']})"
                rule_txt += f" (tol {rules.get('tolerance', 0) or 0})"
        elif rules.get("case_insensitive"):
            rule_txt += " (case-insensitive)"
        col_summary.append({"column": c, "rule": rule_txt, "matched_keys": len(common_idx),
                            "mismatches": n,
                            "match_pct": round(100 * (1 - n / len(common_idx)), 2) if len(common_idx) else 100.0})
        if n:
            d = pd.DataFrame({"column": c, "baseline_value": Ac[c][mism], "testrun_value": Bc[c][mism]})
            if delta is not None:
                d["difference"] = (delta[mism] * -1).round(10)  # testrun - baseline
            diff_frames.append(d.reset_index())

    value_diffs = pd.concat(diff_frames, ignore_index=True) if diff_frames else \
        pd.DataFrame(columns=keys + ["column", "baseline_value", "testrun_value", "difference"])

    summary = {
        "feed": name, "baseline_file": pa, "testrun_file": pb, "primary_key": ", ".join(keys),
        "baseline_rows": len(A), "testrun_rows": len(B), "row_count_diff": len(B) - len(A),
        "duplicate_keys_baseline": int(A.duplicated(keys).sum()),
        "duplicate_keys_testrun": int(B.duplicated(keys).sum()),
        "matching_keys": len(common_idx),
        "keys_only_in_baseline": len(only_a_idx), "keys_only_in_testrun": len(only_b_idx),
        "matched_keys_all_columns_equal": int((~row_has_diff).sum()),
        "matched_keys_with_value_diffs": int(row_has_diff.sum()),
        "total_value_diffs": len(value_diffs),
        "columns_compared": len(common_cols),
        "columns_only_in_baseline": ", ".join(schema["only_in_baseline"]),
        "columns_only_in_testrun": ", ".join(schema["only_in_testrun"]),
        "columns_ignored": ", ".join(schema["ignored"]),
    }
    summary["status"] = "MATCH" if (summary["row_count_diff"] == 0 and not len(only_a_idx) and not len(only_b_idx)
                                    and not len(value_diffs) and not schema["only_in_baseline"]
                                    and not schema["only_in_testrun"] and not len(dupA) and not len(dupB)) else "DIFF"
    return {
        "summary": summary,
        "column_summary": pd.DataFrame(col_summary, columns=["column", "rule", "matched_keys", "mismatches", "match_pct"]),
        "value_diffs": value_diffs,
        "only_in_baseline": A1.loc[only_a_idx].reset_index(),
        "only_in_testrun": B1.loc[only_b_idx].reset_index(),
        "duplicates": pd.concat([dupA, dupB], ignore_index=True),
    }


# --------------------------------------------------------------------------- reports
SHEETS = [("column_summary", "Column Summary"), ("value_diffs", "Value Diffs"),
          ("only_in_baseline", "Only In Baseline"), ("only_in_testrun", "Only In TestRun"),
          ("duplicates", "Duplicate Keys")]


def write_excel(res, path, max_rows):
    with pd.ExcelWriter(path, engine="openpyxl") as xw:
        pd.DataFrame(list(res["summary"].items()), columns=["metric", "value"]).to_excel(xw, sheet_name="Summary", index=False)
        for key, title in SHEETS:
            res[key].head(max_rows).to_excel(xw, sheet_name=title, index=False)
        for ws in xw.book.worksheets:
            for col in ws.columns:
                width = max(len(str(c.value)) if c.value is not None else 0 for c in col[:200])
                ws.column_dimensions[col[0].column_letter].width = min(max(10, width + 2), 60)
            ws.freeze_panes = "A2"


def write_html(res, path, max_rows):
    s = res["summary"]
    color = "#1a7f37" if s["status"] == "MATCH" else "#cf222e"
    css = ("body{font-family:Segoe UI,Arial,sans-serif;margin:24px;color:#222}table{border-collapse:collapse;margin:8px 0 24px}"
           "td,th{border:1px solid #ccc;padding:4px 8px;font-size:13px}th{background:#f0f3f6;text-align:left}"
           "h2{margin-top:28px}.st{color:#fff;background:" + color + ";padding:2px 10px;border-radius:4px}")
    parts = [f"<html><head><meta charset='utf-8'><title>Reconcile - {html.escape(s['feed'])}</title><style>{css}</style></head><body>",
             f"<h1>Reconcile: {html.escape(s['feed'])} <span class='st'>{s['status']}</span></h1>",
             "<h2>Summary</h2><table>" + "".join(f"<tr><th>{html.escape(k)}</th><td>{html.escape(str(v))}</td></tr>" for k, v in s.items()) + "</table>"]
    for key, title in SHEETS:
        df = res[key]
        note = f" (showing first {max_rows} of {len(df)})" if len(df) > max_rows else f" ({len(df)})"
        parts.append(f"<h2>{title}{note}</h2>")
        parts.append(df.head(max_rows).to_html(index=False, border=0, na_rep="") if len(df) else "<p>None</p>")
    parts.append(f"<p style='color:#888'>Generated {datetime.now():%Y-%m-%d %H:%M:%S}</p></body></html>")
    with open(path, "w", encoding="utf-8") as f:
        f.write("\n".join(parts))


# --------------------------------------------------------------------------- main
def main():
    ap = argparse.ArgumentParser(description="Reconcile a baseline dataset against a test-run dataset.")
    ap.add_argument("--config", help="YAML or JSON config with a 'feeds' list")
    ap.add_argument("--feed", action="append", help="only run these feed name(s)")
    ap.add_argument("--baseline", help="ad-hoc: baseline file (A)")
    ap.add_argument("--testrun", help="ad-hoc: test-run file (B)")
    ap.add_argument("--key", help="ad-hoc: comma-separated primary key column(s)")
    ap.add_argument("--delimiter", default=",", help="ad-hoc: delimiter (use '\\t' or 'tab' for tab, 'pipe' for |)")
    ap.add_argument("--ignore", default="", help="ad-hoc: comma-separated columns to ignore")
    ap.add_argument("--out", default="reports", help="output folder (default ./reports)")
    ap.add_argument("--max-rows", type=int, default=100000, help="max rows per detail sheet")
    ap.add_argument("--format", default="xlsx,html", help="report formats: xlsx, html or both")
    args = ap.parse_args()

    if args.config:
        cfg = load_config(args.config)
        base_dir = os.path.dirname(os.path.abspath(args.config))
        feeds = cfg["feeds"]
        if args.feed:
            feeds = [f for f in feeds if f["name"] in args.feed]
            if not feeds:
                sys.exit(f"No feed named {args.feed} in config")
    elif args.baseline and args.testrun and args.key:
        base_dir = os.getcwd()
        feeds = [{"name": "adhoc", "baseline": args.baseline, "testrun": args.testrun,
                  "delimiter": args.delimiter, "primary_key": [k.strip() for k in args.key.split(",")],
                  "ignore_columns": [c.strip() for c in args.ignore.split(",") if c.strip()]}]
    else:
        ap.error("give --config, or --baseline, --testrun and --key")

    os.makedirs(args.out, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    fmts = {f.strip().lower() for f in args.format.split(",")}
    any_diff = False
    for feed in feeds:
        res = reconcile(feed, base_dir)
        s = res["summary"]
        any_diff |= s["status"] != "MATCH"
        stem = os.path.join(args.out, f"{feed['name']}_reconcile_{stamp}")
        if "xlsx" in fmts:
            write_excel(res, stem + ".xlsx", args.max_rows)
        if "html" in fmts:
            write_html(res, stem + ".html", args.max_rows)
        print(f"[{s['status']}] {s['feed']}: rows A={s['baseline_rows']} B={s['testrun_rows']} (diff {s['row_count_diff']:+d}) | "
              f"matching keys={s['matching_keys']} only-A={s['keys_only_in_baseline']} only-B={s['keys_only_in_testrun']} | "
              f"keys with value diffs={s['matched_keys_with_value_diffs']} ({s['total_value_diffs']} cell diffs) -> {stem}.*")
    sys.exit(1 if any_diff else 0)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, FileNotFoundError, KeyError) as e:
        print(f"ERROR: {e}", file=sys.stderr)
        sys.exit(2)

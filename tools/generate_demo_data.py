#!/usr/bin/env python3
"""
Generate consistent dummy Basel-style risk data (baseline and test run) with planted, explainable changes.

Feeds (all keyed, linked):
  portfolio  (portfolio_id)                 <- aggregates of trades
  trades     (trade_id, -> portfolio_id, -> collateral_id)
  collateral (collateral_id, -> security_id)
  securities (security_id)

Planted changes in the test run (what the tool should find and explain):
  1. collateral COL0007 and COL0013 become ineligible (eligible Y -> N)  -> trades lose collateral -> EAD/RWA up
  2. security SEC0005 price drops 8%   -> collateral holding it is worth less -> EAD/RWA up (2 hops)
  3. risk weight methodology change for A / A- counterparties in P003 (trade-only change)
  4. trades dropped from P005, new trades booked in P007
  5. one trade moved from P002 to P004
  6. security SEC0031 price changes but nothing references it (no impact)
  7. collateral COL0021 haircut changes, but the trades using it were NOT recalculated (stale: a likely bug)
  8. floating-point noise inside tolerance everywhere

Usage:
  python3 generate_demo_data.py OUT_DIR [--trades N] [--portfolios N] [--seed S]
"""
import argparse, csv, copy, os, random

p = argparse.ArgumentParser()
p.add_argument("out")
p.add_argument("--trades", type=int, default=420)
p.add_argument("--portfolios", type=int, default=8)
p.add_argument("--seed", type=int, default=7)
args = p.parse_args()
random.seed(args.seed)
os.makedirs(args.out, exist_ok=True)

NP = args.portfolios
BL = ["Rates", "FX", "Credit", "Equities", "Commodities", "Rates", "FX", "Securities Financing"]
AC = {"Rates": "Interest Rate", "FX": "Foreign Exchange", "Credit": "Credit", "Equities": "Equity",
      "Commodities": "Commodity", "Securities Financing": "Credit"}
LE = ["LE_UK", "LE_US", "LE_EU", "LE_SG"]
ports = []
for i in range(NP):
    bl = BL[i % len(BL)]
    ports.append(dict(portfolio_id=f"P{i+1:03d}", legal_entity=LE[i // 2 % 4], business_line=bl, asset_class=AC[bl],
                      exposure_class=["Corporate", "Bank", "Sovereign"][i % 3], approach=["IRB", "SA"][i % 2]))
CPTY = [("CP_BARC", "A"), ("CP_JPM", "AA-"), ("CP_DB", "A-"), ("CP_HSBC", "AA-"), ("CP_TOTAL", "A"), ("CP_SHELL", "AA"),
        ("CP_GOVUK", "AA"), ("CP_ACME", "BBB"), ("CP_GLOBEX", "BB+"), ("CP_INITECH", "BBB-")]
RW = {"AA": 20, "AA-": 20, "A": 50, "A-": 50, "BBB": 75, "BBB-": 75, "BB+": 100}
PROD = {"Interest Rate": ["IRS", "XCCY", "CAP"], "Foreign Exchange": ["FXFWD", "FXSWAP", "FXOPT"], "Credit": ["CDS", "TRS", "REPO"],
        "Equity": ["EQSWAP", "EQOPT"], "Commodity": ["CMDFWD", "CMDSWAP"]}

n_sec = max(40, args.trades // 25)
secs = []
for i in range(n_sec):
    t = random.choice(["GOVT", "GOVT", "CORP", "EQUITY"])
    secs.append(dict(security_id=f"SEC{i+1:04d}", isin=f"XS{random.randint(10**9, 10**10-1)}", issuer=random.choice(
        ["UK Treasury", "US Treasury", "Bund", "Acme Corp", "Globex", "Initech", "Umbrella"]), asset_type=t,
        currency=random.choice(["USD", "EUR", "GBP"]), price=f"{random.uniform(80, 120) if t != 'EQUITY' else random.uniform(10, 300):.4f}",
        rating=random.choice(["AAA", "AA", "A", "BBB"]), haircut_pct={"GOVT": "2", "CORP": "8", "EQUITY": "25"}[t],
        as_of_date="2026-11-28", source_ts="2026-11-28 22:00:00"))
sec_by = {s["security_id"]: s for s in secs}

n_col = max(60, args.trades // 7)
cols = []
for i in range(n_col):
    s = secs[i % n_sec] if i not in (4, 9, 16, 22) else secs[4]       # several collateral pieces hold SEC0005
    cols.append(dict(collateral_id=f"COL{i+1:04d}", security_id=s["security_id"], agreement_id=f"CSA{i % 25:03d}",
                     quantity=str(random.randint(1, 40) * 1000), eligible="Y", haircut_pct=s["haircut_pct"], as_of_date="2026-11-28"))

def col_values(c, sec_by):
    s = sec_by[c["security_id"]]
    value = float(c["quantity"]) * float(s["price"])
    adj = value * (1 - float(c["haircut_pct"]) / 100) if c["eligible"] == "Y" else 0.0
    c["market_value"] = f"{value:.2f}"
    c["adjusted_value"] = f"{adj:.2f}"

trades = []
for n in range(1, args.trades + 1):
    pf = ports[(n - 1) * NP // args.trades]
    cp, r = random.choice(CPTY)
    prod = random.choice(PROD[pf["asset_class"]])
    notional = random.choice([1, 2, 5, 10, 25, 50]) * 1_000_000
    mtm = round(random.uniform(-0.03, 0.06) * notional, 2)
    addon = round(notional * random.choice([0.005, 0.01, 0.05, 0.08]), 2)
    coll = random.choice(cols)["collateral_id"] if random.random() < 0.55 else ""
    trades.append(dict(trade_id=f"TRD{n:07d}", portfolio_id=pf["portfolio_id"], as_of_date="2026-11-28", counterparty=cp,
                       cpty_rating=r, product=prod, currency=random.choice(["USD", "EUR", "GBP", "SGD"]), notional=f"{notional:.2f}",
                       mtm=f"{mtm:.2f}", addon=f"{addon:.2f}", collateral_id=coll, risk_weight_pct=str(RW[r]),
                       maturity_date=f"20{random.randint(27, 36)}-{random.randint(1, 12):02d}-15", load_ts="2026-11-29 02:10:00"))
for t, c in zip(trades[3::37], ["COL0007", "COL0013", "COL0005", "COL0010", "COL0017", "COL0023", "COL0021", "COL0021"]):
    t["collateral_id"] = c

def trade_values(t, col_by):
    pse = max(float(t["mtm"]), 0) + float(t["addon"])
    cv = float(col_by[t["collateral_id"]]["adjusted_value"]) if t["collateral_id"] else 0.0
    cv = min(cv, pse * 0.9)
    ead = 1.4 * (pse - cv)
    t["pse"] = f"{pse:.2f}"
    t["collateral_value"] = f"{cv:.2f}"
    t["ead"] = f"{ead:.2f}"
    t["rwa"] = f"{ead * float(t['risk_weight_pct']) / 100:.2f}"

def portfolio_rows(trades, run, ts):
    out = []
    for pf in ports:
        tr = [t for t in trades if t["portfolio_id"] == pf["portfolio_id"]]
        s = lambda k: sum(float(t[k]) for t in tr)
        ead, rwa = s("ead"), s("rwa")
        out.append(dict(pf, as_of_date="2026-11-28", trade_count=len(tr), pse=f"{s('pse'):.2f}", collateral_value=f"{s('collateral_value'):.2f}",
                        ead=f"{ead:.2f}", rwa=f"{rwa:.2f}", avg_risk_weight_pct=f"{100 * rwa / ead if ead else 0:.4f}",
                        capital_requirement=f"{rwa * 0.08:.2f}", run_id=run, load_ts=ts))
    return out

for c in cols: col_values(c, sec_by)
col_by = {c["collateral_id"]: c for c in cols}
for t in trades: trade_values(t, col_by)
base = dict(securities=copy.deepcopy(secs), collateral=copy.deepcopy(cols), trades=copy.deepcopy(trades),
            portfolio=portfolio_rows(trades, "RUN_BASE_20261129", "2026-11-29 02:15:00"))

secs_t = copy.deepcopy(secs)
sb = {s["security_id"]: s for s in secs_t}
sb["SEC0005"]["price"] = f"{float(sb['SEC0005']['price']) * 0.92:.4f}"
sb["SEC0031"]["price"] = f"{float(sb['SEC0031']['price']) * 1.05:.4f}"
for s in secs_t: s["source_ts"] = "2026-12-05 05:00:00"
cols_t = copy.deepcopy(cols)
cb = {c["collateral_id"]: c for c in cols_t}
cb["COL0007"]["eligible"] = "N"
cb["COL0013"]["eligible"] = "N"
for c in cols_t: col_values(c, sb)
stale = {c["collateral_id"]: dict(c) for c in cols_t}
cb["COL0021"]["haircut_pct"] = "15"
col_values(cb["COL0021"], sb)
trades_t = []
for t in copy.deepcopy(trades):
    num = int(t["trade_id"][3:])
    t["load_ts"] = "2026-12-05 06:45:12"
    t["mtm"] = f"{float(t['mtm']) + random.choice([0, 0, 0.001, -0.002]):.3f}"
    if t["portfolio_id"] == "P003" and t["cpty_rating"] in ("A", "A-"):
        t["risk_weight_pct"] = "65"
    if t["portfolio_id"] == "P005" and num % 9 == 0: continue
    if t["trade_id"] == "TRD0000060": t["portfolio_id"] = "P004"
    trades_t.append(t)
for i in range(3):
    t = copy.deepcopy(next(x for x in trades_t if x["portfolio_id"] == "P007"))
    t["trade_id"] = f"TRD9{i:06d}"
    trades_t.append(t)
for t in trades_t: trade_values(t, stale)
test = dict(securities=secs_t, collateral=cols_t, trades=trades_t,
            portfolio=portfolio_rows(trades_t, "RUN_TEST_20261205", "2026-12-05 06:50:30"))

fmt = {"portfolio": (",", "csv"), "trades": ("|", "txt"), "collateral": (",", "csv"), "securities": ("\t", "tsv")}
for name, (delim, ext) in fmt.items():
    for side, data in (("baseline", base), ("testrun", test)):
        rows = data[name]
        with open(os.path.join(args.out, f"{name}_{side}.{ext}"), "w", newline="") as f:
            w = csv.DictWriter(f, fieldnames=list(rows[0].keys()), delimiter=delim)
            w.writeheader()
            w.writerows(rows)
    print(f"{name}: {len(base[name])} baseline rows, {len(test[name])} test-run rows")

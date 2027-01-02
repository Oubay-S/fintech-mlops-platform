"""IEEE-CIS V3 EDA report + summary JSON + figures (Role 4, Part 2).

Run from the repository root after building the cache:

    python -m ml.training.scripts.run_ieee_eda

Outputs:
    ml/training/docs/ieee_eda_report.md
    ml/training/results/ieee_eda_summary.json
    ml/training/docs/figures/ieee_*.png
"""
from __future__ import annotations

import argparse
import json
from datetime import UTC, datetime
from pathlib import Path

import matplotlib

matplotlib.use("Agg")

import matplotlib.pyplot as plt
import matplotlib.ticker as mtick
import numpy as np
import pandas as pd

from ml.ieee.data import load_cache_manifest, load_ieee
from ml.ieee.paths import (
    DOCS_DIR,
    EDA_REPORT_PATH,
    EDA_SUMMARY_PATH,
    FIGURES_DIR,
    RESULTS_DIR,
)
from ml.ieee.preprocessing import (
    add_point_in_time_history,
    history_bucket,
    normalize_device_info,
    training_billing_country,
)
from ml.ieee.schema import (
    DEVICE_INFO_FAMILIES,
    IEEE_LOAD_COLUMNS,
    IEEE_RAW_REQUIRED_COLUMNS,
    IEEE_TARGET,
)


def _pct(x: float) -> str:
    return f"{100.0 * float(x):.2f}%"


def _count_fraud(df: pd.DataFrame, col: str) -> pd.DataFrame:
    grouped = df.groupby(col, dropna=False, observed=True)[IEEE_TARGET].agg(
        rows="count", frauds="sum", fraud_rate="mean"
    )
    grouped["frauds"] = grouped["frauds"].astype(int)
    return grouped.sort_values("rows", ascending=False)


def _markdown_table(df: pd.DataFrame, *, index_name: str | None = None) -> str:
    frame = df.copy()
    if index_name:
        frame = frame.reset_index().rename(columns={frame.index.name or "index": index_name})
    headers = [str(c) for c in frame.columns]
    lines = [
        "| " + " | ".join(headers) + " |",
        "|" + "|".join(["---"] * len(headers)) + "|",
    ]
    for _, row in frame.iterrows():
        cells = []
        for col_name, value in zip(headers, row):
            if "rate" in col_name.lower():
                cells.append(_pct(float(value)))
            elif isinstance(value, (float, np.floating)):
                if np.isnan(value):
                    cells.append("NaN")
                elif abs(value) >= 100:
                    cells.append(f"{value:,.2f}")
                else:
                    cells.append(f"{value:.4f}")
            else:
                cells.append(str(value))
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def _missingness(df: pd.DataFrame) -> pd.DataFrame:
    out = pd.DataFrame(
        {
            "missing_pct": df.isna().mean() * 100.0,
            "missing_rows": df.isna().sum().astype(int),
            "n_unique": df.nunique(dropna=True),
        }
    )
    return out.sort_values("missing_pct", ascending=False)


def _amount_stats(amount: pd.Series) -> dict:
    q = amount.quantile([0.01, 0.5, 0.95, 0.99]).to_dict()
    return {
        "count": int(amount.count()),
        "mean": float(amount.mean()),
        "std": float(amount.std()),
        "min": float(amount.min()),
        "p01": float(q[0.01]),
        "median": float(q[0.5]),
        "p95": float(q[0.95]),
        "p99": float(q[0.99]),
        "max": float(amount.max()),
        "share_le_2500": float((amount <= 2500).mean()),
    }


def build_summary(df: pd.DataFrame, manifest: dict | None) -> dict:
    fraud = df[IEEE_TARGET]
    rows = int(len(df))
    summary: dict = {
        "generated_at": datetime.now(UTC).isoformat(),
        "dataset": "ieee-cis",
        "source_rows": int(manifest["transaction_rows"]) if manifest else rows,
        "source_columns": int(manifest["transaction_columns"]) if manifest else None,
        "identity_rows": int(manifest["identity_rows"]) if manifest else None,
        "identity_columns": int(manifest["identity_columns"]) if manifest else None,
        "rows_selected": rows,
        "columns_selected": int(df.shape[1]),
        "fraud_count": int(fraud.sum()),
        "fraud_rate": float(fraud.mean()),
        "duplicate_transaction_ids": int(df["TransactionID"].duplicated().sum()),
        "identity_coverage": {
            c: float(df[c].notna().mean())
            for c in ("DeviceType", "DeviceInfo")
            if c in df.columns
        },
        "time": {
            "min_seconds": int(df["TransactionDT"].min()),
            "max_seconds": int(df["TransactionDT"].max()),
            "span_days": float(
                (df["TransactionDT"].max() - df["TransactionDT"].min()) / 86400.0
            ),
        },
        "amount": _amount_stats(df["TransactionAmt"]),
        "missingness": {
            c: {
                "missing_pct": float(df[c].isna().mean() * 100.0),
                "n_unique": int(df[c].nunique(dropna=True)),
            }
            for c in IEEE_LOAD_COLUMNS
            if c in df.columns
        },
    }

    # Temporal quintiles (descriptive drift; full PIT model in baseline).
    ordered = df.sort_values(["TransactionDT", "TransactionID"]).reset_index(drop=True)
    n = len(ordered)
    edges = [int(n * i / 5) for i in range(6)]
    quintiles = []
    for i in range(5):
        part = ordered.iloc[edges[i] : edges[i + 1]]
        quintiles.append(
            {
                "quintile": i + 1,
                "rows": int(len(part)),
                "fraud_rate": float(part[IEEE_TARGET].mean()),
                "min_day": float(part["TransactionDT"].min() / 86400.0),
                "max_day": float(part["TransactionDT"].max() / 86400.0),
            }
        )
    summary["temporal_quintiles"] = quintiles

    for col in ("ProductCD", "card4", "card6", "DeviceType"):
        filled = df[col].fillna("MISSING") if col in df.columns else pd.Series(["MISSING"] * n)
        table = _count_fraud(df.assign(_bucket=filled), "_bucket")
        summary[f"fraud_by_{col}"] = {
            str(idx): {
                "rows": int(r.rows),
                "frauds": int(r.frauds),
                "fraud_rate": float(r.fraud_rate),
            }
            for idx, r in table.iterrows()
        }

    if "addr2" in df.columns:
        country_bucket = df["addr2"].map(training_billing_country).fillna("MISSING")
        table = _count_fraud(df.assign(_bucket=country_bucket), "_bucket")
        summary["country_buckets"] = {
            str(idx): {
                "rows": int(r.rows),
                "frauds": int(r.frauds),
                "fraud_rate": float(r.fraud_rate),
            }
            for idx, r in table.iterrows()
        }
        top_addr2 = _count_fraud(df.assign(_addr2=df["addr2"].fillna(-1)), "_addr2").head(10)
        summary["addr2_top_codes"] = {
            str(idx): {
                "rows": int(r.rows),
                "frauds": int(r.frauds),
                "fraud_rate": float(r.fraud_rate),
            }
            for idx, r in top_addr2.iterrows()
        }
    else:
        country_bucket = pd.Series(["MISSING"] * n)
        summary["country_buckets"] = {}

    if "P_emaildomain" in df.columns:
        domain = df["P_emaildomain"].fillna("MISSING")
        top_email = _count_fraud(df.assign(_bucket=domain), "_bucket").head(15)
        summary["email_domains_top"] = {
            str(idx): {
                "rows": int(r.rows),
                "frauds": int(r.frauds),
                "fraud_rate": float(r.fraud_rate),
            }
            for idx, r in top_email.iterrows()
        }
    else:
        summary["email_domains_top"] = {}

    if "DeviceInfo" in df.columns:
        device_os = df["DeviceInfo"].map(normalize_device_info).fillna("MISSING")
        table = _count_fraud(df.assign(_bucket=device_os), "_bucket")
        summary["device_info_os_families"] = {
            str(idx): {
                "rows": int(r.rows),
                "frauds": int(r.frauds),
                "fraud_rate": float(r.fraud_rate),
            }
            for idx, r in table.iterrows()
        }
        summary["device_info_raw_top"] = {
            str(k): int(v)
            for k, v in df["DeviceInfo"].fillna("MISSING").value_counts().head(15).items()
        }
    else:
        summary["device_info_os_families"] = {}

    card_counts = df["card1"].value_counts()
    summary["card1"] = {
        "n_unique": int(df["card1"].nunique()),
        "max_rows_per_card": int(card_counts.max()),
        "share_cards_appearing_once": float((card_counts == 1).mean()),
    }
    card_total = df["card1"].map(card_counts)
    total_buckets = pd.cut(
        card_total,
        bins=[-1, 0, 1, 2, 5, 20, 100, 1e12],
        labels=["cold_start", "1_prior", "2_prior", "3_5", "6_20", "21_100", "100_plus"],
    )
    table = _count_fraud(df.assign(_bucket=total_buckets), "_bucket")
    summary["card1_total_count_buckets"] = {
        str(idx): {
            "rows": int(r.rows),
            "frauds": int(r.frauds),
            "fraud_rate": float(r.fraud_rate),
        }
        for idx, r in table.iterrows()
    }

    # Causal point-in-time history sanity (training proxy card1).
    pit = add_point_in_time_history(df)
    pit_buckets = history_bucket(pit["buyer_tx_count"])
    table = _count_fraud(pd.DataFrame({"bucket": pit_buckets, IEEE_TARGET: pit[IEEE_TARGET]}), "bucket")
    summary["pit_history_buckets"] = {
        str(idx): {
            "rows": int(r.rows),
            "frauds": int(r.frauds),
            "fraud_rate": float(r.fraud_rate),
        }
        for idx, r in table.iterrows()
    }
    summary["pit_history_stats"] = {
        "cold_start_share": float((pit["buyer_has_history"] == 0).mean()),
        "mean_buyer_tx_count": float(pit["buyer_tx_count"].mean()),
        "p95_buyer_tx_count": float(pit["buyer_tx_count"].quantile(0.95)),
        "missing_days_since_prev_pct": float(pit["days_since_prev_tx"].isna().mean() * 100.0),
    }

    summary["device_info_families_supported"] = list(DEVICE_INFO_FAMILIES)
    return summary


def _save_figures(df: pd.DataFrame, summary: dict, fig_dir: Path) -> list[str]:
    fig_dir.mkdir(parents=True, exist_ok=True)
    saved: list[str] = []

    # 1. Fraud rate by ProductCD
    prod = pd.DataFrame(summary["fraud_by_ProductCD"]).T
    fig, ax = plt.subplots(figsize=(7, 4))
    prod["fraud_rate"].astype(float).sort_values().plot(kind="bar", ax=ax, color="#2563eb")
    ax.set_ylabel("Fraud rate")
    ax.set_title("IEEE-CIS fraud rate by ProductCD")
    ax.yaxis.set_major_formatter(mtick.PercentFormatter(1.0))
    fig.tight_layout()
    path = fig_dir / "ieee_fraud_by_product.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    # 2. Fraud rate by DeviceType (with missing bucket)
    dev = pd.DataFrame(summary["fraud_by_DeviceType"]).T
    fig, ax = plt.subplots(figsize=(7, 4))
    dev["fraud_rate"].astype(float).sort_values().plot(kind="bar", ax=ax, color="#7c3aed")
    ax.set_ylabel("Fraud rate")
    ax.set_title("IEEE-CIS fraud rate by DeviceType")
    ax.yaxis.set_major_formatter(mtick.PercentFormatter(1.0))
    fig.tight_layout()
    path = fig_dir / "ieee_fraud_by_device_type.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    # 3. Temporal fraud rate by quintile
    q = pd.DataFrame(summary["temporal_quintiles"])
    fig, ax = plt.subplots(figsize=(7, 4))
    ax.plot(q["quintile"], q["fraud_rate"], marker="o", color="#dc2626")
    ax.set_xlabel("Chronological quintile")
    ax.set_ylabel("Fraud rate")
    ax.set_title("IEEE-CIS temporal fraud rate (chronological quintiles)")
    ax.yaxis.set_major_formatter(mtick.PercentFormatter(1.0))
    fig.tight_layout()
    path = fig_dir / "ieee_temporal_fraud.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    # 4. Amount distribution fraud vs legit
    fig, ax = plt.subplots(figsize=(7, 4))
    for label, color in ((0, "#2563eb"), (1, "#dc2626")):
        values = np.log1p(df.loc[df[IEEE_TARGET] == label, "TransactionAmt"].to_numpy())
        ax.hist(values, bins=60, alpha=0.55, label=f"isFraud={label}", color=color, density=True)
    ax.set_xlabel("log1p(TransactionAmt)")
    ax.set_ylabel("Density")
    ax.set_title("IEEE-CIS amount distribution by label")
    ax.legend()
    fig.tight_layout()
    path = fig_dir / "ieee_amount_distribution.png"
    fig.savefig(path, dpi=130)
    plt.close(fig)
    saved.append(path.name)

    return saved


def render_report(summary: dict, figures: list[str]) -> str:
    missing = pd.DataFrame(summary["missingness"]).T.sort_values(
        "missing_pct", ascending=False
    )
    mobile_line = summary["fraud_by_DeviceType"].get("mobile", {})
    desktop_line = summary["fraud_by_DeviceType"].get("desktop", {})
    missing_dev = summary["fraud_by_DeviceType"].get("MISSING", {})

    def table_from_nested(key: str, label: str) -> str:
        data = summary.get(key, {})
        if not data:
            return "_No data._\n"
        frame = pd.DataFrame(data).T
        frame.index.name = label
        frame["rows"] = frame["rows"].astype(int)
        frame["frauds"] = frame["frauds"].astype(int)
        frame["fraud_rate"] = frame["fraud_rate"].astype(float)
        return _markdown_table(frame, index_name=label)

    lines = [
        "# IEEE-CIS EDA Report — V3 E-Com Checkout (Role 4, Part 2)",
        "",
        f"**Generated:** {summary['generated_at']} · **Dataset:** IEEE-CIS train (transaction + identity join) · **Scope:** `ECOM_PAYMENT` V3 proxy",
        "",
        "## 1. Overview",
        "",
        "| Metric | Value |",
        "|---|---:|",
        f"| Source transaction rows × cols | {summary['source_rows']:,} × {summary['source_columns']} |",
        f"| Identity rows × cols | {summary['identity_rows']:,} × {summary['identity_columns']} |",
        f"| Selected joined rows × cols | {summary['rows_selected']:,} × {summary['columns_selected']} |",
        f"| Fraud / rate | {summary['fraud_count']:,} / {_pct(summary['fraud_rate'])} |",
        f"| Duplicate TransactionID | {summary['duplicate_transaction_ids']} |",
        f"| TransactionDT span | {summary['time']['span_days']:.2f} days |",
        f"| Amount mean / median / p95 / p99 | {summary['amount']['mean']:.2f} / {summary['amount']['median']:.2f} / {summary['amount']['p95']:.2f} / {summary['amount']['p99']:.2f} |",
        f"| Amount ≤ 2,500 | {_pct(summary['amount']['share_le_2500'])} |",
        f"| Identity coverage — DeviceType / DeviceInfo | {_pct(summary['identity_coverage'].get('DeviceType', 0))} / {_pct(summary['identity_coverage'].get('DeviceInfo', 0))} |",
        "",
        "Competition `test_*` labels are hidden; only labeled train files are used.",
        "",
        "## 2. Missingness and cardinality (selected servable columns)",
        "",
        "| Column | Missing % | Unique |",
        "|---|---:|---:|",
    ]
    for col, row in missing.iterrows():
        lines.append(
            f"| `{col}` | {row['missing_pct']:.2f}% | {int(row['n_unique']):,} |"
        )
    lines += [
        "",
        "## 3. Temporal drift",
        "",
        "| Quintile | Rows | Fraud rate | Day range |",
        "|---:|---:|---:|---:|",
    ]
    for q in summary["temporal_quintiles"]:
        lines.append(
            f"| {q['quintile']} | {q['rows']:,} | {_pct(q['fraud_rate'])} | {q['min_day']:.1f}–{q['max_day']:.1f} |"
        )
    lines += [
        "",
        f"![Temporal fraud](figures/{figures[2]})" if len(figures) > 2 else "",
        "",
        "## 4. Fraud by category / product / device",
        "",
        "### ProductCD",
        "",
        table_from_nested("fraud_by_ProductCD", "ProductCD"),
        "",
        "### Card network (`card4`)",
        "",
        table_from_nested("fraud_by_card4", "card4"),
        "",
        "### Card type (`card6`)",
        "",
        table_from_nested("fraud_by_card6", "card6"),
        "",
        "### Device type (identity join; missing is large)",
        "",
        table_from_nested("fraud_by_DeviceType", "DeviceType"),
        "",
        f"DeviceType fraud rate: mobile **{_pct(mobile_line.get('fraud_rate', 0))}**, desktop **{_pct(desktop_line.get('fraud_rate', 0))}**, missing **{_pct(missing_dev.get('fraud_rate', 0))}** — identity-presence coverage shift is material.",
        "",
        "### DeviceInfo OS families (normalized)",
        "",
        table_from_nested("device_info_os_families", "OS family"),
        "",
        "Raw `DeviceInfo` top values:",
        "",
        "| Value | Rows |",
        "|---|---:|",
        *[f"| `{k}` | {v:,} |" for k, v in summary.get("device_info_raw_top", {}).items()],
        "",
        "## 5. Country (`addr2`) and email domain",
        "",
        "`addr2` is a Vesta numeric code. v1 maps only `87` (dominant; likely US) → `US`; other non-null codes collapse to `OTHER` in training. **Serving unmapped non-US ISO (e.g. `MA`) → `MISSING`/null** in v1 to avoid mapping to a rare bucket; note that in this train data both `OTHER` and `MISSING` are elevated-risk relative to `US` (see table), so non-US demo behaviour must be checked in the P3 baseline and the country feature may be dropped if it destabilises calibration.",
        "",
        "### Country buckets",
        "",
        table_from_nested("country_buckets", "bucket"),
        "",
        "### Top `addr2` raw codes",
        "",
        table_from_nested("addr2_top_codes", "addr2"),
        "",
        "### Top purchaser email domains",
        "",
        table_from_nested("email_domains_top", "P_emaildomain"),
        "",
        "## 6. Card history / cold-start feasibility (`card1` proxy)",
        "",
        f"`card1`: **{summary['card1']['n_unique']:,}** unique cards; max **{summary['card1']['max_rows_per_card']:,}** rows/card; **{_pct(summary['card1']['share_cards_appearing_once'])}** of cards appear once.",
        "",
        "### Total card1 transaction count buckets (descriptive)",
        "",
        table_from_nested("card1_total_count_buckets", "card total bucket"),
        "",
        "### Causal point-in-time history buckets (strictly prior timestamps)",
        "",
        table_from_nested("pit_history_buckets", "history bucket"),
        "",
        f"PIT stats: cold-start share **{_pct(summary['pit_history_stats']['cold_start_share'])}**, mean prior count **{summary['pit_history_stats']['mean_buyer_tx_count']:.2f}**, p95 **{summary['pit_history_stats']['p95_buyer_tx_count']:.1f}**, missing days-since-prev **{summary['pit_history_stats']['missing_days_since_prev_pct']:.2f}%**.",
        "",
        "**Proxy interpretation:** `card1` has only 13,553 values but one value can cover up to 14,932 rows (mean prior count ~1,264), so it behaves like a card-range/issuer cluster rather than a single user/card. In the V3 demo `senderId` is one buyer with typically 0–5 purchases. This is a material history-distribution shift; P3/P5 must report low-history/cold-start calibration and review rates, and the model card must document the proxy. Cold-start rows here have 2.57% fraud vs 3.50% overall (descriptive only; model check follows).",
        "",
        "## 7. Amount distribution",
        "",
        f"![Amount distribution](figures/{figures[3]})" if len(figures) > 3 else "",
        "",
        "## 8. V3 mapping and leakage implications",
        "",
        "- **Product code**: `ProductCD` → `itemsSummary[].productCode` mapping (`electronics→W, accessories→R, travel→H, apparel→S, digital/gift-cards→C`); mixed-cart tie-break max line total then alphabetical.",
        "- **Email**: domain only (`P_emaildomain`); full address never sent.",
        "- **Country**: ISO sent by app; ML owns map; `US→87` only if confirmed; unmapped non-US → missing/null v1; never 422.",
        "- **Device**: `DeviceType` direct; `DeviceInfo` normalized to `Windows/macOS/iOS/Android/Other`; `userAgentFamily` excluded from v1 model.",
        "- **Event time**: `hour_of_day` only (UTC); day-of-week is not used because the dataset epoch/timezone reference is not confirmed. Serving uses `transfer.created_at`; `clientTimestamp` is audit-only.",
        "- **History**: training entity `card1`; serving `senderId` from `risk.decisions` (all prior `ECOM_PAYMENT` decisions, current excluded, strict `created_at < transfer.created_at`). Cold-start/low-history slices required in model evaluation.",
        "- **Leakage**: PIT features computed strictly from prior timestamps (no same-timestamp or future rows); raw IDs/labels/masked Vesta groups never enter the feature matrix; encoders fit on fit split only.",
        "- **Tests**: `ml/training/tests/test_ieee_*.py` cover PIT leakage, parity, cold-start, nullable optional fields and artifact contract.",
        "",
        "## 9. Figures",
        "",
        *(f"- `figures/{name}`" for name in figures),
        "",
    ]
    return "\n".join(line for line in lines if line is not None) + "\n"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", default=str(EDA_REPORT_PATH))
    parser.add_argument("--summary", default=str(EDA_SUMMARY_PATH))
    parser.add_argument("--figures-dir", default=str(FIGURES_DIR))
    args = parser.parse_args()

    df = load_ieee()
    manifest = load_cache_manifest()
    summary = build_summary(df, manifest)

    report_path = Path(args.report)
    summary_path = Path(args.summary)
    fig_dir = Path(args.figures_dir)
    report_path.parent.mkdir(parents=True, exist_ok=True)
    summary_path.parent.mkdir(parents=True, exist_ok=True)

    figures = _save_figures(df, summary, fig_dir)
    summary["figures"] = figures
    summary_path.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    report_path.write_text(render_report(summary, figures), encoding="utf-8")
    print(
        json.dumps(
            {
                "rows": summary["rows_selected"],
                "fraud_rate": summary["fraud_rate"],
                "report": str(report_path),
                "summary": str(summary_path),
                "figures": [str(fig_dir / f) for f in figures],
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Compare a TradingView chart export to an exact Python reference CSV."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
from typing import Any

import numpy as np
import pandas as pd


PINE_TO_REFERENCE = {
    "parity_is_ready": "is_ready",
    "parity_vol_risk": "vol_risk",
    "parity_spy_risk": "spy_risk",
    "parity_vix_panic_sell": "vix_panic_sell",
    "parity_hard_vix_zero": "hard_vix_zero",
    "parity_hard_risk": "hard_risk",
    "parity_base_shadow_target": "base_shadow_target",
    "parity_base_target": "base_target_exposure",
    "parity_runner_status_code": "soft_runner_status_code",
    "parity_release_status_code": "soft_runner_release_status_code",
    "parity_contrarian_episode_latched": "contrarian_episode_latched",
    "parity_contrarian_risk_selected": "contrarian_risk_selected",
    "parity_contrarian_sma": "contrarian_sma",
    "parity_contrarian_price_sma_ratio": "contrarian_price_sma_ratio",
    "parity_contrarian_cheap": "contrarian_cheap",
    "parity_contrarian_eligible": "contrarian_eligible",
    "parity_contrarian_active": "contrarian_active",
    "parity_final_target": "final_target_exposure",
    "parity_reason_code": "reason_code",
}

DISCRETE_REFERENCE_COLUMNS = {
    "is_ready",
    "vol_risk",
    "spy_risk",
    "vix_panic_sell",
    "hard_vix_zero",
    "hard_risk",
    "soft_runner_status_code",
    "soft_runner_release_status_code",
    "contrarian_episode_latched",
    "contrarian_risk_selected",
    "contrarian_cheap",
    "contrarian_eligible",
    "contrarian_active",
    "reason_code",
}

PRODUCTION_REQUIRED_COLUMNS = {
    "is_ready",
    "hard_risk",
    "soft_runner_status_code",
    "soft_runner_release_status_code",
    "contrarian_episode_latched",
    "contrarian_risk_selected",
    "contrarian_cheap",
    "contrarian_eligible",
    "contrarian_active",
    "final_target_exposure",
    "reason_code",
}


def normalized(name: str) -> str:
    return re.sub(r"[^a-z0-9]+", "_", str(name).lower()).strip("_")


def resolve_column(columns: list[str], wanted: str) -> str:
    wanted_norm = normalized(wanted)
    exact = [name for name in columns if normalized(name) == wanted_norm]
    if len(exact) == 1:
        return exact[0]
    suffix = [name for name in columns if normalized(name).endswith(wanted_norm)]
    if len(suffix) == 1:
        return suffix[0]
    raise ValueError(
        f"cannot uniquely resolve TradingView column {wanted!r}; candidates={exact or suffix}"
    )


def parse_dates(values: pd.Series) -> pd.DatetimeIndex:
    numeric = pd.to_numeric(values, errors="coerce")
    if numeric.notna().all():
        magnitude = float(numeric.abs().max())
        unit = "s" if magnitude < 1e11 else "ms" if magnitude < 1e14 else "ns"
        parsed = pd.to_datetime(numeric, unit=unit, errors="raise", utc=True)
    else:
        parsed = pd.to_datetime(values, errors="raise", utc=True)
    return pd.DatetimeIndex(parsed.dt.tz_convert(None).dt.normalize())


def compare(
    reference_path: Path,
    tradingview_path: Path,
    *,
    start: str | None,
    end: str | None,
    tolerance: float,
    initialization_boundary_excluded: tuple[str, ...] = (),
) -> dict[str, Any]:
    reference = pd.read_csv(reference_path)
    tradingview = pd.read_csv(tradingview_path)
    if "date" not in reference:
        raise ValueError("reference CSV has no date column")
    reference.index = parse_dates(reference.pop("date"))
    date_column = resolve_column(list(tradingview.columns), "time")
    tradingview.index = parse_dates(tradingview.pop(date_column))
    try:
        canonical_column = resolve_column(
            list(tradingview.columns), "debug_canonical_tqqq_row"
        )
    except ValueError:
        canonical_column = None
    if canonical_column is not None:
        canonical = pd.to_numeric(
            tradingview[canonical_column], errors="raise"
        ).astype(bool)
        tradingview = tradingview.loc[canonical].copy()
    if reference.index.has_duplicates or tradingview.index.has_duplicates:
        raise ValueError("reference or TradingView export contains duplicate daily dates")

    final_target_tv_column = resolve_column(
        list(tradingview.columns), "parity_final_target"
    )
    if "target_changed" in reference:
        reference_transitions = reference["target_changed"].astype(bool)
    else:
        reference_target = pd.to_numeric(
            reference["final_target_exposure"], errors="coerce"
        )
        reference_transitions = pd.Series(
            ~np.isclose(
                reference_target.to_numpy(float),
                reference_target.shift(1, fill_value=0.0).to_numpy(float),
                rtol=0,
                atol=1e-12,
                equal_nan=True,
            ),
            index=reference.index,
            dtype=bool,
        )
    tradingview_target = pd.to_numeric(
        tradingview[final_target_tv_column], errors="coerce"
    )
    tradingview_transitions = ~np.isclose(
        tradingview_target.to_numpy(float),
        tradingview_target.shift(1, fill_value=0.0).to_numpy(float),
        rtol=0,
        atol=1e-12,
        equal_nan=True,
    )
    tradingview_transitions = pd.Series(
        tradingview_transitions, index=tradingview.index, dtype=bool
    )

    if start is not None:
        lower = pd.Timestamp(start)
    else:
        lower = tradingview.index.min()
    if end is not None:
        upper = pd.Timestamp(end)
    else:
        upper = tradingview.index.max()
    reference = reference.loc[lower:upper]
    tradingview = tradingview.loc[lower:upper]
    missing_in_tv = reference.index.difference(tradingview.index)
    extra_in_tv = tradingview.index.difference(reference.index)
    excluded_dates = pd.DatetimeIndex(
        [pd.Timestamp(value).normalize() for value in initialization_boundary_excluded]
    )
    absent_exclusions = excluded_dates.difference(
        reference.index.intersection(tradingview.index)
    )
    if len(absent_exclusions):
        raise ValueError(
            "initialization boundary exclusion is outside common coverage: "
            + ", ".join(value.date().isoformat() for value in absent_exclusions)
        )

    columns: dict[str, Any] = {}
    total_mismatches = 0
    for pine_name, reference_name in PINE_TO_REFERENCE.items():
        tv_name = resolve_column(list(tradingview.columns), pine_name)
        common = reference.index.intersection(tradingview.index).difference(
            excluded_dates
        )
        expected = pd.to_numeric(reference.loc[common, reference_name], errors="coerce").to_numpy(float)
        actual = pd.to_numeric(tradingview.loc[common, tv_name], errors="coerce").to_numpy(float)
        if reference_name in DISCRETE_REFERENCE_COLUMNS:
            mismatch = ~np.isclose(expected, actual, rtol=0, atol=0, equal_nan=True)
        else:
            mismatch = ~np.isclose(expected, actual, rtol=0, atol=tolerance, equal_nan=True)
        mismatch_indexes = np.flatnonzero(mismatch)
        total_mismatches += len(mismatch_indexes)
        finite = np.isfinite(expected) & np.isfinite(actual)
        max_abs_delta = (
            float(np.max(np.abs(expected[finite] - actual[finite])))
            if finite.any()
            else None
        )
        columns[reference_name] = {
            "tradingview_column": tv_name,
            "mismatches": len(mismatch_indexes),
            "max_abs_delta": max_abs_delta,
            "first_mismatch": (
                common[mismatch_indexes[0]].date().isoformat()
                if len(mismatch_indexes)
                else None
            ),
            "last_mismatch": (
                common[mismatch_indexes[-1]].date().isoformat()
                if len(mismatch_indexes)
                else None
            ),
        }

    transition_common = reference.index.intersection(tradingview.index).difference(
        excluded_dates
    )
    transition_mismatch = (
        reference_transitions.loc[transition_common].to_numpy(bool)
        != tradingview_transitions.loc[transition_common].to_numpy(bool)
    )
    transition_indexes = np.flatnonzero(transition_mismatch)
    required_mismatches = sum(
        int(columns[name]["mismatches"])
        for name in PRODUCTION_REQUIRED_COLUMNS
    )
    coverage_exact = not len(missing_in_tv) and not len(extra_in_tv)
    production_passed = bool(
        coverage_exact
        and not len(transition_indexes)
        and required_mismatches == 0
    )
    exact_all_series_passed = bool(coverage_exact and total_mismatches == 0)
    return {
        "schema_version": 2,
        "passed": production_passed,
        "exact_all_series_passed": exact_all_series_passed,
        "reference": str(reference_path),
        "tradingview": str(tradingview_path),
        "window": {
            "start": lower.date().isoformat(),
            "end": upper.date().isoformat(),
            "reference_rows": len(reference),
            "tradingview_rows": len(tradingview),
            "common_rows": len(reference.index.intersection(tradingview.index)),
        },
        "date_coverage": {
            "missing_in_tradingview_count": len(missing_in_tv),
            "missing_in_tradingview_first": (
                missing_in_tv[0].date().isoformat() if len(missing_in_tv) else None
            ),
            "extra_in_tradingview_count": len(extra_in_tv),
            "extra_in_tradingview_first": (
                extra_in_tv[0].date().isoformat() if len(extra_in_tv) else None
            ),
        },
        "explicit_exclusions": [
            {
                "date": value.date().isoformat(),
                "code": "INITIALIZATION_BOUNDARY_EXCLUDED",
                "scope": "value_and_transition_mismatch_counts_only",
            }
            for value in excluded_dates
        ],
        "total_value_mismatches": total_mismatches,
        "production_signal_parity": {
            "passed": production_passed,
            "coverage_exact": coverage_exact,
            "required_columns": sorted(PRODUCTION_REQUIRED_COLUMNS),
            "required_value_mismatches": required_mismatches,
            "transition_mismatches": len(transition_indexes),
            "transition_first_mismatch": (
                transition_common[transition_indexes[0]].date().isoformat()
                if len(transition_indexes)
                else None
            ),
            "transition_last_mismatch": (
                transition_common[transition_indexes[-1]].date().isoformat()
                if len(transition_indexes)
                else None
            ),
        },
        "columns": columns,
    }


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Compare TradingView Data Window CSV with Python reference."
    )
    parser.add_argument("--reference", type=Path, required=True)
    parser.add_argument("--tradingview", type=Path, required=True)
    parser.add_argument("--start")
    parser.add_argument("--end")
    parser.add_argument("--tolerance", type=float, default=1e-9)
    parser.add_argument(
        "--initialization-boundary-excluded",
        action="append",
        default=[],
        metavar="YYYY-MM-DD",
        help=(
            "Explicitly exclude one initialization-boundary date from value and "
            "transition mismatch counts while retaining it in coverage. Repeatable."
        ),
    )
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()

    report = compare(
        args.reference,
        args.tradingview,
        start=args.start,
        end=args.end,
        tolerance=args.tolerance,
        initialization_boundary_excluded=tuple(
            args.initialization_boundary_excluded
        ),
    )
    encoded = json.dumps(report, sort_keys=True, indent=2, allow_nan=False) + "\n"
    if args.report is not None:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(encoded, encoding="utf-8")
    print(encoded, end="")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())

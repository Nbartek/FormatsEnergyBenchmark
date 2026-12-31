import argparse
from functools import lru_cache
import math
from pathlib import Path
import sys

import matplotlib
matplotlib.use("Agg")
from matplotlib.lines import Line2D
import matplotlib.pyplot as plt
from matplotlib.ticker import FixedLocator, FuncFormatter, NullFormatter
import numpy as np
import pandas as pd


VARIANT_STYLES = {
    "CSV (NONE)": {"color": "#1f77b4", "linestyle": "-", "marker": "o"},
    "CSV (GZIP)": {"color": "#1f77b4", "linestyle": (0, (5, 2.5)), "marker": "s"},
    "JSON (NONE)": {"color": "#ff7f0e", "linestyle": "-", "marker": "^"},
    "JSON (GZIP)": {"color": "#ff7f0e", "linestyle": (0, (5, 2.5)), "marker": "v"},
    "PARQUET (NONE)": {"color": "#2ca02c", "linestyle": "-", "marker": "D"},
    "PARQUET (SNAPPY)": {"color": "#2ca02c", "linestyle": (0, (5, 2.5)), "marker": "P"},
}

ROW_FORMATS = {"CSV", "JSON"}
COLUMNAR_FORMATS = {"PARQUET"}

METRIC_META = {
    "RAPL_PKG_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii – domena PKG (wynik główny)",
        "ylabel": "Średnie zużycie energii PKG [J]",
        "is_energy": True,
        "allow_intersections": True,
    },
    "RAPL_DRAM_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii – domena DRAM (wynik główny)",
        "ylabel": "Średnie zużycie energii DRAM [J]",
        "is_energy": True,
        "allow_intersections": True,
    },
    "RAPL_CORE_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii – domena CORE (pomocnicza)",
        "ylabel": "Średnie zużycie energii CORE [J]",
        "is_energy": True,
        "allow_intersections": True,
    },
    "RAPL_DRAM_Share": {
        "prefix": "energy",
        "title": "Udział domeny DRAM w energii (PKG + DRAM)",
        "ylabel": "Udział energii DRAM w (PKG + DRAM) [%]",
        "is_energy": False,
        "allow_intersections": False,
    },
    "Execution_Time": {
        "prefix": "time",
        "title": "Czas wykonania operacji (JMH)",
        "ylabel": "Średni czas wykonania [s/op]",
        "is_energy": False,
        "allow_intersections": False,
    },
    "CPU_Usage_Percent": {
        "prefix": "cpu",
        "title": "Średnie użycie CPU procesu JVM",
        "ylabel": "Użycie CPU (względem wszystkich wątków logicznych) [%]",
        "is_energy": False,
        "allow_intersections": False,
    },
    "CPU_Process_Time": {
        "prefix": "cpu",
        "title": "Czas procesora procesu JVM",
        "ylabel": "Czas CPU procesu [s]",
        "is_energy": False,
        "allow_intersections": False,
    },
}

OPERATION_LABELS = {
    "filterIOIntensive": "Filtrowanie kolumnowe (I/O-intensive)",
    "aggregateCPUIntensive": "Agregacja i obliczenia (CPU-intensive)",
    "joinMixedProfile": "Join z tabelą wymiarów (profil mieszany)",
}

ERROR_BAR_LABELS = {
    "ci999": "99,9% przedział ufności (JMH)",
    "ci95": "95% przedział ufności",
    "sd": "±1 SD (odchylenie standardowe)",
    "se": "±1 SE (błąd standardowy średniej)",
    "none": "brak",
}

ERROR_BAR_COLUMNS = {
    "ci999": "CI999",
    "ci95": "CI95",
    "sd": "SD",
    "se": "SE",
}


def _betacf(a: float, b: float, x: float) -> float:
    """Ułamek łańcuchowy Lentza dla niekompletnej funkcji beta."""
    max_iter = 200
    eps = 3.0e-12
    fpmin = 1.0e-30
    qab = a + b
    qap = a + 1.0
    qam = a - 1.0
    c = 1.0
    d = 1.0 - qab * x / qap
    if abs(d) < fpmin:
        d = fpmin
    d = 1.0 / d
    h = d
    for m in range(1, max_iter + 1):
        m2 = 2 * m
        aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < eps:
            break
    return h


def _betainc(a: float, b: float, x: float) -> float:
    """Zregularyzowana niekompletna funkcja beta I_x(a, b)."""
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    bt = math.exp(
        math.lgamma(a + b)
        - math.lgamma(a)
        - math.lgamma(b)
        + a * math.log(x)
        + b * math.log(1.0 - x)
    )
    if x < (a + 1.0) / (a + b + 2.0):
        return bt * _betacf(a, b, x) / a
    return 1.0 - bt * _betacf(b, a, 1.0 - x) / b


@lru_cache(maxsize=256)
def student_t_ppf(p: float, df: int) -> float:
    """Kwantyl rozkładu t-Studenta (p w (0.5, 1.0), df >= 1) bez zależności od SciPy."""
    if df < 1 or not (0.5 < p < 1.0):
        return float("nan")
    target = 2.0 * (1.0 - p)
    lo, hi = 0.0, 1.0
    while _betainc(df / 2.0, 0.5, df / (df + hi * hi)) > target:
        hi *= 2.0
    for _ in range(100):
        mid = 0.5 * (lo + hi)
        val = _betainc(df / 2.0, 0.5, df / (df + mid * mid))
        if val > target:
            lo = mid
        else:
            hi = mid
    return 0.5 * (lo + hi)


def parse_bool(value) -> bool:
    if isinstance(value, bool):
        return value
    return str(value).strip().lower() == "true"


def to_numeric_series(series: pd.Series) -> pd.Series:
    if series.dtype == object:
        cleaned = series.astype(str).str.replace(",", ".", regex=False)
        return pd.to_numeric(cleaned, errors="coerce")
    return pd.to_numeric(series, errors="coerce")


def build_variant_label(fmt: str, compressed: bool) -> str:
    fmt_upper = str(fmt).strip().upper()
    if not compressed:
        return f"{fmt_upper} (NONE)"
    if fmt_upper == "PARQUET":
        return "PARQUET (SNAPPY)"
    return f"{fmt_upper} (GZIP)"


def extract_operation(benchmark_name: str) -> str:
    base = str(benchmark_name).split(":", 1)[0]
    return base.split(".")[-1]


def extract_metric(benchmark_name: str) -> str:
    name = str(benchmark_name)
    if ":" in name:
        return name.split(":", 1)[1]
    return "Execution_Time"


def is_energy_metric(metric: str) -> bool:
    if metric in METRIC_META:
        return bool(METRIC_META[metric].get("is_energy", False))
    return metric.startswith("RAPL_") and metric.endswith("_Energy")


def allows_intersections(metric: str) -> bool:
    if metric in METRIC_META:
        return bool(METRIC_META[metric].get("allow_intersections", False))
    return is_energy_metric(metric)


def parse_variant_info(variant: str) -> tuple[str, bool]:
    """Zwraca (FORMAT, compressed_bool) na podstawie etykiety wariantu."""
    parts = variant.strip().split(" ", 1)
    fmt = parts[0].upper()
    compressed = "(NONE)" not in variant.upper()
    return fmt, compressed


def classify_meaningful_pair(v1: str, v2: str) -> str | None:
    """
    Zwraca kategorię sensownej pary do wyznaczania przecięć (pkt 21):
    - 'wierszowy vs kolumnowy' (CSV/JSON vs PARQUET)
    - 'z kompresją vs bez' (ten sam format, różna kompresja)
    Dla pozostałych par (np. CSV NONE vs JSON NONE) zwraca None.
    """
    fmt1, comp1 = parse_variant_info(v1)
    fmt2, comp2 = parse_variant_info(v2)

    is_row_1 = fmt1 in ROW_FORMATS
    is_row_2 = fmt2 in ROW_FORMATS
    is_col_1 = fmt1 in COLUMNAR_FORMATS
    is_col_2 = fmt2 in COLUMNAR_FORMATS

    if (is_row_1 and is_col_2) or (is_col_1 and is_row_2):
        return "wierszowy vs kolumnowy"
    if fmt1 == fmt2 and comp1 != comp2:
        return "z kompresją vs bez"
    return None


def enrich_statistics(df: pd.DataFrame) -> pd.DataFrame:
    """Wylicza SE, SD, CI95, CI999 oraz CV [%] na podstawie wyników JMH (Score Error 99.9%, Samples)."""
    df = df.copy()
    if "Samples" in df.columns:
        df["Samples_Num"] = to_numeric_series(df["Samples"])
    else:
        df["Samples_Num"] = np.nan

    se_vals = []
    sd_vals = []
    ci95_vals = []
    ci999_vals = []
    cv_vals = []

    for score, err_999, samples in zip(df["Score"], df["Score_Error"], df["Samples_Num"]):
        ci999 = float(err_999) if pd.notna(err_999) else float("nan")
        n = int(round(float(samples))) if pd.notna(samples) and float(samples) >= 2 else 0
        if n >= 2 and math.isfinite(ci999):
            t_999 = student_t_ppf(0.9995, n - 1)
            t_95 = student_t_ppf(0.975, n - 1)
            se = ci999 / t_999
            sd = se * math.sqrt(n)
            ci95 = se * t_95
            cv = (sd / float(score) * 100.0) if (pd.notna(score) and float(score) > 0.0) else float("nan")
        else:
            se = float("nan")
            sd = float("nan")
            ci95 = float("nan")
            cv = float("nan")

        se_vals.append(se)
        sd_vals.append(sd)
        ci95_vals.append(ci95)
        ci999_vals.append(ci999)
        cv_vals.append(cv)

    df["SE"] = se_vals
    df["SD"] = sd_vals
    df["CI95"] = ci95_vals
    df["CI999"] = ci999_vals
    df["CV_Percent"] = cv_vals
    return df


def validate_benchmark_data(
    df: pd.DataFrame,
    cv_threshold: float = 10.0,
    min_power_w: float = 1.0,
    max_power_w: float = 300.0,
    cv_scope: str = "energy",
    error_bar_mode: str = "ci999",
) -> tuple[bool, list[dict], pd.DataFrame]:
    """
    Automatyczna walidacja danych przed generowaniem wykresów (pkt 15 i pkt 2):
      1. Energia >= 0
      2. CORE <= PKG
      3. Energia niemalejąca względem rozmiaru danych
      4. Współczynnik zmienności CV < próg (domyślnie 10%)
      5. Wiarygodna moc średnia E/t [W]
    """
    records: list[dict] = []
    checks_summary: list[dict] = []

    def add_record(
        check_id: int,
        check_name: str,
        severity: str,
        metric: str,
        operation: str,
        variant: str,
        size_mb: str | int,
        detail: str,
    ) -> None:
        records.append(
            {
                "Check_ID": check_id,
                "Check": check_name,
                "Severity": severity,
                "Metric": metric,
                "Operation": operation,
                "Variant": variant,
                "Size_MB": size_mb,
                "Detail": detail,
            }
        )

    energy_df = df[df["Metric"].apply(is_energy_metric)]
    err_col = ERROR_BAR_COLUMNS.get(error_bar_mode)

    # 1. Energia >= 0 (+ ostrzeżenie, jeśli dolny słupek błędu schodzi poniżej 0)
    c1_fails = 0
    c1_warns = 0
    for _, row in energy_df.iterrows():
        score = row["Score"]
        if pd.isna(score) or score < 0.0:
            c1_fails += 1
            add_record(
                1,
                "Energia >= 0",
                "FAIL",
                row["Metric"],
                row["Operation"],
                row["Variant"],
                int(row["Size_MB"]),
                f"Wartość energii ujemna lub brak: {score}",
            )
        else:
            sd = row["SD"]
            plotted_err = row[err_col] if (err_col and err_col in row.index) else np.nan
            if pd.notna(sd) and score - sd < 0.0:
                c1_warns += 1
                add_record(
                    1,
                    "Energia >= 0",
                    "WARNING",
                    row["Metric"],
                    row["Operation"],
                    row["Variant"],
                    int(row["Size_MB"]),
                    f"Odchylenie standardowe przekracza średnią (mean={score:.4f} J, SD={sd:.4f} J)",
                )
            elif pd.notna(plotted_err) and score - plotted_err < 0.0:
                c1_warns += 1
                add_record(
                    1,
                    "Energia >= 0",
                    "WARNING",
                    row["Metric"],
                    row["Operation"],
                    row["Variant"],
                    int(row["Size_MB"]),
                    f"Dolny słupek błędu ({error_bar_mode}) schodzi poniżej 0 (mean={score:.4f} J, err={plotted_err:.4f} J)",
                )
    checks_summary.append(
        {"id": 1, "name": "Energia >= 0", "fails": c1_fails, "warnings": c1_warns}
    )

    # 2. CORE <= PKG
    c2_fails = 0
    core_df = df[df["Metric"] == "RAPL_CORE_Energy"][["Operation", "Variant", "Size_MB", "Score"]]
    pkg_df = df[df["Metric"] == "RAPL_PKG_Energy"][["Operation", "Variant", "Size_MB", "Score"]]
    if not core_df.empty and not pkg_df.empty:
        merged_cp = core_df.merge(
            pkg_df, on=["Operation", "Variant", "Size_MB"], suffixes=("_CORE", "_PKG")
        )
        for _, row in merged_cp.iterrows():
            if pd.notna(row["Score_CORE"]) and pd.notna(row["Score_PKG"]):
                if row["Score_CORE"] > row["Score_PKG"] + 1e-9:
                    c2_fails += 1
                    add_record(
                        2,
                        "CORE <= PKG",
                        "FAIL",
                        "RAPL_CORE_Energy vs RAPL_PKG_Energy",
                        row["Operation"],
                        row["Variant"],
                        int(row["Size_MB"]),
                        f"CORE ({row['Score_CORE']:.4f} J) > PKG ({row['Score_PKG']:.4f} J)",
                    )
    checks_summary.append({"id": 2, "name": "CORE <= PKG", "fails": c2_fails, "warnings": 0})

    # 3. Energia niemalejąca względem rozmiaru danych
    c3_fails = 0
    for (metric, operation, variant), grp in energy_df.groupby(["Metric", "Operation", "Variant"]):
        g = grp.sort_values("Size_MB")
        sizes = g["Size_MB"].tolist()
        scores = g["Score"].tolist()
        for k in range(len(sizes) - 1):
            if pd.notna(scores[k]) and pd.notna(scores[k + 1]) and scores[k + 1] < scores[k]:
                c3_fails += 1
                delta = scores[k + 1] - scores[k]
                add_record(
                    3,
                    "Energia niemalejąca względem rozmiaru",
                    "FAIL",
                    metric,
                    operation,
                    variant,
                    f"{sizes[k]}->{sizes[k + 1]}",
                    f"Spadek energii przy wzroście danych: {scores[k]:.4f} J ({sizes[k]} MB) -> "
                    f"{scores[k + 1]:.4f} J ({sizes[k + 1]} MB), delta={delta:.4f} J",
                )
    checks_summary.append(
        {"id": 3, "name": "Energia niemalejąca względem rozmiaru", "fails": c3_fails, "warnings": 0}
    )

    # 4. Współczynnik zmienności CV < próg
    c4_fails = 0
    c4_warns = 0
    for _, row in df.iterrows():
        metric_is_energy = is_energy_metric(row["Metric"])
        cv = row["CV_Percent"]
        if pd.isna(cv):
            if metric_is_energy:
                c4_warns += 1
                add_record(
                    4,
                    f"CV < {cv_threshold:g}%",
                    "WARNING",
                    row["Metric"],
                    row["Operation"],
                    row["Variant"],
                    int(row["Size_MB"]),
                    "Nie można wyznaczyć CV (brak Samples >= 2, Score Error lub Score <= 0)",
                )
            continue

        if cv >= cv_threshold:
            is_hard_fail = (cv_scope == "all") or metric_is_energy
            if is_hard_fail:
                c4_fails += 1
                severity = "FAIL"
            else:
                c4_warns += 1
                severity = "WARNING"
            add_record(
                4,
                f"CV < {cv_threshold:g}%",
                severity,
                row["Metric"],
                row["Operation"],
                row["Variant"],
                int(row["Size_MB"]),
                f"CV={cv:.2f}% >= {cv_threshold:g}% (mean={row['Score']:.4f}, SD={row['SD']:.4f})",
            )
    checks_summary.append(
        {"id": 4, "name": f"CV < {cv_threshold:g}%", "fails": c4_fails, "warnings": c4_warns}
    )

    # 5. Wiarygodna moc średnia E/t [W]
    c5_fails = 0
    c5_warns = 0
    time_df = df[df["Metric"] == "Execution_Time"][["Operation", "Variant", "Size_MB", "Score"]]
    if not time_df.empty and not energy_df.empty:
        merged_et = energy_df[
            ["Metric", "Operation", "Variant", "Size_MB", "Score"]
        ].merge(time_df, on=["Operation", "Variant", "Size_MB"], suffixes=("_E", "_T"))
        for _, row in merged_et.iterrows():
            energy_j = row["Score_E"]
            time_s = row["Score_T"]
            metric = row["Metric"]
            if pd.isna(energy_j) or pd.isna(time_s) or time_s <= 0.0:
                c5_fails += 1
                add_record(
                    5,
                    f"Wiarygodna moc średnia E/t [{min_power_w:g}, {max_power_w:g}] W",
                    "FAIL",
                    metric,
                    row["Operation"],
                    row["Variant"],
                    int(row["Size_MB"]),
                    f"Nieprawidłowy czas lub energia do obliczenia E/t (E={energy_j}, t={time_s})",
                )
                continue

            power_w = energy_j / time_s
            if metric == "RAPL_PKG_Energy":
                if not (min_power_w <= power_w <= max_power_w):
                    c5_fails += 1
                    add_record(
                        5,
                        f"Wiarygodna moc średnia E/t [{min_power_w:g}, {max_power_w:g}] W",
                        "FAIL",
                        metric,
                        row["Operation"],
                        row["Variant"],
                        int(row["Size_MB"]),
                        f"Moc średnia PKG poza zakresem: P={power_w:.2f} W "
                        f"(E={energy_j:.4f} J, t={time_s:.4f} s; zakres [{min_power_w:g}, {max_power_w:g}] W)",
                    )
            else:
                if power_w < 0.0 or power_w > max_power_w:
                    c5_fails += 1
                    add_record(
                        5,
                        f"Wiarygodna moc średnia E/t [{min_power_w:g}, {max_power_w:g}] W",
                        "FAIL",
                        metric,
                        row["Operation"],
                        row["Variant"],
                        int(row["Size_MB"]),
                        f"Moc średnia domeny {metric} poza zakresem: P={power_w:.2f} W "
                        f"(E={energy_j:.4f} J, t={time_s:.4f} s; maks. {max_power_w:g} W)",
                    )
    elif not energy_df.empty:
        c5_warns += 1
        add_record(
            5,
            f"Wiarygodna moc średnia E/t [{min_power_w:g}, {max_power_w:g}] W",
            "WARNING",
            "Execution_Time",
            "*",
            "*",
            "*",
            "Brak metryki Execution_Time w pliku CSV — pominięto kontrolę mocy średniej E/t",
        )
    checks_summary.append(
        {
            "id": 5,
            "name": f"Wiarygodna moc średnia E/t [{min_power_w:g}, {max_power_w:g}] W",
            "fails": c5_fails,
            "warnings": c5_warns,
        }
    )

    total_fails = sum(item["fails"] for item in checks_summary)
    report_columns = [
        "Check_ID",
        "Check",
        "Severity",
        "Metric",
        "Operation",
        "Variant",
        "Size_MB",
        "Detail",
    ]
    report_df = pd.DataFrame(records, columns=report_columns)
    return (total_fails == 0), checks_summary, report_df


def build_dram_share_df(df: pd.DataFrame) -> pd.DataFrame:
    """
    Jeśli dostępne są obie domeny PKG i DRAM (pkt 10), wylicza udział procentowy DRAM:
      DRAM / (PKG + DRAM) * 100%
    wraz z propagacją błędów (SE, SD, CI95, CI999).
    """
    pkg_df = df[df["Metric"] == "RAPL_PKG_Energy"]
    dram_df = df[df["Metric"] == "RAPL_DRAM_Energy"]
    if pkg_df.empty or dram_df.empty:
        return pd.DataFrame()

    merged = pkg_df.merge(
        dram_df,
        on=["Operation", "Variant", "Size_MB"],
        suffixes=("_PKG", "_DRAM"),
    )
    if merged.empty:
        return pd.DataFrame()

    rows = []
    for _, row in merged.iterrows():
        p_val = float(row["Score_PKG"])
        d_val = float(row["Score_DRAM"])
        total = p_val + d_val
        if not (math.isfinite(p_val) and math.isfinite(d_val) and total > 0.0):
            continue

        share = 100.0 * d_val / total
        se_p = float(row["SE_PKG"]) if pd.notna(row["SE_PKG"]) else float("nan")
        se_d = float(row["SE_DRAM"]) if pd.notna(row["SE_DRAM"]) else float("nan")
        n_samples = (
            min(int(round(row["Samples_Num_PKG"])), int(round(row["Samples_Num_DRAM"])))
            if pd.notna(row["Samples_Num_PKG"]) and pd.notna(row["Samples_Num_DRAM"])
            else 0
        )

        if math.isfinite(se_p) and math.isfinite(se_d) and n_samples >= 2:
            se_share = (100.0 / (total * total)) * math.hypot(p_val * se_d, d_val * se_p)
            sd_share = se_share * math.sqrt(n_samples)
            ci95_share = se_share * student_t_ppf(0.975, n_samples - 1)
            ci999_share = se_share * student_t_ppf(0.9995, n_samples - 1)
        else:
            se_share = sd_share = ci95_share = ci999_share = float("nan")

        rows.append(
            {
                "Operation": row["Operation"],
                "Metric": "RAPL_DRAM_Share",
                "Variant": row["Variant"],
                "Size_MB": int(row["Size_MB"]),
                "Score": share,
                "Score_Error": ci999_share,
                "Samples_Num": float(n_samples) if n_samples > 0 else np.nan,
                "SE": se_share,
                "SD": sd_share,
                "CI95": ci95_share,
                "CI999": ci999_share,
                "CV_Percent": (sd_share / share * 100.0) if (math.isfinite(sd_share) and share > 0) else np.nan,
                "Unit": "%",
            }
        )

    return pd.DataFrame(rows)


def apply_relative_normalization(df: pd.DataFrame, baseline_variant: str) -> pd.DataFrame:
    """
    Normalizuje wartości metryk względem wariantu bazowego (pkt 25, np. CSV (NONE) = 1.0)
    dla każdego (Metric, Operation, Size_MB) z propagacją niepewności ilorazu.
    """
    baseline_map: dict[tuple[str, str, int], tuple[float, float]] = {}
    base_rows = df[df["Variant"] == baseline_variant]
    if base_rows.empty:
        available = sorted(df["Variant"].unique())
        raise ValueError(
            f"Wariant bazowy '{baseline_variant}' nie występuje w danych. Dostępne: {available}"
        )

    for _, row in base_rows.iterrows():
        key = (row["Metric"], row["Operation"], int(row["Size_MB"]))
        baseline_map[key] = (float(row["Score"]), float(row["SE"]) if pd.notna(row["SE"]) else float("nan"))

    rel_rows = []
    for _, row in df.iterrows():
        key = (row["Metric"], row["Operation"], int(row["Size_MB"]))
        if key not in baseline_map:
            continue
        base_score, base_se = baseline_map[key]
        if not math.isfinite(base_score) or base_score == 0.0:
            continue

        new_row = row.copy()
        val = float(row["Score"])
        ratio = val / base_score
        new_row["Score"] = ratio

        if row["Variant"] == baseline_variant:
            new_row["SE"] = 0.0
            new_row["SD"] = 0.0
            new_row["CI95"] = 0.0
            new_row["CI999"] = 0.0
            new_row["Score_Error"] = 0.0
        else:
            se_val = float(row["SE"]) if pd.notna(row["SE"]) else float("nan")
            n = int(round(float(row["Samples_Num"]))) if pd.notna(row["Samples_Num"]) and float(row["Samples_Num"]) >= 2 else 0
            if math.isfinite(se_val) and math.isfinite(base_se) and val != 0.0 and n >= 2:
                rel_se = abs(ratio) * math.hypot(se_val / val, base_se / base_score)
                new_row["SE"] = rel_se
                new_row["SD"] = rel_se * math.sqrt(n)
                new_row["CI95"] = rel_se * student_t_ppf(0.975, n - 1)
                new_row["CI999"] = rel_se * student_t_ppf(0.9995, n - 1)
                new_row["Score_Error"] = new_row["CI999"]
            else:
                new_row["SE"] = np.nan
                new_row["SD"] = np.nan
                new_row["CI95"] = np.nan
                new_row["CI999"] = np.nan
                new_row["Score_Error"] = np.nan

        rel_rows.append(new_row)

    return pd.DataFrame(rel_rows)


def find_significant_intersections(
    subset: pd.DataFrame,
    se_multiplier: float = 2.0,
) -> list[dict]:
    """
    Wyznacza wyłącznie statystycznie istotne punkty przecięcia na wykresach energii (pkt 20 i 21):
      1. Para wariantów jest sensowna (wierszowy vs kolumnowy LUB z kompresją vs bez).
      2. Zmienia się znak różnicy (d0 * d1 < 0).
      3. |Δ| > se_multiplier * SE(Δ) w obu sąsiednich punktach (domyślnie > 2 błędy standardowe).
    Pozycja przecięcia jest szacowana metodą interpolacji liniowej.
    """
    variants = sorted(subset["Variant"].unique())
    series_map: dict[str, dict[int, tuple[float, float]]] = {}

    for variant in variants:
        v_df = subset[subset["Variant"] == variant].sort_values("Size_MB")
        series_map[variant] = {
            int(sz): (float(sc), float(se) if pd.notna(se) else float("nan"))
            for sz, sc, se in zip(v_df["Size_MB"], v_df["Score"], v_df["SE"])
        }

    intersections = []
    for i in range(len(variants)):
        for j in range(i + 1, len(variants)):
            v1, v2 = variants[i], variants[j]
            pair_type = classify_meaningful_pair(v1, v2)
            if pair_type is None:
                continue

            common_sizes = sorted(set(series_map[v1].keys()) & set(series_map[v2].keys()))
            if len(common_sizes) < 2:
                continue

            for k in range(len(common_sizes) - 1):
                x0, x1 = common_sizes[k], common_sizes[k + 1]
                y1_0, se1_0 = series_map[v1][x0]
                y1_1, se1_1 = series_map[v1][x1]
                y2_0, se2_0 = series_map[v2][x0]
                y2_1, se2_1 = series_map[v2][x1]

                d0 = y1_0 - y2_0
                d1 = y1_1 - y2_1

                # Warunek 1: zmiana znaku różnicy
                if not (d0 * d1 < 0.0):
                    continue

                # Warunek 2: |Δ| > ok. 2 błędy standardowe w obu sąsiednich punktach
                if not all(math.isfinite(v) for v in (se1_0, se2_0, se1_1, se2_1)):
                    continue

                se_diff_0 = math.hypot(se1_0, se2_0)
                se_diff_1 = math.hypot(se1_1, se2_1)
                if se_diff_0 <= 0.0 or se_diff_1 <= 0.0:
                    continue

                z0 = abs(d0) / se_diff_0
                z1 = abs(d1) / se_diff_1
                if not (z0 > se_multiplier and z1 > se_multiplier):
                    continue

                # Szacowanie punktu przecięcia — interpolacja liniowa
                t = d0 / (d0 - d1)
                x_cross = x0 + t * (x1 - x0)
                y_cross = y1_0 + t * (y1_1 - y1_0)

                intersections.append(
                    {
                        "Variant_A": v1,
                        "Variant_B": v2,
                        "Pair_Type": pair_type,
                        "Size_Left_MB": x0,
                        "Size_Right_MB": x1,
                        "Size_MB_Cross": round(float(x_cross), 2),
                        "Value_Cross": round(float(y_cross), 4),
                        "Delta_Left": round(float(d0), 4),
                        "SE_Diff_Left": round(float(se_diff_0), 4),
                        "Z_Left": round(float(z0), 2),
                        "Delta_Right": round(float(d1), 4),
                        "SE_Diff_Right": round(float(se_diff_1), 4),
                        "Z_Right": round(float(z1), 2),
                        "Method": "interpolacja liniowa (szacowane)",
                    }
                )

    return intersections


def _style_plot_kwargs(style: dict) -> dict:
    return {
        "color": style.get("color"),
        "linestyle": style.get("linestyle", "-"),
        "marker": style.get("marker", "o"),
    }


def _format_samples_note(subset: pd.DataFrame, forks: int | None) -> str:
    valid_n = subset["Samples_Num"].dropna().astype(int).unique().tolist()
    if not valid_n:
        return "n = b.d."
    valid_n.sort()
    if len(valid_n) == 1:
        n = valid_n[0]
        if forks and forks > 0 and n % forks == 0:
            iters = n // forks
            fork_word = "fork" if forks == 1 else "forki"
            return f"n = {n} ({forks} {fork_word} × {iters} iteracji)"
        return f"n = {n} (forki × iteracje)"
    return f"n = {valid_n[0]}–{valid_n[-1]} (forki × iteracje)"


def plot_metric_for_operation(
    subset: pd.DataFrame,
    metric: str,
    operation: str,
    output_dir: Path,
    error_bar_mode: str,
    se_multiplier: float,
    forks: int | None,
    relative_baseline: str | None = None,
) -> list[dict]:
    meta = METRIC_META.get(
        metric,
        {
            "prefix": "metric",
            "title": metric,
            "ylabel": subset["Unit"].iloc[0] if "Unit" in subset.columns and not subset.empty else "Wartość",
            "is_energy": is_energy_metric(metric),
            "allow_intersections": allows_intersections(metric),
        },
    )
    op_label = OPERATION_LABELS.get(operation, operation)

    fig, ax = plt.subplots(figsize=(11, 7.2))

    err_col = ERROR_BAR_COLUMNS.get(error_bar_mode)
    legend_handles: list[Line2D] = []
    min_lower_bound = float("inf")

    for variant in sorted(subset["Variant"].unique()):
        v_data = subset[subset["Variant"] == variant].sort_values("Size_MB")
        style = VARIANT_STYLES.get(
            variant, {"color": None, "linestyle": "-", "marker": "o"}
        )
        line_kwargs = _style_plot_kwargs(style)

        x = v_data["Size_MB"].to_numpy(dtype=float)
        y = v_data["Score"].to_numpy(dtype=float)
        yerr = (
            v_data[err_col].to_numpy(dtype=float)
            if (err_col is not None and err_col in v_data.columns)
            else None
        )

        if error_bar_mode != "none" and yerr is not None and not np.all(np.isnan(yerr)):
            safe_yerr = np.nan_to_num(yerr, nan=0.0)
            container = ax.errorbar(
                x,
                y,
                yerr=safe_yerr,
                capsize=4,
                elinewidth=1.3,
                linewidth=2.0,
                markersize=6.0,
                **line_kwargs,
            )
            plotted_color = container.lines[0].get_color()
            lower = np.nanmin(y - safe_yerr)
        else:
            lines = ax.plot(
                x,
                y,
                linewidth=2.0,
                markersize=6.0,
                **line_kwargs,
            )
            plotted_color = lines[0].get_color()
            lower = np.nanmin(y)

        if math.isfinite(float(lower)):
            min_lower_bound = min(min_lower_bound, float(lower))

        # Jawny uchwyt legendy gwarantujący wierne odwzorowanie linii przerywanych (pkt 22)
        legend_handles.append(
            Line2D(
                [0],
                [0],
                color=plotted_color,
                linestyle=style.get("linestyle", "-"),
                marker=style.get("marker", "o"),
                linewidth=2.0,
                markersize=6.0,
                label=variant,
            )
        )

    if relative_baseline is not None:
        ax.axhline(1.0, color="#666666", linestyle=":", linewidth=1.3, zorder=2)

    # Punkty przecięcia wyłącznie dla wykresów energii (pkt 20 i 21)
    intersections: list[dict] = []
    if relative_baseline is None and allows_intersections(metric):
        intersections = find_significant_intersections(subset, se_multiplier=se_multiplier)

    if intersections:
        xs = [p["Size_MB_Cross"] for p in intersections]
        ys = [p["Value_Cross"] for p in intersections]
        ax.scatter(
            xs,
            ys,
            color="#d62728",
            marker="X",
            s=95,
            zorder=10,
        )
        legend_handles.append(
            Line2D(
                [0],
                [0],
                color="#d62728",
                linestyle="None",
                marker="X",
                markersize=8.5,
                label="Szacowane przecięcie (interpolacja liniowa)",
            )
        )
        max_x = float(subset["Size_MB"].max()) if not subset.empty else 0.0
        for idx, pt in enumerate(intersections):
            offset_y = 11 if idx % 2 == 0 else -17
            near_right = max_x > 0 and pt["Size_MB_Cross"] > 0.6 * max_x
            offset_x = -62 if near_right else 6
            ax.annotate(
                f"szac. {pt['Size_MB_Cross']:.1f} MB",
                (pt["Size_MB_Cross"], pt["Value_Cross"]),
                textcoords="offset points",
                xytext=(offset_x, offset_y),
                fontsize=8.5,
                color="#b22222",
                fontweight="bold",
            )

    # Logarytmiczna skala osi X z jawną podziałką (pkt 19)
    tick_sizes = sorted(int(s) for s in subset["Size_MB"].dropna().unique())
    ax.set_xscale("log")
    if tick_sizes:
        ax.xaxis.set_major_locator(FixedLocator(tick_sizes))
        ax.xaxis.set_major_formatter(
            FuncFormatter(lambda val, pos: f"{int(val)}" if float(val).is_integer() else f"{val:g}")
        )
        ax.xaxis.set_minor_formatter(NullFormatter())
        if len(tick_sizes) >= 2:
            ax.set_xlim(tick_sizes[0] * 0.85, tick_sizes[-1] * 1.18)

    if min_lower_bound >= 0.0:
        ax.set_ylim(bottom=0.0)

    if relative_baseline is not None:
        title_str = (
            f"{meta['title']} – wartości względne względem {relative_baseline}\n"
            f"Operacja: {op_label}"
        )
        ylabel_str = f"Wartość względna względem {relative_baseline} [1,0 = baza]"
    else:
        title_str = f"{meta['title']} w funkcji rozmiaru danych\nOperacja: {op_label}"
        ylabel_str = meta["ylabel"]

    ax.set_title(title_str, fontsize=12)
    ax.set_xlabel("Rozmiar bazowego zbioru danych CSV [MB] (skala logarytmiczna)", fontsize=10)
    ax.set_ylabel(ylabel_str, fontsize=10)
    ax.grid(True, which="major", linestyle="--", alpha=0.6)
    ax.grid(True, which="minor", linestyle=":", alpha=0.22)
    ax.legend(handles=legend_handles, loc="best", fontsize=9, handlelength=3.5, framealpha=0.92)

    # Stopka z wymaganymi opisami metodologicznymi (pkt 22, 23, 21)
    samples_note = _format_samples_note(subset, forks)
    err_desc = ERROR_BAR_LABELS.get(error_bar_mode, error_bar_mode)
    footnote_lines = [
        "Kolor oznacza format (CSV, JSON, Parquet), styl linii oznacza kompresję "
        "(ciągła: brak, przerywana: GZIP/Snappy). Linie między punktami mają charakter poglądowy.",
        f"Słupki błędów: {err_desc}; {samples_note}.",
    ]
    if intersections:
        footnote_lines.append(
            f"Zaznaczone punkty przecięcia są wartościami szacowanymi (interpolacja liniowa) "
            f"dla par istotnych statystycznie (|Δ| > {se_multiplier:g} SE w obu sąsiednich punktach)."
        )
    if metric == "CPU_Usage_Percent":
        footnote_lines.append(
            "Źródło CPU%: OperatingSystemMXBean, normalizacja względem wszystkich wątków logicznych CPU. "
            "Interpretować łącznie z wykresem czasu wykonania."
        )
    if relative_baseline is not None:
        footnote_lines.append(
            f"Wartości względne znormalizowane względem {relative_baseline} (= 1,0 dla każdego progu skali)."
        )

    footnote_text = "\n".join(footnote_lines)
    bottom_margin = 0.075 + 0.028 * len(footnote_lines)
    fig.text(
        0.5,
        0.015,
        footnote_text,
        ha="center",
        va="bottom",
        fontsize=8.2,
        color="#333333",
    )
    fig.tight_layout(rect=(0.0, bottom_margin, 1.0, 1.0))

    rel_prefix = "rel_" if relative_baseline is not None else ""
    out_path = output_dir / f"{rel_prefix}{meta['prefix']}_{metric}_{operation}.png"
    fig.savefig(out_path, dpi=300)
    plt.close(fig)

    for pt in intersections:
        pt["Metric"] = metric
        pt["Operation"] = operation

    return intersections


def export_dataset_sizes_summary(
    datasets_dir: Path,
    sizes_mb: list[int],
    output_dir: Path,
) -> Path | None:
    """
    Zestawia rzeczywiste rozmiary plików oraz stopnie kompresji dla każdego formatu
    i progu skali (pkt 13). Zapisuje wynik w <output_dir>/dataset_sizes.csv.
    """
    if not datasets_dir.exists() or not datasets_dir.is_dir():
        return None

    file_specs = [
        ("CSV", "NONE", "CSV (NONE)", "data_{size}MB_NONE.csv"),
        ("CSV", "GZIP", "CSV (GZIP)", "data_{size}MB_GZIP.csv.gz"),
        ("JSON", "NONE", "JSON (NONE)", "data_{size}MB_NONE.json"),
        ("JSON", "GZIP", "JSON (GZIP)", "data_{size}MB_GZIP.json.gz"),
        ("PARQUET", "NONE", "PARQUET (NONE)", "data_{size}MB_NONE.parquet"),
        ("PARQUET", "SNAPPY", "PARQUET (SNAPPY)", "data_{size}MB_SNAPPY.parquet"),
    ]

    rows = []
    for size in sorted(set(sizes_mb)):
        size_bytes_map: dict[str, int] = {}
        for _, _, variant, pattern in file_specs:
            fpath = datasets_dir / pattern.format(size=size)
            if fpath.exists() and fpath.is_file():
                size_bytes_map[variant] = fpath.stat().st_size

        if not size_bytes_map:
            continue

        csv_none_bytes = size_bytes_map.get("CSV (NONE)")
        for fmt, comp, variant, pattern in file_specs:
            fbytes = size_bytes_map.get(variant)
            if fbytes is None:
                continue
            uncomp_variant = f"{fmt} (NONE)"
            uncomp_bytes = size_bytes_map.get(uncomp_variant)
            ratio_vs_csv = (fbytes / csv_none_bytes) if (csv_none_bytes and csv_none_bytes > 0) else float("nan")
            comp_ratio = (uncomp_bytes / fbytes) if (uncomp_bytes and fbytes > 0) else float("nan")
            space_saving_pct = ((1.0 - fbytes / uncomp_bytes) * 100.0) if (uncomp_bytes and uncomp_bytes > 0) else float("nan")

            rows.append(
                {
                    "Base_Size_MB": size,
                    "Format": fmt,
                    "Compression": comp,
                    "Variant": variant,
                    "File_Name": pattern.format(size=size),
                    "Size_Bytes": fbytes,
                    "Size_MiB": round(fbytes / (1024.0 * 1024.0), 3),
                    "Size_MB_Decimal": round(fbytes / 1_000_000.0, 3),
                    "Ratio_vs_CSV_NONE": round(ratio_vs_csv, 4) if math.isfinite(ratio_vs_csv) else np.nan,
                    "Compression_Ratio_vs_Format_NONE": round(comp_ratio, 4) if math.isfinite(comp_ratio) else np.nan,
                    "Space_Saving_vs_Format_NONE_Percent": round(space_saving_pct, 2) if math.isfinite(space_saving_pct) else np.nan,
                }
            )

    if not rows:
        return None

    out_csv = output_dir / "dataset_sizes.csv"
    pd.DataFrame(rows).to_csv(out_csv, index=False)
    return out_csv


def main() -> None:
    project_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description=(
            "Waliduje wyniki JMH/RAPL i generuje wykresy skalowania energetycznego oraz wydajnościowego "
            "zgodnie z wymaganiami metodycznymi projektu."
        )
    )
    parser.add_argument(
        "--input",
        type=Path,
        default=project_root / "benchmark_results.csv",
        help="Ścieżka do pliku CSV z wynikami JMH (domyślnie: <root>/benchmark_results.csv).",
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=project_root / "plots",
        help="Katalog docelowy dla wygenerowanych wykresów i raportów (domyślnie: <root>/plots).",
    )
    parser.add_argument(
        "--error-bars",
        choices=["ci999", "ci95", "sd", "se", "none"],
        default="ci999",
        help=(
            "Typ słupków błędów na wykresach: ci999 (domyślny, 99.9%% przedział ufności JMH), "
            "ci95 (95%% CI), sd (±1 SD), se (±1 SE), none (brak)."
        ),
    )
    parser.add_argument(
        "--no-error-bars",
        action="store_true",
        help="Alias dla --error-bars none (wyłącza słupki błędów).",
    )
    parser.add_argument(
        "--forks",
        type=int,
        default=None,
        help="Liczba forków JMH (opcjonalnie, do dokładnego opisu n = forki × iteracje w stopce wykresu).",
    )
    parser.add_argument(
        "--cv-threshold",
        type=float,
        default=10.0,
        help="Maksymalny dopuszczalny współczynnik zmienności CV [%%] w walidacji (domyślnie: 10.0).",
    )
    parser.add_argument(
        "--cv-scope",
        choices=["energy", "all"],
        default="energy",
        help="Zakres wymuszania progu CV w walidacji: energy (domyślnie metryki RAPL) lub all (wszystkie metryki).",
    )
    parser.add_argument(
        "--min-power-w",
        type=float,
        default=1.0,
        help="Minimalna wiarygodna moc średnia E/t [W] dla domeny PKG w walidacji (domyślnie: 1.0).",
    )
    parser.add_argument(
        "--max-power-w",
        type=float,
        default=300.0,
        help="Maksymalna wiarygodna moc średnia E/t [W] w walidacji (domyślnie: 300.0).",
    )
    parser.add_argument(
        "--crossover-se-mult",
        type=float,
        default=2.0,
        help="Minimalna krotność błędu standardowego różnicy |Δ| > k·SE w obu punktach dla przecięć (domyślnie: 2.0).",
    )
    parser.add_argument(
        "--allow-invalid",
        action="store_true",
        help="Pozwala wygenerować wykresy diagnostyczne mimo błędów walidacji danych (z ostrzeżeniem).",
    )
    parser.add_argument(
        "--relative-to",
        type=str,
        default=None,
        help="Generuje wykresy w wartościach względnych względem wskazanego wariantu (np. 'CSV (NONE)').",
    )
    parser.add_argument(
        "--relative",
        action="store_true",
        help="Skrót dla --relative-to 'CSV (NONE)' (np. do osobnej prezentacji wyników laptopa).",
    )
    parser.add_argument(
        "--datasets-dir",
        type=Path,
        default=None,
        help=(
            "Katalog z plikami zbiorów danych (do wygenerowania zestawienia rzeczywistych rozmiarów "
            "i stopni kompresji dataset_sizes.csv — pkt 13; domyślnie <root>/datasets lub <input_dir>/datasets)."
        ),
    )
    args = parser.parse_args()

    error_bar_mode = "none" if args.no_error_bars else args.error_bars
    relative_baseline = args.relative_to or ("CSV (NONE)" if args.relative else None)

    if not args.input.exists():
        raise FileNotFoundError(
            f"Nie znaleziono pliku z wynikami: {args.input}. "
            "Uruchom najpierw benchmark JMH (EnergyBenchmark), aby wygenerować benchmark_results.csv."
        )

    df = pd.read_csv(args.input)
    required_cols = {"Benchmark", "Score", "Param: format", "Param: compressed", "Param: sizeMB"}
    missing = required_cols - set(df.columns)
    if missing:
        raise ValueError(f"Plik CSV nie zawiera wymaganych kolumn JMH: {sorted(missing)}")

    df["Compressed_Bool"] = df["Param: compressed"].apply(parse_bool)
    df["Variant"] = [
        build_variant_label(fmt, comp)
        for fmt, comp in zip(df["Param: format"], df["Compressed_Bool"])
    ]
    df["Size_MB"] = to_numeric_series(df["Param: sizeMB"]).astype(int)
    df["Score"] = to_numeric_series(df["Score"])

    error_col = next((c for c in df.columns if c.startswith("Score Error")), None)
    if error_col is not None:
        df["Score_Error"] = to_numeric_series(df[error_col])
    else:
        df["Score_Error"] = np.nan

    df["Operation"] = df["Benchmark"].apply(extract_operation)
    df["Metric"] = df["Benchmark"].apply(extract_metric)
    df = enrich_statistics(df)

    args.output_dir.mkdir(parents=True, exist_ok=True)

    # Krok 1: Automatyczna walidacja danych (pkt 15)
    passed, checks_summary, report_df = validate_benchmark_data(
        df=df,
        cv_threshold=args.cv_threshold,
        min_power_w=args.min_power_w,
        max_power_w=args.max_power_w,
        cv_scope=args.cv_scope,
        error_bar_mode=error_bar_mode,
    )

    validation_csv = args.output_dir / "validation_report.csv"
    report_df.to_csv(validation_csv, index=False)

    print("=== Walidacja danych wejściowych ===")
    for item in checks_summary:
        status = "OK" if item["fails"] == 0 else f"BŁĄD ({item['fails']})"
        warn_suffix = f", ostrzeżenia: {item['warnings']}" if item["warnings"] > 0 else ""
        print(f"  [{item['id']}] {item['name']}: {status}{warn_suffix}")
    print(f"Szczegółowy raport walidacji zapisano w: {validation_csv}")

    if not passed:
        if not args.allow_invalid:
            print(
                "PRZERWANO: Dane nie przeszły automatycznej walidacji. "
                "Sprawdź validation_report.csv lub użyj --allow-invalid do wygenerowania wykresów diagnostycznych.",
                file=sys.stderr,
            )
            sys.exit(1)
        print(
            "UWAGA: Kontynuacja z flagą --allow-invalid mimo błędów walidacji — "
            "wygenerowane wykresy mają charakter wyłącznie diagnostyczny.",
            file=sys.stderr,
        )

    # Informacja o domenach głównych (pkt 10) i opcjonalny wykres udziału DRAM
    present_metrics = set(df["Metric"].unique())
    if "RAPL_DRAM_Energy" not in present_metrics:
        print(
            "Informacja: Brak domeny RAPL_DRAM_Energy w danych wejściowych "
            "(wyniki główne: PKG; domena CORE oznaczona jako pomocnicza)."
        )

    dram_share_df = build_dram_share_df(df)
    plot_df = pd.concat([df, dram_share_df], ignore_index=True) if not dram_share_df.empty else df

    if relative_baseline is not None:
        # Udział procentowy DRAM nie wymaga normalizacji względnej względem CSV (NONE)
        base_for_rel = plot_df[plot_df["Metric"] != "RAPL_DRAM_Share"]
        plot_df = apply_relative_normalization(base_for_rel, relative_baseline)

    # Preferowana kolejność generowania metryk: domeny główne najpierw, CORE pomocniczo
    metric_order = [
        "RAPL_PKG_Energy",
        "RAPL_DRAM_Energy",
        "RAPL_DRAM_Share",
        "RAPL_CORE_Energy",
        "Execution_Time",
        "CPU_Usage_Percent",
        "CPU_Process_Time",
    ]
    sorted_metrics = sorted(
        plot_df["Metric"].unique(),
        key=lambda m: (metric_order.index(m) if m in metric_order else len(metric_order), m),
    )

    all_intersections = []
    generated_count = 0

    for metric in sorted_metrics:
        metric_df = plot_df[plot_df["Metric"] == metric]
        for operation in sorted(metric_df["Operation"].unique()):
            subset = metric_df[metric_df["Operation"] == operation]
            if subset.empty:
                continue
            intersections = plot_metric_for_operation(
                subset=subset,
                metric=metric,
                operation=operation,
                output_dir=args.output_dir,
                error_bar_mode=error_bar_mode,
                se_multiplier=args.crossover_se_mult,
                forks=args.forks,
                relative_baseline=relative_baseline,
            )
            all_intersections.extend(intersections)
            generated_count += 1

    intersection_cols = [
        "Metric",
        "Operation",
        "Variant_A",
        "Variant_B",
        "Pair_Type",
        "Size_Left_MB",
        "Size_Right_MB",
        "Size_MB_Cross",
        "Value_Cross",
        "Delta_Left",
        "SE_Diff_Left",
        "Z_Left",
        "Delta_Right",
        "SE_Diff_Right",
        "Z_Right",
        "Method",
    ]
    intersections_csv = args.output_dir / (
        "summary_intersections_relative.csv" if relative_baseline else "summary_intersections.csv"
    )
    if all_intersections:
        inter_df = pd.DataFrame(all_intersections, columns=intersection_cols)
        inter_df.to_csv(intersections_csv, index=False)
        print(f"Wykryto {len(all_intersections)} istotnych punktów przecięcia — zapisano w: {intersections_csv}")
    else:
        pd.DataFrame(columns=intersection_cols).to_csv(intersections_csv, index=False)
        print("Nie wykryto statystycznie istotnych punktów przecięcia dla sensownych par na wykresach energii.")

    formats_found = sorted(df["Param: format"].astype(str).unique())
    sizes_found = sorted(df["Size_MB"].unique().tolist())

    # Zestawienie rzeczywistych rozmiarów plików i stopni kompresji (pkt 13)
    candidate_datasets_dirs = []
    if args.datasets_dir is not None:
        candidate_datasets_dirs.append(args.datasets_dir)
    else:
        candidate_datasets_dirs.extend([args.input.resolve().parent / "datasets", project_root / "datasets"])
    for ddir in candidate_datasets_dirs:
        sizes_csv = export_dataset_sizes_summary(ddir, sizes_found, args.output_dir)
        if sizes_csv is not None:
            print(f"Zestawienie rzeczywistych rozmiarów plików i stopni kompresji zapisano w: {sizes_csv}")
            break

    print(f"Wygenerowano {generated_count} wykresów w katalogu: {args.output_dir}")
    print(f"Formaty obecne w danych: {', '.join(formats_found)} | Rozmiary [MB]: {sizes_found}")


if __name__ == "__main__":
    main()

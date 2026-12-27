import argparse
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd


VARIANT_STYLES = {
    "CSV (NONE)": {"color": "#1f77b4", "linestyle": "-", "marker": "o"},
    "CSV (GZIP)": {"color": "#1f77b4", "linestyle": "--", "marker": "s"},
    "JSON (NONE)": {"color": "#ff7f0e", "linestyle": "-", "marker": "^"},
    "JSON (GZIP)": {"color": "#ff7f0e", "linestyle": "--", "marker": "v"},
    "PARQUET (NONE)": {"color": "#2ca02c", "linestyle": "-", "marker": "D"},
    "PARQUET (SNAPPY)": {"color": "#2ca02c", "linestyle": "--", "marker": "P"},
}

METRIC_META = {
    "RAPL_PKG_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii (Domena PKG)",
        "ylabel": "Średnie zużycie energii [J]",
    },
    "RAPL_DRAM_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii (Domena DRAM)",
        "ylabel": "Średnie zużycie energii [J]",
    },
    "RAPL_CORE_Energy": {
        "prefix": "energy",
        "title": "Zużycie energii (Domena CORE)",
        "ylabel": "Średnie zużycie energii [J]",
    },
    "Execution_Time": {
        "prefix": "time",
        "title": "Czas wykonania operacji",
        "ylabel": "Średni czas wykonania [s/op]",
    },
    "CPU_Usage_Percent": {
        "prefix": "cpu",
        "title": "Średnie użycie CPU procesu",
        "ylabel": "Użycie CPU [%]",
    },
    "CPU_Process_Time": {
        "prefix": "cpu",
        "title": "Czas procesora procesu JVM",
        "ylabel": "Czas CPU [s]",
    },
}

OPERATION_LABELS = {
    "filterIOIntensive": "Filtrowanie kolumnowe (I/O-intensive)",
    "aggregateCPUIntensive": "Agregacja i obliczenia (CPU-intensive)",
    "joinMixedProfile": "Join z tabelą wymiarów (profil mieszany)",
}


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


def find_intersections(subset: pd.DataFrame) -> list[dict]:
    """Wyznacza punkty przecięcia między krzywymi par wariantów (interpolacja liniowa)."""
    variants = sorted(subset["Variant"].unique())
    series_map = {}
    for variant in variants:
        v_df = subset[subset["Variant"] == variant].sort_values("Size_MB")
        series_map[variant] = dict(zip(v_df["Size_MB"].tolist(), v_df["Score"].tolist()))

    intersections = []
    for i in range(len(variants)):
        for j in range(i + 1, len(variants)):
            v1, v2 = variants[i], variants[j]
            common_sizes = sorted(set(series_map[v1].keys()) & set(series_map[v2].keys()))
            if len(common_sizes) < 2:
                continue

            for k in range(len(common_sizes) - 1):
                x0, x1 = common_sizes[k], common_sizes[k + 1]
                y1_0, y1_1 = series_map[v1][x0], series_map[v1][x1]
                y2_0, y2_1 = series_map[v2][x0], series_map[v2][x1]
                d0 = y1_0 - y2_0
                d1 = y1_1 - y2_1

                if d0 * d1 < 0:
                    t = d0 / (d0 - d1)
                    x_cross = x0 + t * (x1 - x0)
                    y_cross = y1_0 + t * (y1_1 - y1_0)
                    intersections.append(
                        {
                            "Variant_A": v1,
                            "Variant_B": v2,
                            "Size_MB_Cross": round(float(x_cross), 2),
                            "Value_Cross": round(float(y_cross), 4),
                        }
                    )
    return intersections


def plot_metric_for_operation(
    subset: pd.DataFrame,
    metric: str,
    operation: str,
    output_dir: Path,
    show_error_bars: bool,
) -> list[dict]:
    meta = METRIC_META.get(
        metric,
        {
            "prefix": "metric",
            "title": metric,
            "ylabel": subset["Unit"].iloc[0] if "Unit" in subset.columns and not subset.empty else "Wartość",
        },
    )
    op_label = OPERATION_LABELS.get(operation, operation)

    fig, ax = plt.subplots(figsize=(11, 6.5))

    for variant in sorted(subset["Variant"].unique()):
        v_data = subset[subset["Variant"] == variant].sort_values("Size_MB")
        style = VARIANT_STYLES.get(variant, {"linestyle": "-", "marker": "o"})

        x = v_data["Size_MB"].to_numpy()
        y = v_data["Score"].to_numpy()
        yerr = v_data["Score_Error"].to_numpy() if "Score_Error" in v_data.columns else None

        if show_error_bars and yerr is not None and not np.all(np.isnan(yerr)):
            safe_yerr = np.nan_to_num(yerr, nan=0.0)
            ax.errorbar(
                x,
                y,
                yerr=safe_yerr,
                label=variant,
                capsize=4,
                linewidth=2,
                markersize=6,
                **style,
            )
        else:
            ax.plot(x, y, label=variant, linewidth=2, markersize=6, **style)

    intersections = find_intersections(subset)
    if intersections:
        xs = [p["Size_MB_Cross"] for p in intersections]
        ys = [p["Value_Cross"] for p in intersections]
        ax.scatter(
            xs,
            ys,
            color="#d62728",
            marker="X",
            s=90,
            zorder=10,
            label="Punkt przecięcia",
        )
        for idx, pt in enumerate(intersections):
            offset_y = 10 if idx % 2 == 0 else -16
            ax.annotate(
                f"{pt['Size_MB_Cross']:.1f} MB",
                (pt["Size_MB_Cross"], pt["Value_Cross"]),
                textcoords="offset points",
                xytext=(6, offset_y),
                fontsize=8,
                color="#b22222",
                fontweight="bold",
            )

    ax.set_title(f"{meta['title']} w funkcji rozmiaru danych\nOperacja: {op_label}", fontsize=12)
    ax.set_xlabel("Rozmiar bazowego zbioru danych [MB]", fontsize=10)
    ax.set_ylabel(meta["ylabel"], fontsize=10)
    ax.grid(True, linestyle="--", alpha=0.6)
    ax.legend(loc="best", fontsize=9)
    fig.tight_layout()

    out_path = output_dir / f"{meta['prefix']}_{metric}_{operation}.png"
    fig.savefig(out_path, dpi=300)
    plt.close(fig)

    for pt in intersections:
        pt["Metric"] = metric
        pt["Operation"] = operation

    return intersections


def main() -> None:
    project_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(
        description="Generuje wykresy skalowania energetycznego i wydajnościowego z wyników JMH (benchmark_results.csv)."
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
        help="Katalog docelowy dla wygenerowanych wykresów (domyślnie: <root>/plots).",
    )
    parser.add_argument(
        "--no-error-bars",
        action="store_true",
        help="Wyłącza słupki błędów (Score Error 99.9%) na wykresach.",
    )
    args = parser.parse_args()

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

    args.output_dir.mkdir(parents=True, exist_ok=True)

    all_intersections = []
    generated_count = 0

    for metric in sorted(df["Metric"].unique()):
        metric_df = df[df["Metric"] == metric]
        for operation in sorted(metric_df["Operation"].unique()):
            subset = metric_df[metric_df["Operation"] == operation]
            if subset.empty:
                continue
            intersections = plot_metric_for_operation(
                subset=subset,
                metric=metric,
                operation=operation,
                output_dir=args.output_dir,
                show_error_bars=not args.no_error_bars,
            )
            all_intersections.extend(intersections)
            generated_count += 1

    intersections_csv = args.output_dir / "summary_intersections.csv"
    if all_intersections:
        inter_df = pd.DataFrame(
            all_intersections,
            columns=["Metric", "Operation", "Variant_A", "Variant_B", "Size_MB_Cross", "Value_Cross"],
        )
        inter_df.to_csv(intersections_csv, index=False)
        print(f"Wykryto {len(all_intersections)} punktów przecięcia — zapisano w: {intersections_csv}")
    else:
        pd.DataFrame(
            columns=["Metric", "Operation", "Variant_A", "Variant_B", "Size_MB_Cross", "Value_Cross"]
        ).to_csv(intersections_csv, index=False)
        print("Nie wykryto punktów przecięcia w aktualnym zakresie rozmiarów danych.")

    formats_found = sorted(df["Param: format"].astype(str).unique())
    sizes_found = sorted(df["Size_MB"].unique().tolist())
    print(f"Wygenerowano {generated_count} wykresów w katalogu: {args.output_dir}")
    print(f"Formaty obecne w danych: {', '.join(formats_found)} | Rozmiary [MB]: {sizes_found}")


if __name__ == "__main__":
    main()

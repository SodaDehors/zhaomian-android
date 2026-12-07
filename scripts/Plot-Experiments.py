"""Plot validated paired reports using the existing local matplotlib package."""
import argparse
import hashlib
import json
from pathlib import Path

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path)
    parser.add_argument("output", type=Path, help="image filename, for example comparison.png")
    args = parser.parse_args()
    report = json.loads(args.report.read_text(encoding="utf-8"))
    if report.get("kind") != "paired-fixed-window":
        parser.error("only validated paired-fixed-window reports may be plotted")
    runs = report["runs"]
    pairs = sorted({r["pair"] for r in runs})
    colors = {"LOCAL": "#8062D6", "REMOTE": "#299F95"}
    plt.rcParams.update({"font.family": "DejaVu Sans", "font.size": 10,
                         "axes.spines.top": False, "axes.spines.right": False})
    fig, axes = plt.subplots(1, 3, figsize=(13.8, 4.8))
    metrics = [("Mean callback-to-UI", "ms", lambda r: r["callback_to_ui"]["mean_ms"]),
               ("P95 callback-to-UI", "ms", lambda r: r["callback_to_ui"]["p95_ms"]),
               ("UI state submissions", "frames / second", lambda r: r["published_fps"])]
    for axis, (title, unit, metric) in zip(axes, metrics):
        for mode, offset in (("LOCAL", -.18), ("REMOTE", .18)):
            selected = [next(r for r in runs if r["pair"] == pair and r["mode"] == mode) for pair in pairs]
            values = [metric(r) for r in selected]
            bars = axis.bar([i + offset for i in range(len(pairs))], values, .32,
                            color=colors[mode], label=mode, zorder=3)
            axis.bar_label(bars, labels=[f"{v:.1f}" if unit == "ms" else f"{v:.2f}" for v in values], padding=4, fontsize=9)
        axis.set_xticks(range(len(pairs)), [f"Pair {p}" for p in pairs])
        axis.set_title(title, loc="left", fontsize=12, fontweight="bold", pad=15)
        axis.set_ylabel(unit)
        axis.set_ylim(0, axis.get_ylim()[1] * 1.12)
        axis.grid(axis="y", color="#E9E6F1", zorder=0)
        axis.spines["left"].set_color("#D8D3E4")
        axis.spines["bottom"].set_color("#D8D3E4")
    axes[0].legend(frameon=False, ncol=2, loc="upper left")
    workload = report["metadata"]["common"]["workload"]
    protocol = report["metadata"]["protocol"]
    fig.suptitle(f"Zhaomian | {workload} workload | Android emulator", x=.055, ha="left", fontsize=16, fontweight="bold")
    counts = "; ".join(f"P{p}: L={next(r['displayed'] for r in runs if r['pair']==p and r['mode']=='LOCAL')}, "
                       f"R={next(r['displayed'] for r in runs if r['pair']==p and r['mode']=='REMOTE')}" for p in pairs)
    source_hash = hashlib.sha256(args.report.read_bytes()).hexdigest()[:12]
    fig.text(.055, .085, f"Warmup {protocol['warmup_s']}s + measure {protocol['measurement_s']}s per run. Valid frames: {counts}.", fontsize=9, color="#555166")
    fig.text(.055, .042, f"Descriptive only; host not isolated; animated input not frame-identical; state submission is not screen display. Source: {source_hash}", fontsize=8, color="#555166")
    fig.subplots_adjust(left=.055, right=.985, top=.8, bottom=.23, wspace=.32)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(args.output, dpi=180, facecolor="white")
    plt.close(fig)
    print(args.output)


if __name__ == "__main__":
    main()

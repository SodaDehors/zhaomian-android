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
    comparison = report.get("comparison", "process")
    levels = report.get("levels", ["LOCAL", "REMOTE"])
    names = {
        "process": {"LOCAL": "Local", "REMOTE": "Remote"},
        "threads": {1: "1 thread", 2: "2 threads"},
        "backpressure": {"KEEP_ONLY_LATEST": "Latest only", "BLOCK_PRODUCER_2": "Blocking (2)"},
    }
    if comparison not in names or set(levels) != set(names[comparison]):
        parser.error("unexpected comparison levels")
    for pair in pairs:
        observed = [r.get("level", r["mode"]) for r in runs if r["pair"] == pair]
        if len(observed) != 2 or set(observed) != set(levels):
            parser.error("incomplete or duplicate paired results")
    colors = ("#5E55B8", "#087F76")
    plt.rcParams.update({"font.family": "DejaVu Sans", "font.size": 10,
                         "axes.spines.top": False, "axes.spines.right": False})
    fig, axes = plt.subplots(1, 3, figsize=(13.8, 4.8))
    metrics = [("Mean callback-to-UI", "ms", lambda r: r["callback_to_ui"]["mean_ms"]),
               ("P95 callback-to-UI", "ms", lambda r: r["callback_to_ui"]["p95_ms"]),
               ("UI state submissions", "frames / second", lambda r: r["published_fps"])]
    for axis, (title, unit, metric) in zip(axes, metrics):
        for level, offset, color in zip(levels, (-.18, .18), colors):
            selected = [next(r for r in runs if r["pair"] == pair and r.get("level", r["mode"]) == level) for pair in pairs]
            values = [metric(r) for r in selected]
            bars = axis.bar([i + offset for i in range(len(pairs))], values, .32,
                            color=color, label=names[comparison][level], zorder=3)
            axis.bar_label(bars, labels=[f"{v:.1f}" if unit == "ms" else f"{v:.2f}" for v in values], padding=4, fontsize=9)
        axis.set_xticks(range(len(pairs)), [f"Pair {p}" for p in pairs])
        axis.set_title(title, loc="left", fontsize=12, fontweight="bold", pad=15)
        axis.set_ylabel(unit)
        axis.set_ylim(0, axis.get_ylim()[1] * 1.12)
        axis.grid(axis="y", color="#E9E6F1", zorder=0)
        axis.spines["left"].set_color("#D8D3E4")
        axis.spines["bottom"].set_color("#D8D3E4")
    handles, labels = axes[0].get_legend_handles_labels()
    fig.legend(handles, labels, frameon=False, ncol=2, loc="upper right", bbox_to_anchor=(.985, .98))
    workload = report["metadata"]["common"]["workload"]
    protocol = report["metadata"]["protocol"]
    device = "Android emulator" if report["metadata"]["device"]["kind"] == "emulator" else "Android device"
    fig.suptitle(f"Zhaomian | {comparison.title()} comparison", x=.055, ha="left", fontsize=16, fontweight="bold")
    counts = "; ".join(
        f"P{pair}: " + " / ".join(str(next(r["displayed"] for r in runs if r["pair"] == pair and r.get("level", r["mode"]) == level))
                                 for level in levels)
        for pair in pairs
    )
    source_hash = hashlib.sha256(args.report.read_bytes()).hexdigest()[:12]
    fig.text(.055, .12, f"{device}, {workload} workload. Warmup {protocol['warmup_s']}s + measure {protocol['measurement_s']}s per run.", fontsize=9, color="#555166")
    fig.text(.055, .075, f"Valid frames in legend order: {counts}.", fontsize=9, color="#555166")
    fig.text(.055, .035, f"UI timing ends at state submission. Descriptive paired results. Report SHA-256 prefix: {source_hash}", fontsize=8, color="#555166")
    fig.subplots_adjust(left=.055, right=.985, top=.8, bottom=.23, wspace=.32)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(args.output, dpi=180, facecolor="white")
    plt.close(fig)
    print(args.output)


if __name__ == "__main__":
    main()

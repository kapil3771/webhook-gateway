"""Render the two README figures from sustain.py's JSON. Requires matplotlib."""
import json
from pathlib import Path
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

from sustain import PLAN, verify

source = Path(sys.argv[1])
data = json.loads(source.read_text())
if [(r["targetRequestsPerSecond"], r["seconds"]) for r in data] != PLAN:
    raise ValueError("Expected the complete workload, including warm-up")
for row in data:
    if row["passed"] != verify(row) or not row["samples"]:
        raise ValueError("Invalid stage or missing resource samples")

rows = data[1:]
ink, blue, teal, orange = "#102943", "#2755c4", "#008373", "#c74b18"
plt.rcParams.update({"text.color": ink, "axes.labelcolor": ink, "xtick.color": ink,
                     "ytick.color": ink, "font.size": 10, "axes.spines.top": False,
                     "axes.spines.right": False, "axes.spines.left": False,
                     "axes.edgecolor": "#cdd8e6", "axes.titleweight": "bold"})


def figure(title, subtitle, labels):
    fig, axes = plt.subplots(1, 2, figsize=(12, 4.65))
    fig.subplots_adjust(left=.065, right=.975, top=.72, bottom=.19, wspace=.22)
    fig.text(.035, .89, title, size=18, weight="bold")
    fig.text(.035, .815, subtitle, color="#52657a")
    for ax, label in zip(axes, labels):
        ax.set_title(label, loc="left", pad=12)
        ax.set_axisbelow(True)
        ax.grid(axis="y", color="#e2eaf2")
        ax.tick_params(length=0, pad=7)
    return fig, axes


fig, (rate, latency) = figure(
    "Authenticated ingest and durable enqueue",
    "One destination per event   /   Worker paused   /   First target held for 180 s, subsequent targets for 30 s each",
    ("Offered vs. observed HTTP requests/s", "Response time by percentile (ms, log scale)"))
x = list(range(len(rows)))
targets = [r["targetRequestsPerSecond"] for r in rows]
actual = [r["requestsPerSecond"] for r in rows]
for ax in (rate, latency):
    ax.set_xticks(x, [f"{t:,}" for t in targets])
    ax.set_xlabel("Target requests/s", labelpad=9)
rate.bar(x, targets, width=.7, color="#d5e3f5", label="Target")
bars = rate.bar(x, actual, width=.42, color=blue, label="Observed")
rate.bar_label(bars, labels=[f"{r['requestsPerSecond']:.0f}\n{r['droppedIterations']:,} dropped"
                            for r in rows], padding=4, fontsize=8)
rate.set_ylim(0, max(targets + actual) * 1.32)
rate.legend(frameon=False, loc="upper left")
for pct, color in [(50, teal), (95, blue), (99, orange)]:
    latency.semilogy(x, [row[f"p{pct}Milliseconds"] for row in rows],
                     "o-", color=color, label=f"p{pct}", linewidth=2)
latency.yaxis.set_major_formatter("{x:g}")
latency.legend(frameon=False, ncol=3, loc="upper left")
latency.set_ylim(top=latency.get_ylim()[1] * 2)
fig.savefig(source.with_name("throughput.png"), dpi=150)

fig, axes = figure(
    "Container resource profile",
    "Linux cgroup v2   /   Samples about every 5 s   /   Rates above each panel in requests/s   /   Gaps separate stages",
    ("CPU usage (cores)", "Memory including page cache (MiB)"))
for ax, suffix in zip(axes, ["Cores", "MiB"]):
    offset = 0
    for index, row in enumerate(rows):
        end = offset + row["seconds"]
        if index % 2:
            ax.axvspan(offset, end, color="#f1f5fb")
        ax.text((offset + end) / 2, .94, str(row["targetRequestsPerSecond"]),
                transform=ax.get_xaxis_transform(), ha="center", va="top", fontsize=9)
        for name, color in [("gateway", blue), ("postgres", teal)]:
            ax.plot([offset + s["seconds"] for s in row["samples"]],
                    [s[name + suffix] for s in row["samples"]], ".-", color=color,
                    linewidth=1.8, label=name.capitalize() if index == 0 else None)
        offset = end
    ax.set_xlabel("Workload time (s)", labelpad=9)
    ax.set_xlim(0, offset)
    ax.set_ylim(0, ax.get_ylim()[1] * 1.23)
    ax.set_xticks(range(0, offset + 1, 60))
axes[0].legend(frameon=False, ncol=2, loc="upper center", bbox_to_anchor=(1.1, -.25))
fig.subplots_adjust(bottom=.24)
fig.savefig(source.with_name("resources.png"), dpi=150)

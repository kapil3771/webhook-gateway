"""Render the connection pool comparison from focused benchmark JSON files."""
import json
from pathlib import Path
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

from sustain import verify


def main():
    files = [Path(argument) for argument in sys.argv[1:]]
    fig, axes = plt.subplots(1, 2, figsize=(10, 4), layout="constrained")
    fig.suptitle("Latency and database connection pressure")
    for index, source in enumerate(files):
        rows = json.loads(source.read_text())[1:]
        if [r["targetRequestsPerSecond"] for r in rows] != [250, 2000]:
            raise ValueError("Expected both focused stages")
        offset = (index - 0.5) * 0.34
        for row in rows:
            if row["passed"] != verify(row):
                raise ValueError("Recorded thresholds do not match")
        label = source.stem.removeprefix("profile-") + " connections"
        for ax, values in zip(axes, (
            [r["p95Milliseconds"] for r in rows],
            [max(s["hikaricp_connections_pending"] for s in r["samples"]) for r in rows],
        )):
            bars = ax.bar([offset, 1 + offset], values, width=0.32, label=label,
                          color=["#2755c4", "#008373"][index])
            ax.bar_label(bars, fmt="%.1f", padding=3)
            ax.set_xticks([0, 1], ["250", "2,000"])
            ax.set_xlabel("Target requests/s")
            ax.grid(axis="y", alpha=0.2)
            ax.set_axisbelow(True)
            ax.margins(y=0.22)
    axes[0].set_title("HTTP p95 latency (ms)")
    axes[1].set_title("Peak sampled pool waiters")
    axes[0].legend(frameon=False)
    fig.savefig(files[0].with_name("latency-investigation.png"), dpi=150)


if __name__ == "__main__":
    main()

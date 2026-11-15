"""Plot measured milestones and delivery counts from the process-kill run."""
import json
from pathlib import Path
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def main():
    path = Path(sys.argv[1])
    data = json.loads(path.read_text())
    outcomes = [row["outcome"] for row in data["attempts"]]
    if outcomes != ["unknown", "succeeded"] or data["requests"] != data["completed"] + data["duplicates"]:
        raise ValueError("Unexpected recovery outcomes or request counts")
    fig, (timing, counts) = plt.subplots(1, 2, figsize=(9.4, 3.6),
                                        gridspec_kw={"width_ratios": [1.35, 1]},
                                        layout="constrained")
    fig.suptitle("Worker process kill and queue recovery", weight="bold")
    times = [row["since_kill_ms"] / 1000 for row in data["attempts"]]
    timing.barh(["Lease marked unknown", "Retry committed", "Queue drained"],
                [*times, data["drain_ms"] / 1000], color=["#c17b24", "#2755c4", "#008373"])
    timing.invert_yaxis()
    timing.bar_label(timing.containers[0], fmt="%.2f s", padding=4)
    timing.set(xlabel="Seconds since kill was issued", xlim=(0, max(*times, data["drain_ms"] / 1000) * 1.25))
    values = [data[k] for k in ("queued", "completed", "lost", "duplicates")]
    bars = counts.bar(["Queued", "Completed", "Lost", "Duplicates"], values,
                      color=["#2755c4", "#008373", "#9aa6b4", "#c17b24"])
    counts.bar_label(bars, padding=3)
    counts.set(ylabel="Count", ylim=(0, max(values) * 1.2))
    for ax in (timing, counts):
        ax.set_axisbelow(True)
        ax.grid(axis="x" if ax is timing else "y", alpha=0.2)
    fig.savefig(path.with_name("process-kill.png"), dpi=150)


if __name__ == "__main__":
    main()

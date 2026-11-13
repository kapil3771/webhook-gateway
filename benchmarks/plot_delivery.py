"""Plot measured queue drain, delivery latency, and lease recovery."""
import json
from math import ceil
from pathlib import Path
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt


def p95(values):
    return sorted(values)[ceil(0.95 * len(values)) - 1]


def main():
    path = Path(sys.argv[1])
    data = json.loads(path.read_text())
    fig, (queue, latency, recovery) = plt.subplots(1, 3, figsize=(12, 4.2), layout="constrained")
    fig.suptitle("Signed HTTPS delivery and worker recovery")
    for row, color in zip(data["drains"], ("#2755c4", "#008373")):
        label = f'{row["workers"]} worker(s)'
        points = row["progress"]
        queue.step([p["elapsed_ms"] / 1000 for p in points],
                   [p["remaining"] for p in points], where="post", label=label, color=color)
        values = sorted(d["finish_ms"] / 1000 for d in row["deliveries"])
        latency.step(values, [(i + 1) / len(values) * 100 for i in range(len(values))],
                     where="post", label=f"{label}, p95 {p95(values):.1f} s", color=color)
    queue.set(xlabel="Seconds since workers started", ylabel="Unfinished jobs", title="Queue drain")
    latency.set(xlabel="Seconds since enqueue", ylabel="Deliveries completed (%)", title="Completion latency")
    attempts = data["recovery"]
    times = [row["since_failure_ms"] / 1000 for row in attempts]
    recovery.barh(["Lease recovered", "Retry committed"], times, color=["#c58426", "#008373"])
    for i, value in enumerate(times):
        recovery.text(value + 0.4, i, f"{value:.2f} s", va="center", fontsize=9)
    recovery.set(xlabel="Seconds after result failure", title="Abandoned lease", xlim=(0, max(times) * 1.22))
    for ax in (queue, latency, recovery):
        ax.grid(alpha=0.2)
        ax.set_axisbelow(True)
    queue.legend(frameon=False)
    latency.legend(frameon=False, loc="lower right")
    fig.savefig(path.with_name("concurrency-recovery.png"), dpi=150)


if __name__ == "__main__":
    main()

"""Run from repo root. Each invocation owns a disposable Compose project."""
import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import subprocess as sp
import time
from urllib.request import build_opener, ProxyHandler, Request
from uuid import uuid4

K6 = "grafana/k6:2.4.0"
PLAN = [(50, 10), (100, 180), (250, 30), (500, 30), (1000, 30), (2000, 30)]


def output(*args):
    return sp.check_output(args, text=True).strip()


def sql(project, query):
    return output(*project, "exec", "-T", "postgres", "psql", "-U", "gateway",
                  "-At", "-v", "ON_ERROR_STOP=1", "-c", query)


def sample(ids):
    values = {}
    for service, container in ids.items():
        cpu, memory = output("docker", "exec", container, "sh", "-c",
                             "cd /sys/fs/cgroup && awk '/^usage_usec /{print $2}' cpu.stat; cat memory.current").split()
        values[service] = (time.monotonic(), int(cpu), int(memory))
    return values


def profile(container):
    metrics = output("docker", "exec", container, "wget", "-qO-",
                     "http://127.0.0.1:9091/actuator/prometheus")
    wanted = ("hikaricp_connections_active", "hikaricp_connections_pending",
              "hikaricp_connections_acquire_seconds_max",
              "hikaricp_connections_timeout_total", "jvm_gc_pause_seconds_max")
    result = {}
    for line in metrics.splitlines():
        metric = line.split("{", 1)[0]
        if metric in wanted:
            result[metric] = max(result.get(metric, 0), float(line.split()[-1]))
    return result


def verify(row):
    if not (row["accepted"] == row["events"] == row["pending"]):
        raise RuntimeError("Acceptance, stored event and pending job counts differ")
    return (row["exit"] == 0 and row["requests"] == row["accepted"] > 0
            and row["droppedIterations"] == row["failedRequestRate"] == 0
            and row["p95Milliseconds"] < 250)


def run(project, name, port, ids, rate, duration):
    def post(path, payload):
        login = "operator:" + os.environ["LAB_OPERATOR_PASSWORD"]
        headers = {"Authorization": "Basic " + base64.b64encode(login.encode()).decode(),
                   "Content-Type": "application/json"}
        req = Request(f"http://127.0.0.1:{port}/v1/operator/tenants" + path,
                      json.dumps(payload).encode(), headers)
        with build_opener(ProxyHandler({})).open(req, timeout=10) as response:
            return json.load(response)

    tenant = post("", {"name": f"load-{rate}"})["id"]
    key = post(f"/{tenant}/keys", {})["key"]
    # The worker is off. No network calls to this inert test destination.
    sql(project, f"""INSERT INTO endpoints (id,tenant_id,url,signing_key_ref)
        VALUES (gen_random_uuid(),'{tenant}','https://load.invalid/hook','GATEWAY_SIGNING_KEY')""")
    # Budget one VU for each 250 ms of in-flight work at the target rate.
    preallocated_vus = max(256, (rate + 3) // 4)
    args = ["docker", "run", "--rm", "--network", name + "_default",
            "-v", f"{Path('benchmarks/ingest.js').resolve()}:/ingest.js:ro",
            "-e", "GATEWAY_API_KEY", "-e", "BASE_URL=http://gateway:8080",
            "-e", f"RATE={rate}", "-e", f"PREALLOCATED_VUS={preallocated_vus}",
            "-e", f"DURATION={duration}s", "-e", "RUN_ID=load",
            K6, "run", "--quiet", "--no-usage-report", "/ingest.js"]
    previous = sample(ids)
    start = time.monotonic()
    samples = []
    with sp.Popen(args, stdout=sp.PIPE, text=True, env=dict(os.environ, GATEWAY_API_KEY=key)) as proc:
        while True:
            try:
                summary, _ = proc.communicate(timeout=5)
                break
            except sp.TimeoutExpired:
                current = sample(ids)
                point = {"seconds": round(time.monotonic() - start, 2)}
                for service, (now, cpu, memory) in current.items():
                    then, old_cpu, _ = previous[service]
                    point[service + "Cores"] = round((cpu - old_cpu) / 1e6 / (now - then), 3)
                    point[service + "MiB"] = round(memory / 2**20, 1)
                previous = current
                point.update(profile(ids["gateway"]))
                samples.append(point)
    if proc.returncode not in (0, 99):
        raise RuntimeError(f"k6 failed with exit {proc.returncode}")
    row = json.loads(summary)
    where = f"WHERE tenant_id='{tenant}'"
    row.update(seconds=duration, exit=proc.returncode, samples=samples,
               events=int(sql(project, f"SELECT count(*) FROM events {where}")),
               pending=int(sql(project, f"SELECT count(*) FROM deliveries {where} AND state='pending'")))
    row["passed"] = verify(row)
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--confirm", action="store_true",
                        help="repeat only the warm-up and sustained stage in a new project")
    mode.add_argument("--profile", type=int, choices=(10, 20),
                        help="measure 250 and 2000 requests/s with this JDBC pool size")
    options = parser.parse_args()
    confirm = options.confirm
    os.environ["BENCHMARK_DB_POOL"] = str(options.profile or 20)
    result = Path("target/confirmation.json" if confirm else "target/sustained.json")
    plan = PLAN[:2] if confirm else PLAN
    if options.profile:
        plan = [PLAN[0], PLAN[2], PLAN[-1]]
        result = Path(f"target/profile-{options.profile}.json")
    name = "load-" + uuid4().hex[:12]
    project = ["docker", "compose", "-p", name, "-f", "compose.lab.yaml", "-f", "benchmarks/compose.yaml"]
    for variable in ("LAB_DB_PASSWORD", "LAB_OPERATOR_PASSWORD", "LAB_GRAFANA_PASSWORD", "GATEWAY_SIGNING_KEY"):
        os.environ[variable] = secrets.token_hex(32)
    result.parent.mkdir(exist_ok=True)
    sp.run(["docker", "pull", K6], check=True)
    rows = []
    try:
        sp.run([*project, "up", "--build", "--wait", "gateway"], check=True)
        port = output(*project, "port", "gateway", "8080").split(":")[-1]
        ids = {s: output(*project, "ps", "-q", s) for s in ("gateway", "postgres")}
        for rate, seconds in plan:
            print(f"Starting {rate}/s for {seconds}s", flush=True)
            row = run(project, name, port, ids, rate, seconds)
            rows.append(row)
            result.write_text(json.dumps(rows, indent=2) + "\n")
            print(row["accepted"], row["passed"], flush=True)
    finally:
        sp.run([*project, "down", "-v"], check=True)


if __name__ == "__main__":
    main()

"""Recover a gateway and its queued jobs in a fresh, isolated Compose project."""
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile
import time

from database import ROOT, backup, restore
from test_database import FIXTURE, query, snapshot


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def expected_payloads(database):
    rows = query(database, """
        SELECT d.id, encode(e.payload, 'hex') FROM deliveries d
        JOIN events e ON e.id = d.event_id WHERE d.state = 'pending' ORDER BY d.id
        """).decode().splitlines()
    return {delivery: hashlib.sha256(bytes.fromhex(payload)).hexdigest()
            for delivery, payload in (row.split("|", 1) for row in rows)}


def prepare_tls(directory):
    run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
        "-subj", "/CN=recovery.invalid", "-addext", "subjectAltName=DNS:recovery.invalid",
        "-keyout", directory / "receiver.key", "-out", directory / "receiver.crt",
        capture_output=True)
    run("docker", "run", "--rm", "--network", "none", "-v", f"{directory}:/fixture",
        "--entrypoint", "keytool", "eclipse-temurin:21-jre-alpine", "-importcert", "-noprompt",
        "-alias", "recovery", "-file", "/fixture/receiver.crt", "-keystore", "/fixture/receiver.p12",
        "-storetype", "PKCS12", "-storepass", "changeit")


def drill(directory):
    lab = str(ROOT / "lab")
    source = (lab, "-f", "benchmarks/compose.yaml")
    recovered = (lab, "-f", "ops/compose.recovery.yaml")
    name = "recovery-" + secrets.token_hex(5)
    os.environ["RECOVERY_FIXTURE_DIR"] = str(directory)
    os.environ["LAB_DESTINATIONS"] = "https://recovery.invalid/hook"
    for key in ("LAB_DB_PASSWORD", "LAB_OPERATOR_PASSWORD", "LAB_GRAFANA_PASSWORD"):
        os.environ[key] = secrets.token_hex(32)
    os.environ["GATEWAY_SIGNING_KEY"] = base64.b64encode(secrets.token_bytes(32)).decode()

    archive = directory / "gateway.dump"
    os.environ["COMPOSE_PROJECT_NAME"] = name + "-source"
    try:
        run(*source, "up", "--build", "--wait", "gateway")
        query("gateway", FIXTURE.replace("10000", "9").replace("backup.invalid", "recovery.invalid"))
        expected = expected_payloads("gateway")
        before = snapshot("gateway")
        assert len(expected) == 8
        backup(archive)
    finally:
        run(*source, "down", "-v")

    os.environ["COMPOSE_PROJECT_NAME"] = name + "-fresh"
    try:
        # Prepare images before the outage clock. The measured run still creates fresh containers and data.
        run(*recovered, "build", "gateway")
        run(*recovered, "pull", "postgres", "receiver")
        start = time.monotonic()

        checkpoints = {}

        def checkpoint(label):
            checkpoints[label] = round((time.monotonic() - start) * 1000, 2)

        run(*recovered, "up", "--wait", "--wait-timeout", "45", "postgres", "receiver")
        checkpoint("postgres_and_receiver_ready_ms")
        restore(archive, "restore_drill")
        checkpoint("archive_restored_ms")
        assert snapshot("restore_drill") == before
        checkpoint("snapshot_verified_ms")

        run(*recovered, "up", "--no-build", "--wait", "--wait-timeout", "45", "gateway")
        checkpoint("gateway_healthy_ms")
        deadline = time.monotonic() + 40
        while int(query("restore_drill", "SELECT count(*) FROM deliveries WHERE state='succeeded'")) != 9:
            if time.monotonic() >= deadline:
                raise RuntimeError("Restored queue did not drain")
            time.sleep(0.2)
        checkpoint("queue_drained_ms")

        logs = run(*recovered, "logs", "--no-log-prefix", "receiver",
                   capture_output=True, text=True).stdout
        requests = [json.loads(line) for line in logs.splitlines() if line.startswith("{")]
        observed = {r["id"]: r["body_sha256"] for r in requests if r["valid"]}
        assert observed == expected
        assert len(requests) == len(expected)
        assert int(query("restore_drill", "SELECT count(*) FROM events")) == 9
        assert int(query("restore_drill", "SELECT count(*) FROM delivery_attempts")) == 9
        checkpoint("recovery_verified_ms")
        return dict(checkpoints, events=9, succeeded=9, delivered_pending=len(observed),
                    previously_succeeded=1, lost=len(expected.keys() - observed.keys()),
                    duplicates=len(requests) - len({r["id"] for r in requests}),
                    verified_signatures=len(requests), archive_bytes=archive.stat().st_size)
    finally:
        run(*recovered, "down", "-v")


def main():
    os.chdir(ROOT)
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        prepare_tls(directory)
        result = drill(directory)
    Path("target").mkdir(exist_ok=True)
    report = json.dumps(result, indent=2) + "\n"
    Path("target/disaster-recovery.json").write_text(report)
    print(report)


if __name__ == "__main__":
    main()

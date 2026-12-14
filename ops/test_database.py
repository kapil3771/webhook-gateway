"""Exercise backup and restore in a disposable Compose project."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time

from database import ROOT, postgres

FIXTURE = """
INSERT INTO endpoints(id, tenant_id, url, signing_key_ref)
VALUES ('00000000-0000-0000-0000-000000000002',
        '00000000-0000-0000-0000-000000000001', 'https://backup.invalid/hook', 'GATEWAY_SIGNING_KEY');
INSERT INTO events(id, tenant_id, payload, idempotency_key)
SELECT gen_random_uuid(), tenant.id,
       convert_to(json_build_object('order', n, 'details', repeat(md5(n::text), 12))::text, 'UTF8'),
       'order-' || n
FROM tenants tenant CROSS JOIN generate_series(1, 10000) AS n;
INSERT INTO deliveries(id, tenant_id, event_id, endpoint_id, state, next_attempt_at, attempt_count)
SELECT gen_random_uuid(), tenant_id, id, '00000000-0000-0000-0000-000000000002',
       CASE WHEN idempotency_key = 'order-1' THEN 'succeeded' ELSE 'pending' END,
       CASE WHEN idempotency_key = 'order-1' THEN NULL ELSE now() END,
       CASE WHEN idempotency_key = 'order-1' THEN 1 ELSE 0 END
FROM events;
INSERT INTO delivery_attempts (tenant_id, delivery_id, attempt_no, finished_at, outcome, http_status)
SELECT tenant_id, id, 1, now(), 'succeeded', 204 FROM deliveries WHERE state = 'succeeded';
"""


def query(database, sql):
    return postgres("psql", "-X", "-At", "-v", "ON_ERROR_STOP=1", "-U", "gateway",
                    "-d", database, "-c", sql, capture_output=True).stdout


def snapshot(database):
    orders = {"events": "id", "deliveries": "id", "delivery_attempts": "delivery_id, attempt_no",
              "flyway_schema_history": "installed_rank"}
    return {table: hashlib.sha256(query(database, f"SELECT row_to_json(t) FROM "
                                      f"(SELECT * FROM {table} ORDER BY {order}) t")).hexdigest()
            for table, order in orders.items()}


def command(*args, success=True):
    start = time.perf_counter()
    p = subprocess.run([sys.executable, ROOT / "ops/database.py", *args], capture_output=True)
    if (p.returncode == 0) != success:
        raise RuntimeError(p.stderr.decode())
    return round((time.perf_counter() - start) * 1000, 2)


def main():
    os.chdir(ROOT)
    os.environ["COMPOSE_PROJECT_NAME"] = "backup-test-" + secrets.token_hex(5)
    for name in ("LAB_DB_PASSWORD", "LAB_OPERATOR_PASSWORD", "LAB_GRAFANA_PASSWORD", "GATEWAY_SIGNING_KEY"):
        os.environ[name] = secrets.token_hex(32)
    compose = [str(ROOT / "lab"), "-f", "benchmarks/compose.yaml"]
    try:
        subprocess.run([*compose, "up", "--build", "--wait", "gateway"], check=True)
        subprocess.run([*compose, "stop", "gateway"], check=True)
        query("gateway", FIXTURE)
        expected = snapshot("gateway")
        with tempfile.TemporaryDirectory() as folder:
            archive = Path(folder) / "gateway.dump"
            backup_ms = command("backup", archive)
            original = hashlib.sha256(archive.read_bytes()).digest()
            command("backup", archive, success=False)
            assert hashlib.sha256(archive.read_bytes()).digest() == original
            command("restore", archive, "gateway", success=False)
            restore_ms = command("restore", archive, "restore_verified")
            actual = snapshot("restore_verified")
            assert actual == expected
            command("restore", archive, "restore_verified", success=False)
            assert snapshot("restore_verified") == expected
            corrupt = Path(folder) / "corrupt.dump"
            corrupt.write_bytes(archive.read_bytes()[: archive.stat().st_size // 2])
            command("restore", corrupt, "restore_corrupt", success=False)
            assert query("postgres", "SELECT count(*) FROM pg_database WHERE datname='restore_corrupt'").strip() == b"0"
            assert snapshot("gateway") == expected
            result = dict(backup_ms=backup_ms, restore_ms=restore_ms, archive_bytes=archive.stat().st_size,
                          events=int(query("restore_verified", "SELECT count(*) FROM events")),
                          deliveries=int(query("restore_verified", "SELECT count(*) FROM deliveries")),
                          pending=int(query("restore_verified", "SELECT count(*) FROM deliveries WHERE state='pending'")),
                          attempts=int(query("restore_verified", "SELECT count(*) FROM delivery_attempts")),
                          verified_tables=list(actual), postgres=query("gateway", "SHOW server_version").decode().strip())
            assert (result["events"], result["deliveries"], result["pending"], result["attempts"]) == (
                10000, 10000, 9999, 1)
            Path("target").mkdir(exist_ok=True)
            Path("target/backup-restore.json").write_text(json.dumps(result, indent=2) + "\n")
            print(json.dumps(result, indent=2))
    finally:
        subprocess.run([*compose, "down", "-v"], check=True)


if __name__ == "__main__":
    main()

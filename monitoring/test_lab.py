"""Run after ./lab. Uses only loopback and deliberately sends invalid JSON."""
import base64
import json
from pathlib import Path
import time
import unittest
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import build_opener, ProxyHandler, Request

env = dict(line.split("=", 1) for line in
           (Path(__file__).resolve().parents[1] / ".env.lab").read_text().splitlines())
local = build_opener(ProxyHandler({}))


def request(port, path, account=None, body=None):
    req = Request(f"http://127.0.0.1:{port}{path}", data=body)
    if account:
        token = base64.b64encode(account.encode()).decode()
        req.add_header("Authorization", "Basic " + token)
    if body:
        req.add_header("Content-Type", "application/json")
    return local.open(req, timeout=5)


class MonitoringTest(unittest.TestCase):
    def check_error(self, status, path, account=None, body=None):
        with self.assertRaises(HTTPError) as error:
            request(18080, path, account, body).close()
        with error.exception as response:
            self.assertEqual(response.code, status)

    def test_private_metrics(self):
        self.check_error(401, "/actuator/prometheus")
        self.check_error(401, "/v1/events")
        self.check_error(404, "/actuator/prometheus", "operator:" + env["LAB_OPERATOR_PASSWORD"])

    def test_dashboard_queries(self):
        self.check_error(400, "/v1/events", "operator:" + env["LAB_OPERATOR_PASSWORD"], b"{")
        admin = "admin:" + env["LAB_GRAFANA_PASSWORD"]
        with request(13000, "/api/dashboards/uid/gateway", admin) as response:
            panels = json.load(response)["dashboard"]["panels"]
        self.assertEqual(len(panels), 6)
        for panel in panels:
            query = panel["targets"][0]["expr"]
            path = "/api/datasources/proxy/uid/prometheus/api/v1/query?" + urlencode({"query": query})
            deadline = time.monotonic() + 45
            while True:
                with request(13000, path, admin) as response:
                    rows = json.load(response)["data"]["result"]
                ready = rows and (not query.startswith("up{") or rows[0]["value"][1] == "1")
                if ready or time.monotonic() >= deadline:
                    break
                time.sleep(2)
            self.assertTrue(rows, query)
            if query.startswith("up{"):
                self.assertEqual(rows[0]["value"][1], "1")
            elif query == "gateway_deliveries":
                self.assertEqual({row["metric"]["state"] for row in rows},
                                 {"pending", "failed", "delivering", "dead"})



if __name__ == "__main__":
    unittest.main()

import unittest
from unittest.mock import patch

from sustain import profile, verify


class ResultTest(unittest.TestCase):
    def setUp(self):
        self.row = dict(accepted=100, events=100, pending=100, requests=100,
                        exit=0, droppedIterations=0, failedRequestRate=0, p95Milliseconds=10)

    @patch("sustain.output", return_value=(
        '# HELP unrelated Example\n'
        'hikaricp_connections_pending{pool="main"} 7\n'
        'jvm_gc_pause_seconds_max{cause="young"} 0.008\n'
        'jvm_gc_pause_seconds_max{cause="mixed"} 0.014\n'
        'http_server_requests_seconds_count{uri="/v1/events"} 100\n'
    ))
    def test_profile_tracks_only_pool_and_gc_metrics(self, scrape):
        self.assertEqual(profile("test"), {
            "hikaricp_connections_pending": 7,
            "jvm_gc_pause_seconds_max": 0.014,
        })

    def test_complete_stage(self):
        self.assertTrue(verify(self.row))

    def test_lost_event_or_job_stops_run(self):
        for field in ("events", "pending"):
            with self.subTest(field=field), self.assertRaises(RuntimeError):
                verify(dict(self.row, **{field: 99}))

    def test_overload_and_invalid_responses_are_not_passes(self):
        for field, value in (("exit", 99), ("droppedIterations", 1),
                             ("requests", 101), ("failedRequestRate", 0.01),
                             ("p95Milliseconds", 250)):
            with self.subTest(field=field):
                self.assertFalse(verify(dict(self.row, **{field: value})))


if __name__ == "__main__":
    unittest.main()

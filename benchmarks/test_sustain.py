import unittest

from sustain import verify


class ResultTest(unittest.TestCase):
    def setUp(self):
        self.row = dict(accepted=100, events=100, pending=100, requests=100,
                        exit=0, droppedIterations=0, failedRequestRate=0, p95Milliseconds=10)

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

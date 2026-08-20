import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import queue
import subprocess
import sys
import threading
import unittest
from uuid import UUID

from websockets.sync.server import serve

from webhook_forward import decode_event, local_target, stream_url


KEY = "wg_" + "A" * 43
EVENT = "f1d63593-44ec-4cb9-b93f-af2645ba82e0"
PAYLOAD = b' { "total" : 123 } '


class ForwardCommandTest(unittest.TestCase):
    def test_requires_secure_remote_stream_and_loopback_forwarding(self):
        self.assertEqual(stream_url("ws://localhost:8080/v1/stream"), "ws://127.0.0.1:8080/v1/stream")
        self.assertEqual(local_target("http://[::1]:8081/hook?debug=1"), ("::1", 8081, "/hook?debug=1"))
        for url in ("http://example.com/hook", "http://localhost.example/hook",
                    "http://user@localhost/hook", "http://localhost/hook#fragment"):
            with self.subTest(url=url), self.assertRaises(ValueError):
                local_target(url)
        for url in ("ws://example.com/v1/stream", "wss://example.com/v1/stream?key=secret"):
            with self.subTest(url=url), self.assertRaises(ValueError):
                stream_url(url)

    def test_frame_preserves_original_bytes(self):
        self.assertIsNone(decode_event('{"type":"ready"}'))
        self.assertEqual(
            decode_event(json.dumps({"eventId": EVENT, "payloadBase64": base64.b64encode(PAYLOAD).decode()})),
            (str(UUID(EVENT)), PAYLOAD),
        )
        with self.assertRaises(ValueError):
            decode_event(json.dumps({"eventId": EVENT, "payloadBase64": "invalid!"}))

    def test_reconnects_after_forwarding_and_stops_on_auth_failure(self):
        forwarded = queue.Queue()
        handshakes = queue.Queue()

        class LocalReceiver(BaseHTTPRequestHandler):
            def do_POST(self):
                forwarded.put((self.path, self.headers["Webhook-Event-Id"],
                               self.rfile.read(int(self.headers["Content-Length"]))))
                self.send_response(307)
                self.send_header("Location", "/must-not-follow")
                self.end_headers()

            def log_message(self, *_):
                pass

        def authenticate(connection, request):
            handshakes.put(request.headers.get("Authorization"))
            if handshakes.qsize() > 1:
                return connection.respond(401, "Key revoked")
            return None

        def emit(connection):
            connection.send('{"type":"ready"}')
            connection.send(json.dumps({
                "eventId": EVENT, "payloadBase64": base64.b64encode(PAYLOAD).decode(),
            }))

        with ThreadingHTTPServer(("127.0.0.1", 0), LocalReceiver) as local, serve(
            emit, "127.0.0.1", 0, process_request=authenticate
        ) as gateway:
            local_thread = threading.Thread(target=local.serve_forever, daemon=True)
            stream_thread = threading.Thread(target=gateway.serve_forever, daemon=True)
            local_thread.start()
            stream_thread.start()
            try:
                result = subprocess.run([
                    sys.executable, str(Path(__file__).with_name("webhook_forward.py")),
                    "--gateway", f"ws://localhost:{gateway.socket.getsockname()[1]}/v1/stream",
                    "--forward-to", f"http://localhost:{local.server_port}/hook?mode=dev",
                ], env={**os.environ, "GATEWAY_API_KEY": KEY}, capture_output=True, text=True, timeout=12)
            finally:
                local.shutdown()
                gateway.shutdown()
                local_thread.join(timeout=3)
                stream_thread.join(timeout=3)

        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertEqual(forwarded.get_nowait(), ("/hook?mode=dev", EVENT, PAYLOAD))
        self.assertTrue(forwarded.empty())
        self.assertEqual(list(handshakes.queue), [f"Bearer {KEY}", f"Bearer {KEY}"])
        self.assertIn("HTTP 307", result.stderr)
        self.assertIn("Live events may have been missed", result.stderr)
        self.assertIn("HTTP 401", result.stderr)
        self.assertNotIn(KEY, result.stderr)


if __name__ == "__main__":
    unittest.main()

"""Private TLS receiver for the disaster recovery drill."""
import base64
import hashlib
import hmac
from http.server import BaseHTTPRequestHandler, HTTPServer
import json
import os
import ssl


def signature(key, delivery_id, timestamp, body):
    message = f"{delivery_id}.{timestamp}.".encode("ascii") + body
    return "v1," + base64.b64encode(hmac.digest(key, message, "sha256")).decode("ascii")


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        delivery_id = self.headers.get("Webhook-Id", "")
        timestamp = self.headers.get("Webhook-Timestamp", "")
        expected = signature(self.server.signing_key, delivery_id, timestamp, body)
        valid = bool(delivery_id and timestamp and self.path == "/hook"
                     and hmac.compare_digest(expected, self.headers.get("Webhook-Signature", "")))
        print(json.dumps({"id": delivery_id, "body_sha256": hashlib.sha256(body).hexdigest(),
                          "valid": valid}), flush=True)
        self.send_response(204 if valid else 401)
        self.send_header("Connection", "close")
        self.send_header("Content-Length", "0")
        self.end_headers()


def main():
    with HTTPServer(("0.0.0.0", 443), Receiver) as server:
        server.signing_key = base64.b64decode(os.environ["GATEWAY_SIGNING_KEY"], validate=True)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain("/tls/receiver.crt", "/tls/receiver.key")
        server.socket = tls.wrap_socket(server.socket, server_side=True)
        server.serve_forever()


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Forward live gateway events to a local development HTTP server."""

import argparse
import base64
import http.client
import ipaddress
import json
import os
import re
import sys
import time
from urllib.parse import urlsplit
from uuid import UUID

from websockets.exceptions import InvalidStatus, WebSocketException
from websockets.sync.client import connect

MAX_PAYLOAD = 256 * 1024
MAX_FRAME = 360 * 1024
MAX_RECONNECT_DELAY = 30


def loopback_address(host):
    if host == "localhost":
        return "127.0.0.1"
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        raise ValueError("Use localhost or a literal loopback address.") from None
    if not address.is_loopback:
        raise ValueError("Use localhost or a literal loopback address.")
    return str(address)


def local_target(url):
    parsed = urlsplit(url)
    if parsed.scheme != "http" or not parsed.hostname or parsed.username is not None or parsed.fragment:
        raise ValueError("The forwarding URL must be a loopback HTTP URL without credentials or a fragment.")
    target = parsed.path or "/"
    if parsed.query:
        target += "?" + parsed.query
    return loopback_address(parsed.hostname), parsed.port or 80, target


def stream_url(url):
    parsed = urlsplit(url)
    if parsed.scheme not in ("ws", "wss") or not parsed.hostname or parsed.username is not None or (
        parsed.path != "/v1/stream" or parsed.query or parsed.fragment
    ):
        raise ValueError("Use a WebSocket URL ending in /v1/stream without credentials, a query or a fragment.")
    port = parsed.port
    if parsed.scheme == "wss":
        return url
    host = loopback_address(parsed.hostname)
    authority = f"[{host}]" if ":" in host else host
    if port is not None:
        authority += f":{port}"
    return parsed._replace(netloc=authority).geturl()


def decode_event(message):
    event = json.loads(message)
    if event == {"type": "ready"}:
        return None
    if not isinstance(event, dict):
        raise ValueError("Expected an event object.")
    event_id = str(UUID(event["eventId"]))
    payload = base64.b64decode(event["payloadBase64"], validate=True)
    if not 0 < len(payload) <= MAX_PAYLOAD:
        raise ValueError("Invalid event size.")
    return event_id, payload


def forward(target, event_id, payload):
    host, port, path = target
    connection = http.client.HTTPConnection(host, port, timeout=3)
    try:
        connection.request("POST", path, body=payload, headers={
            "Content-Type": "application/json",
            "Webhook-Event-Id": event_id,
        })
        with connection.getresponse() as response:
            return response.status
    finally:
        connection.close()


def run(url, api_key, target):
    delay = 1
    while True:
        try:
            with connect(url, additional_headers={"Authorization": f"Bearer {api_key}"},
                         proxy=None, compression=None, open_timeout=5, close_timeout=2,
                         max_size=MAX_FRAME, max_queue=16) as stream:
                for message in stream:
                    try:
                        event = decode_event(message)
                    except (ValueError, KeyError, TypeError, AttributeError):
                        print("Skipped an invalid stream frame.", file=sys.stderr, flush=True)
                        continue
                    delay = 1
                    if event is None:
                        print("Connected. Waiting for live events.", file=sys.stderr, flush=True)
                        continue
                    event_id, payload = event
                    try:
                        status = forward(target, event_id, payload)
                        print(f"{event_id} → localhost HTTP {status}", file=sys.stderr, flush=True)
                    except (OSError, http.client.HTTPException):
                        print(f"{event_id} → localhost request failed.", file=sys.stderr, flush=True)
        except InvalidStatus as error:
            status = error.response.status_code
            if status != 429 and status < 500:
                print(f"Gateway refused the WebSocket connection (HTTP {status}).", file=sys.stderr, flush=True)
                return 1
        except (OSError, WebSocketException):
            pass

        print(f"Stream disconnected. Live events may have been missed. Reconnecting in {delay}s.",
              file=sys.stderr, flush=True)
        time.sleep(delay)
        delay = min(MAX_RECONNECT_DELAY, delay * 2)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gateway", required=True, help="wss://gateway.example/v1/stream")
    parser.add_argument("--forward-to", required=True, help="http://localhost:3000/webhooks")
    args = parser.parse_args()
    api_key = os.getenv("GATEWAY_API_KEY", "")
    if not re.fullmatch(r"wg_[A-Za-z0-9_-]{43}", api_key):
        parser.error("Set GATEWAY_API_KEY to a tenant API key.")
    try:
        url = stream_url(args.gateway)
        target = local_target(args.forward_to)
    except ValueError as error:
        parser.error(str(error))
    try:
        return run(url, api_key, target)
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())

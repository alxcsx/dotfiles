#!/usr/bin/env python3
"""Thin HTTP proxy in front of llama-server to sanitize tool JSON schemas.

llama.cpp's json-schema-to-grammar converter rejects regex shorthands like \\s
(emitted by omp's bash tool schema), failing sampler initialization. This
proxy rewrites unsupported regex shorthands in tool `pattern` fields before
forwarding requests to llama-server, and streams SSE responses unchanged.
"""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import http.client
import json
import re
import signal
import subprocess
import sys
import threading

HOP_BY_HOP = frozenset(
    {
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "te",
        "trailers",
        "transfer-encoding",
        "upgrade",
    }
)

REGEX_SHORTHANDS = (
    (re.compile(r"(?<!\\)\\s"), r"[ \\t\\n\\r]"),
    (re.compile(r"(?<!\\)\\S"), r"[^ \\t\\n\\r]"),
    (re.compile(r"(?<!\\)\\d"), r"[0-9]"),
    (re.compile(r"(?<!\\)\\D"), r"[^0-9]"),
    (re.compile(r"(?<!\\)\\w"), r"[A-Za-z0-9_]"),
    (re.compile(r"(?<!\\)\\W"), r"[^A-Za-z0-9_]"),
)


def sanitize_schema(node):
    """Recursively replace unsupported regex shorthands in schema `pattern` values."""
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "pattern" and isinstance(v, str):
                for pat, repl in REGEX_SHORTHANDS:
                    v = pat.sub(repl, v)
                node[k] = v
            else:
                sanitize_schema(v)
    elif isinstance(node, list):
        for item in node:
            sanitize_schema(item)


def maybe_sanitize_body(path: str, content_type: str, body: bytes) -> bytes:
    """Sanitize `tools` schemas in JSON chat-completion request bodies."""
    if not body or "application/json" not in content_type.lower():
        return body
    if not path.split("?", 1)[0].endswith("/chat/completions"):
        return body
    try:
        payload = json.loads(body)
    except (UnicodeDecodeError, json.JSONDecodeError):
        return body
    if not isinstance(payload, dict) or "tools" not in payload:
        return body
    sanitize_schema(payload["tools"])
    return json.dumps(payload, separators=(",", ":")).encode("utf-8")


class LlamaProxyHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    upstream_host = "127.0.0.1"
    upstream_port = 58001

    def log_message(self, format, *args):
        # llama-server already logs every request; keep journal output quiet.
        return

    def handle(self):
        try:
            super().handle()
        except (ConnectionResetError, BrokenPipeError):
            pass

    def _forward(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length > 0 else b""
        content_type = self.headers.get("Content-Type", "")
        if self.command == "POST":
            body = maybe_sanitize_body(self.path, content_type, body)

        headers = {
            k: v
            for k, v in self.headers.items()
            if k.lower() not in HOP_BY_HOP and k.lower() not in ("host", "content-length")
        }
        headers["Host"] = f"{self.upstream_host}:{self.upstream_port}"
        if body or length > 0:
            headers["Content-Length"] = str(len(body))
        headers["Connection"] = "close"

        conn = http.client.HTTPConnection(self.upstream_host, self.upstream_port, timeout=600)
        try:
            conn.request(self.command, self.path, body=body if body else None, headers=headers)
            resp = conn.getresponse()

            self.send_response(resp.status, resp.reason)
            for k, v in resp.getheaders():
                if k.lower() not in HOP_BY_HOP:
                    self.send_header(k, v)
            self.send_header("Connection", "close")
            self.end_headers()

            if self.command != "HEAD":
                while True:
                    chunk = resp.read1(8192)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        except OSError as exc:
            try:
                msg = json.dumps({"error": {"message": f"upstream error: {exc}"}}).encode("utf-8")
                self.send_response(502, "Bad Gateway")
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(msg)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(msg)
            except OSError:
                pass
        finally:
            conn.close()

    do_GET = _forward
    do_POST = _forward
    do_PUT = _forward
    do_DELETE = _forward
    do_OPTIONS = _forward
    do_HEAD = _forward


class ReusableThreadingHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def main() -> int:
    if "--" not in sys.argv:
        print("usage: llama-proxy.py [host port upstream_port] -- <llama-server cmd...>", file=sys.stderr)
        return 2
    sep = sys.argv.index("--")
    args = sys.argv[1:sep]
    cmd = sys.argv[sep + 1 :]
    listen_host = args[0] if len(args) > 0 else "127.0.0.1"
    listen_port = int(args[1]) if len(args) > 1 else 58000
    upstream_port = int(args[2]) if len(args) > 2 else 58001

    LlamaProxyHandler.upstream_port = upstream_port
    server = ReusableThreadingHTTPServer((listen_host, listen_port), LlamaProxyHandler)

    child = subprocess.Popen(cmd)
    shutting_down = threading.Event()

    def stop_child(signum=None, _frame=None):
        if shutting_down.is_set():
            return
        shutting_down.set()
        if child.poll() is None:
            child.send_signal(signum if signum in (signal.SIGINT, signal.SIGTERM) else signal.SIGTERM)
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, stop_child)
    signal.signal(signal.SIGINT, stop_child)

    def watch_child():
        child.wait()
        if not shutting_down.is_set():
            shutting_down.set()
            server.shutdown()

    threading.Thread(target=watch_child, daemon=True).start()

    try:
        server.serve_forever()
    finally:
        server.server_close()
        if child.poll() is None:
            child.terminate()
            try:
                child.wait(timeout=3)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()

    return child.returncode if child.returncode is not None else 0


if __name__ == "__main__":
    raise SystemExit(main())

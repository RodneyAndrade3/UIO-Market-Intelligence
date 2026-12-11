"""Disposable acceptance-only HTTP proxy for actual lost-response fault injection."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import socket
import time
import urllib.error
import urllib.request


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        callback = self.path == '/api/v1/notification-outcomes'
        target = os.environ['FORWARD_CALLBACK'] if callback else 'http://automation:8090' + self.path
        data = self.rfile.read(int(self.headers['Content-Length']))
        headers = {key: value for key, value in self.headers.items()
                   if key.lower() not in ('host', 'content-length', 'connection')}
        try:
            with urllib.request.urlopen(urllib.request.Request(target, data=data, headers=headers), timeout=10) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as error:
            status, body = error.code, error.read()
        except OSError:
            status, body = 503, b'{}'
        stage = 'callback' if callback else self.path.strip('/')
        drop = Path('/tmp/drop-' + stage)
        hold = Path('/tmp/hold-' + stage)
        if status == 200 and drop.exists():
            drop.unlink()
            Path('/tmp/dropped-' + stage).touch()
            self.connection.shutdown(socket.SHUT_RDWR)
            self.connection.close()
            return
        if status == 200 and hold.exists():
            Path('/tmp/held-' + stage).touch()
            deadline = time.monotonic() + 30
            while hold.exists() and time.monotonic() < deadline:
                time.sleep(.1)
        try:
            self.send_response(status)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        except OSError:
            pass


ThreadingHTTPServer(('0.0.0.0', 8091), Handler).serve_forever()

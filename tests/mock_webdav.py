#!/usr/bin/env python3
"""Local mock WebDAV server for WebDavClient desktop tests.
Accepts Basic alice/secret OR Bearer goodtoken; everything else 401.
In-memory files/dirs. Usage: mock_webdav.py <port>"""
import base64, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import unquote, urlparse

FILES = {}   # path -> bytes
DIRS = {""}  # paths without trailing slash
COUNTS = {"combined": 0, "basic": 0, "bearer": 0, "none": 0}

def auth_mode(headers):
    values = headers.get_all("Authorization") or []
    has_basic = any(v.startswith("Basic ") for v in values)
    has_bearer = any(v.startswith("Bearer ") for v in values)
    if has_basic and has_bearer:
        return "combined"
    if has_basic:
        return "basic"
    if has_bearer:
        return "bearer"
    return "none"

def basic_user(headers):
    for v in headers.get_all("Authorization") or []:
        if v.startswith("Basic "):
            try:
                return base64.b64decode(v[6:]).decode()
            except Exception:
                return ""
    return ""

def bearer_ok(headers):
    return any(v == "Bearer goodtoken"
               for v in headers.get_all("Authorization") or [])

def auth_ok(headers):
    """alice: combined/basic/bearer all accepted when credentials right.
    basiconly: combined rejected, basic accepted (fallback test).
    beareronly: combined+basic rejected, bearer accepted."""
    mode = auth_mode(headers)
    COUNTS[mode] += 1
    user = basic_user(headers)
    if mode == "combined":
        return user == "alice:secret" and bearer_ok(headers)
    if mode == "basic":
        return user in ("alice:secret", "basiconly:secret")
    if mode == "bearer":
        return bearer_ok(headers)
    return False

class H(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def _path(self):
        return unquote(urlparse(self.path).path).strip("/")
    def _send(self, code, body=b"", ctype="text/plain"):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)
    def _guard(self):
        if not auth_ok(self.headers):
            self._send(401, b"unauthorized")
            return False
        return True
    def do_GET(self):
        path = self._path()
        if path == "__stats__":
            body = ("combined=%d basic=%d bearer=%d none=%d"
                    % (COUNTS["combined"], COUNTS["basic"],
                       COUNTS["bearer"], COUNTS["none"])).encode()
            self._send(200, body)
            return
        if path == "__reset__":
            for k in COUNTS:
                COUNTS[k] = 0
            self._send(200, b"ok")
            return
        self._send(404, b"not found")
    def do_PROPFIND(self):
        if not self._guard():
            return
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        path = self._path()
        if path in DIRS:
            props = "<D:resourcetype><D:collection/></D:resourcetype>"
        elif path in FILES:
            props = ("<D:getcontentlength>%d</D:getcontentlength>"
                     "<D:getetag>\"etag-%d\"</D:getetag>"
                     "<D:resourcetype/>" % (len(FILES[path]), len(FILES[path])))
        else:
            self._send(404, b"not found")
            return
        body = ('<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">'
                "<D:response><D:href>/%s</D:href><D:propstat><D:prop>%s"
                "</D:prop></D:propstat></D:response></D:multistatus>"
                % (path, props)).encode()
        self._send(207, body, "application/xml")
    def do_MKCOL(self):
        if not self._guard():
            return
        path = self._path()
        if path in DIRS:
            self._send(405, b"exists")
            return
        parent = path.rsplit("/", 1)[0] if "/" in path else ""
        if parent not in DIRS:
            self._send(409, b"parent missing")
            return
        DIRS.add(path)
        self._send(201)
    def do_PUT(self):
        if not self._guard():
            return
        path = self._path()
        length = int(self.headers.get("Content-Length") or 0)
        FILES[path] = self.rfile.read(length) if length else b""
        self._send(201)
    def do_MOVE(self):
        if not self._guard():
            return
        src = self._path()
        dest = unquote(urlparse(self.headers.get("Destination", "")).path).strip("/")
        if src not in FILES:
            self._send(404, b"src missing")
            return
        FILES[dest] = FILES.pop(src)
        self._send(201)

if __name__ == "__main__":
    HTTPServer(("127.0.0.1", int(sys.argv[1])), H).serve_forever()

#!/usr/bin/env python3
"""Local mock WebDAV server for WebDavClient desktop tests.
Accepts Basic alice/secret OR Bearer goodtoken; everything else 401.
In-memory files/dirs. Usage: mock_webdav.py <port>

r13-fix8 fault injection (control paths, no auth, loopback only):
  __fail_next__?n=2&code=503  next n guarded requests answer code
  __drop_next__?n=1           next n guarded requests drop the socket
  __truncate_next_put__       next PUT stores only half the body
  __reset__                   counters + faults back to defaults
GET on a stored file (auth required) returns its bytes, honouring
Range with 206 (PikPak download Range verified 2026-12-24).
PUT with Content-Range mimics PikPak production (measured
2026-12-24): 501, nothing written; the client must never send one
(crange_puts counter asserts that). PROPFIND on any path ending "fakefile"
returns the PikPak-style malformed folder: href with trailing slash,
empty resourcetype, getcontentlength present. Normal dirs keep the
opposite malformation: href without trailing slash + <collection/>.
"""
import base64, re, sys
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, unquote, urlparse

FILES = {}   # path -> bytes
DIRS = {""}  # paths without trailing slash
COUNTS = {"combined": 0, "basic": 0, "bearer": 0, "none": 0,
          "crange_puts": 0}
FAULT = {"fail_next": 0, "fail_code": 503, "drop_next": 0,
         "truncate_next_put": False}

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

def auth_result(headers):
    """0 = ok, else HTTP code to reject with.
    alice: combined/basic/bearer all accepted when credentials right.
    basiconly: combined 401, basic accepted (fallback test).
    gw400: combined 400 (gateway rejecting duplicate Authorization
    headers, as observed on device), basic accepted."""
    mode = auth_mode(headers)
    COUNTS[mode] += 1
    user = basic_user(headers)
    if mode == "combined":
        if user.startswith("gw400:"):
            return 400
        return 0 if user == "alice:secret" and bearer_ok(headers) else 401
    if mode == "basic":
        return 0 if user in ("alice:secret", "basiconly:secret",
                              "gw400:secret", "tokpass:goodtoken") else 401
    if mode == "bearer":
        return 0 if bearer_ok(headers) else 401
    return 401

def auth_ok(headers):
    return auth_result(headers) == 0

class H(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def handle_error(self, request, client_address):
        pass  # dropped-connection fault injection is noisy by design
    def _path(self):
        return unquote(urlparse(self.path).path).strip("/")
    def _query(self):
        return parse_qs(urlparse(self.path).query)
    def _send(self, code, body=b"", ctype="text/plain", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or []):
            self.send_header(k, v)
        self.end_headers()
        if body:
            self.wfile.write(body)
    def _guard(self):
        code = auth_result(self.headers)
        if code != 0:
            self._send(code, b"unauthorized" if code == 401
                       else b"<html><body>400 Bad Request stgw</body></html>")
            return False
        return True
    def _fault(self):
        """True when a fault consumed this request. Call after the
        request body has been read so the client sees a clean reply
        (or a clean drop) instead of a mid-write reset."""
        if FAULT["drop_next"] > 0:
            FAULT["drop_next"] -= 1
            self.connection.close()
            return True
        if FAULT["fail_next"] > 0:
            FAULT["fail_next"] -= 1
            self._send(FAULT["fail_code"], b"injected failure")
            return True
        return False
    def _read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""
    def do_GET(self):
        path = self._path()
        q = self._query()
        if path == "__stats__":
            body = ("combined=%d basic=%d bearer=%d none=%d crange_puts=%d"
                    % (COUNTS["combined"], COUNTS["basic"],
                       COUNTS["bearer"], COUNTS["none"],
                       COUNTS["crange_puts"])).encode()
            self._send(200, body)
            return
        if path == "__reset__":
            for k in COUNTS:
                COUNTS[k] = 0
            FAULT.update({"fail_next": 0, "fail_code": 503, "drop_next": 0,
                          "truncate_next_put": False})
            self._send(200, b"ok")
            return
        if path == "__fail_next__":
            FAULT["fail_next"] = int(q.get("n", ["1"])[0])
            FAULT["fail_code"] = int(q.get("code", ["503"])[0])
            self._send(200, b"ok")
            return
        if path == "__drop_next__":
            FAULT["drop_next"] = int(q.get("n", ["1"])[0])
            self._send(200, b"ok")
            return
        if path == "__truncate_next_put__":
            FAULT["truncate_next_put"] = True
            self._send(200, b"ok")
            return
        # Stored-file download (content check / Range).
        if not self._guard():
            return
        if self._fault():
            return
        if path not in FILES:
            self._send(404, b"not found")
            return
        data = FILES[path]
        rng = self.headers.get("Range") or ""
        m = re.match(r"bytes=(\d+)-(\d*)$", rng.strip())
        if m:
            start = int(m.group(1))
            end = int(m.group(2)) if m.group(2) else len(data) - 1
            if start >= len(data):
                self._send(416, b"range not satisfiable",
                           extra=[("Content-Range", "bytes */%d" % len(data))])
                return
            end = min(end, len(data) - 1)
            self._send(206, data[start:end + 1], "application/octet-stream",
                       extra=[("Content-Range",
                               "bytes %d-%d/%d" % (start, end, len(data)))])
            return
        self._send(200, data, "application/octet-stream")
    def do_PROPFIND(self):
        if not self._guard():
            return
        self._read_body()
        if self._fault():
            return
        path = self._path()
        if path.endswith("fakefile"):
            # PikPak-style malformed folder: href says folder,
            # resourcetype/getcontentlength say file.
            props = ("<D:getcontentlength>123</D:getcontentlength>"
                     "<D:resourcetype/>")
            href = "/%s/" % path
        elif path in DIRS:
            props = "<D:resourcetype><D:collection/></D:resourcetype>"
            href = "/%s" % path  # no trailing slash (opposite defect)
        elif path in FILES:
            props = ("<D:getcontentlength>%d</D:getcontentlength>"
                     "<D:getetag>\"etag-%d\"</D:getetag>"
                     "<D:resourcetype/>" % (len(FILES[path]), len(FILES[path])))
            href = "/%s" % path
        else:
            self._send(404, b"not found")
            return
        body = ('<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">'
                "<D:response><D:href>%s</D:href><D:propstat><D:prop>%s"
                "</D:prop></D:propstat></D:response></D:multistatus>"
                % (href, props)).encode()
        self._send(207, body, "application/xml")
    def do_MKCOL(self):
        if not self._guard():
            return
        if self._fault():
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
        body = self._read_body()
        if self._fault():
            return
        path = self._path()
        if FAULT["truncate_next_put"]:
            FAULT["truncate_next_put"] = False
            body = body[:len(body) // 2]
        crange = self.headers.get("Content-Range") or ""
        if re.match(r"bytes (\d+)-(\d+)/(\d+)$", crange.strip()):
            COUNTS["crange_puts"] += 1
            # PikPak production, measured 2026-12-24: 501, no write.
            self._send(501, b"not implemented")
            return
        FILES[path] = body
        self._send(201)
    def do_MOVE(self):
        if not self._guard():
            return
        if self._fault():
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

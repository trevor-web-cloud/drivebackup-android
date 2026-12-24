package com.drivebackup.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Minimal WebDAV client for PikPak (dav.pikpak.ai), r13.
 * Pure Java with no Android dependencies so it can be exercised by a
 * desktop test harness against a mock server.
 *
 * Authentication (user ruling 2026-12-24): account, password and token
 * are all required together in the settings. On the wire, r13-fix3
 * follows the format proven against dav.pikpak.ai on 2026-12-24 with
 * rclone v1.60.1 on the Osaka secondary host: a single Authorization
 * header, Basic base64(account:password); removing bearer_token from
 * the rclone config still listed successfully (exit 0), while
 * bearer-only and user+bearer without password both got 401, so the
 * token is not sent on the wire. Mode order: "basic" (rclone-proven)
 * first, then "basic-token" (Basic with the token as the password,
 * covering swapped password/token fields), then "bearer", then
 * "combined" (two Authorization headers; the PikPak gateway answered
 * that with 400 on device in r13-fix1, kept only as a last resort).
 * HTTP 401/400 falls through to the next mode. The first mode that
 * succeeds (any non-401/400 response) is remembered for the life of
 * this client instance; a new instance starts from basic again.
 * Single-user by design: one credential set, one remote root.
 *
 * Backup semantics live in SyncEngine; this class never deletes remote
 * files. Uploads go to a temporary "<name>.part" name first and are
 * MOVE-renamed into place, so an interrupted upload never leaves a
 * truncated file under the real name.
 *
 * r13-fix8 hardening (PikPak's official WebDAV is immature: folders
 * occasionally render as files in Windows Explorer, connections fail
 * at random):
 * 1. Retry with backoff: connect failures, timeouts, HTTP 429 and
 *    5xx are retried up to maxRetries times (delays 2s/5s/10s,
 *    injectable for tests). A single file still failing after that
 *    does not abort the batch (SyncEngine isolates per-file errors
 *    and only records state on success, so the next scheduled run
 *    re-uploads it).
 * 2. Folder misjudgement guard: PROPFIND parsing treats a resource
 *    as a collection when EITHER resourcetype contains <collection/>
 *    OR the href ends with "/"; neither field is trusted alone.
 * 3. Post-upload verification: after MOVE the remote size is checked
 *    against the local size; a mismatch (or missing file) re-uploads
 *    the whole file, within the same retry budget, instead of
 *    reporting success on a truncated copy. (Size check existed
 *    before fix8 but only threw; the re-upload is new.)
 * 4. No upload resume (measured, not assumed): the temp name is
 *    deterministic ("<name>.part"), so a leftover from an
 *    interrupted upload is found next run and reported to the sync
 *    log, but the file is always re-uploaded whole. PikPak
 *    production evidence (2026-12-24, rclone WebDAV backend on the
 *    Osaka secondary, test file deleted afterwards): download
 *    Range IS supported (206 + Content-Range + Accept-Ranges:
 *    bytes, bytes exact), but upload resume is NOT: a
 *    Content-Range PUT answered 501 and wrote nothing, and
 *    X-Update-Range answered 204 (false success) with the size
 *    unchanged. Whole-file PUT is therefore the only upload path;
 *    no Range probe or Content-Range PUT is ever attempted. The
 *    post-upload size verification (item 3) stays, as it is what
 *    catches false-success responses like that 204.
 *
 * The endpoint scheme is validated by the UI (https only); this class
 * itself accepts http so desktop tests can use a loopback mock server.
 * Credentials are never included in exception messages or logs.
 *
 * Transport is a minimal HTTP/1.1 client over Socket/SSLSocket because
 * HttpURLConnection (desktop JDK and Android alike) rejects WebDAV
 * verbs: setRequestMethod("PROPFIND"/"MKCOL"/"MOVE") throws
 * ProtocolException. TLS uses the platform default trust store with
 * HTTPS hostname verification; redirects are not followed.
 */
public class WebDavClient {
    public static class WebDavException extends Exception {
        public final int httpCode;
        /** True for transient failures worth retrying (no response,
         *  unparsable response, post-upload size mismatch). */
        public boolean retryable = false;
        public WebDavException(String msg, int httpCode) {
            super(msg);
            this.httpCode = httpCode;
        }
        public WebDavException(String msg, int httpCode, boolean retryable) {
            super(msg);
            this.httpCode = httpCode;
            this.retryable = retryable;
        }
    }

    public static class Stat {
        public long size = -1;
        public String etag = "";
        public boolean collection = false;
    }

    public static class TestResult {
        public int httpCode;
        public boolean rootExists;
        public String authMode; // basic / basic-token / bearer / combined
        public String message;
    }

    public interface StreamFactory {
        InputStream open() throws Exception;
    }

    public interface ProgressListener {
        void onProgress(long sent, long total);
    }

    /** Diagnostic lines (leftover .part report); no secrets. */
    public interface LogListener {
        void onLog(String line);
    }

    private final String endpoint; // normalized, ends with "/"
    private final String user;
    private final String password;
    private final String token;
    private final String root; // remote root folder, no leading/trailing "/"
    private final Set<String> ensuredFolders = new HashSet<String>();
    private String verifiedAuthMode; // null until a mode succeeds
    private LogListener logListener;
    /** Retries after the first attempt for transient failures. */
    public int maxRetries = 3;
    /** Backoff before retry 1/2/3; tests inject short delays. */
    public long[] retryDelaysMs = {2000, 5000, 10000};

    public WebDavClient(String endpoint, String user, String password,
                        String token, String root) {
        String ep = endpoint == null ? "" : endpoint.trim();
        if (!ep.endsWith("/")) ep = ep + "/";
        this.endpoint = ep;
        this.user = user == null ? "" : user.trim();
        this.password = password == null ? "" : password.trim();
        this.token = token == null ? "" : token.trim();
        String r = root == null ? "" : root.trim();
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        this.root = r;
    }

    public boolean isConfigured() {
        return endpoint.length() > 8 && user.length() > 0
            && password.length() > 0 && token.length() > 0;
    }

    /** Auth mode that last succeeded on this instance, or null. */
    public String getVerifiedAuthMode() { return verifiedAuthMode; }

    /** Receives leftover .part diagnostic lines; null disables. */
    public void setLogListener(LogListener listener) {
        this.logListener = listener;
    }

    private void log(String line) {
        LogListener l = logListener;
        if (l != null) l.onLog(line);
    }

    /** Full remote path (below endpoint) for a path relative to root. */
    private String fullPath(String relPath) {
        String rel = relPath == null ? "" : relPath;
        while (rel.startsWith("/")) rel = rel.substring(1);
        if (root.length() == 0) return rel;
        return rel.length() == 0 ? root : root + "/" + rel;
    }

    /** Percent-encode each path segment as UTF-8, preserving "/". */
    static String encodePath(String path) {
        StringBuilder sb = new StringBuilder();
        String[] parts = path.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            byte[] bytes = parts[i].getBytes(StandardCharsets.UTF_8);
            for (byte b : bytes) {
                int c = b & 0xFF;
                boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
                if (unreserved) sb.append((char) c);
                else sb.append('%').append(String.format("%02X", c));
            }
        }
        return sb.toString();
    }

    private String urlFor(String fullRelPath) {
        return endpoint + encodePath(fullRelPath);
    }

    private static class Response {
        int code;
        String body = "";
        // Per-mode status summary when every mode failed, e.g.
        // "basic=401 basic-token=401 ..." (diagnostics, no secrets).
        String authSummary = "";
    }

    private void backoff(int retryIndex) {
        long delay = retryDelaysMs.length == 0 ? 0
            : retryDelaysMs[Math.min(retryIndex, retryDelaysMs.length - 1)];
        if (delay <= 0) return;
        try { Thread.sleep(delay); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /**
     * One HTTP request with transient-failure retry (fix8 item 1):
     * I/O errors (connect failure, timeout, dropped connection),
     * retryable WebDavExceptions and HTTP 429/5xx responses are
     * retried up to maxRetries times with backoff. Auth failures
     * (401/400 mode fallback) and other 4xx are not retried here.
     */
    private Response request(String method, String fullRelPath,
                             String[][] extraHeaders,
                             StreamFactory bodyFactory, long bodyLength,
                             String contentType,
                             ProgressListener progress) throws Exception {
        Exception lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            if (attempt > 0) backoff(attempt - 1);
            try {
                Response r = requestAuthModes(method, fullRelPath, extraHeaders,
                    bodyFactory, bodyLength, contentType, progress);
                if ((r.code == 429 || r.code >= 500) && attempt < maxRetries) {
                    continue;
                }
                return r;
            } catch (java.io.IOException e) {
                lastError = e;
                if (attempt >= maxRetries) throw e;
            } catch (WebDavException e) {
                lastError = e;
                if (!e.retryable || attempt >= maxRetries) throw e;
            }
        }
        throw lastError; // unreachable, loop returns or throws
    }

    /**
     * One HTTP request with the auth strategy described above.
     * bodyFactory may be null (no body); it is re-opened for each retry,
     * which is why uploads pass a factory instead of a stream.
     */
    private Response requestAuthModes(String method, String fullRelPath,
                             String[][] extraHeaders,
                             StreamFactory bodyFactory, long bodyLength,
                             String contentType,
                             ProgressListener progress) throws Exception {
        java.util.List<String> modes = new java.util.ArrayList<String>();
        if (verifiedAuthMode != null) modes.add(verifiedAuthMode);
        String[] order = {"basic", "basic-token", "bearer", "combined"};
        for (String mode : order) {
            if (!modes.contains(mode) && modeFeasible(mode)) modes.add(mode);
        }
        Response r = null;
        StringBuilder summary = new StringBuilder();
        for (String mode : modes) {
            r = requestOnce(method, fullRelPath, extraHeaders, bodyFactory,
                bodyLength, contentType, progress, mode);
            if (summary.length() > 0) summary.append(' ');
            summary.append(mode).append('=').append(r.code);
            // 401 = credentials rejected for this mode; 400 = gateway
            // rejecting the request shape (duplicate Authorization
            // headers, observed on device r13-fix1). Both fall through
            // to the next mode; anything else means the mode works.
            // A genuine business 400 therefore costs two extra tries.
            if (r.code != 401 && r.code != 400) {
                verifiedAuthMode = mode;
                return r;
            }
        }
        if (r != null) r.authSummary = summary.toString();
        return r;
    }

    private boolean modeFeasible(String mode) {
        if ("combined".equals(mode)) {
            return user.length() > 0 && password.length() > 0 && token.length() > 0;
        }
        if ("basic".equals(mode)) return user.length() > 0 && password.length() > 0;
        if ("basic-token".equals(mode)) return user.length() > 0 && token.length() > 0;
        return token.length() > 0;
    }

    private Response requestOnce(String method, String fullRelPath,
                                 String[][] extraHeaders,
                                 StreamFactory bodyFactory, long bodyLength,
                                 String contentType,
                                 ProgressListener progress,
                                 String authMode) throws Exception {
        URI uri = new URI(urlFor(fullRelPath));
        boolean tls = "https".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String path = uri.getRawPath() == null || uri.getRawPath().length() == 0
            ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();

        Socket socket;
        if (tls) {
            SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            SSLParameters params = ssl.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            socket = ssl;
        } else {
            socket = new Socket();
        }
        try {
            socket.connect(new InetSocketAddress(host, port), 30000);
            socket.setSoTimeout(120000);
            if (socket instanceof SSLSocket) ((SSLSocket) socket).startHandshake();
            OutputStream os = socket.getOutputStream();
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            head.append("Host: ").append(host);
            if (uri.getPort() > 0) head.append(':').append(port);
            head.append("\r\n");
            head.append("User-Agent: DriveBackup/1.11-r13-fix8\r\n");
            head.append("Connection: close\r\n");
            if ("combined".equals(authMode) || "basic".equals(authMode)
                    || "basic-token".equals(authMode)) {
                String cred = user + ":"
                    + ("basic-token".equals(authMode) ? token : password);
                String b64 = java.util.Base64.getEncoder()
                    .encodeToString(cred.getBytes(StandardCharsets.UTF_8));
                head.append("Authorization: Basic ").append(b64).append("\r\n");
            }
            if ("combined".equals(authMode) || "bearer".equals(authMode)) {
                head.append("Authorization: Bearer ").append(token).append("\r\n");
            }
            if (extraHeaders != null) {
                for (String[] h : extraHeaders) {
                    head.append(h[0]).append(": ").append(h[1]).append("\r\n");
                }
            }
            if (bodyFactory != null) {
                if (contentType != null) {
                    head.append("Content-Type: ").append(contentType).append("\r\n");
                }
                if (bodyLength >= 0) {
                    head.append("Content-Length: ").append(bodyLength).append("\r\n");
                } else {
                    head.append("Transfer-Encoding: chunked\r\n");
                }
            } else {
                head.append("Content-Length: 0\r\n");
            }
            head.append("\r\n");
            os.write(head.toString().getBytes(StandardCharsets.UTF_8));
            if (bodyFactory != null) {
                InputStream in = bodyFactory.open();
                if (in == null) throw new WebDavException("無法讀取本機檔案", 0);
                try {
                    byte[] buf = new byte[65536];
                    long sent = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (bodyLength < 0) {
                            os.write((Integer.toHexString(n) + "\r\n")
                                .getBytes(StandardCharsets.UTF_8));
                        }
                        os.write(buf, 0, n);
                        if (bodyLength < 0) os.write("\r\n".getBytes(StandardCharsets.UTF_8));
                        sent += n;
                        if (progress != null && bodyLength > 0) {
                            progress.onProgress(sent, bodyLength);
                        }
                    }
                    if (bodyLength < 0) os.write("0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                } finally {
                    in.close();
                }
            }
            os.flush();
            return readResponse(new BufferedInputStream(socket.getInputStream()));
        } finally {
            try { socket.close(); } catch (Exception ignored) { }
        }
    }

    private static Response readResponse(BufferedInputStream in) throws Exception {
        String statusLine = readLine(in);
        if (statusLine == null) throw new WebDavException("伺服器無回應", 0, true);
        String[] parts = statusLine.split(" ", 3);
        Response r = new Response();
        try { r.code = Integer.parseInt(parts[1]); }
        catch (Exception e) { throw new WebDavException("無法解析伺服器回應", 0, true); }
        Map<String, String> headers = new HashMap<String, String>();
        String line;
        while ((line = readLine(in)) != null && line.length() > 0) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT),
                    line.substring(colon + 1).trim());
            }
        }
        String te = headers.get("transfer-encoding");
        String cl = headers.get("content-length");
        byte[] body;
        if (te != null && te.toLowerCase(java.util.Locale.ROOT).contains("chunked")) {
            body = readChunked(in);
        } else if (cl != null) {
            long len = 0;
            try { len = Long.parseLong(cl); } catch (Exception ignored) { }
            body = readFully(in, len);
        } else {
            body = readFully(in, -1);
        }
        r.body = new String(body, StandardCharsets.UTF_8);
        return r;
    }

    private static String readLine(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) >= 0) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') bos.write(c);
        }
        if (!any && bos.size() == 0) return null;
        return bos.toString("UTF-8");
    }

    private static byte[] readFully(InputStream in, long len) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long remaining = len;
        int n;
        while (remaining != 0 && (n = in.read(buf, 0,
                remaining > 0 ? (int) Math.min(buf.length, remaining) : buf.length)) > 0) {
            bos.write(buf, 0, n);
            if (remaining > 0) remaining -= n;
            if (bos.size() > 4 * 1024 * 1024) break; // responses here are small
        }
        return bos.toByteArray();
    }

    private static byte[] readChunked(BufferedInputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            long size;
            try { size = Long.parseLong(sizeLine.trim(), 16); }
            catch (Exception e) { break; }
            if (size == 0) {
                String trailer;
                while ((trailer = readLine(in)) != null && trailer.length() > 0) { }
                break;
            }
            byte[] chunk = readFully(in, size);
            bos.write(chunk, 0, chunk.length);
            readLine(in); // trailing CRLF
            if (bos.size() > 4 * 1024 * 1024) break;
        }
        return bos.toByteArray();
    }

    private static String snippet(String body) {
        if (body == null) return "";
        String s = body.replaceAll("\\s+", " ").trim();
        return s.length() > 200 ? s.substring(0, 200) : s;
    }

    private WebDavException httpError(String what, Response r) {
        String hint = "";
        if (r.code == 401) hint = "（帳號、密碼或 token 不正確）";
        else if (r.code == 403) hint = "（伺服器拒絕存取，可能是會員權限或配額）";
        else if (r.code == 429) hint = "（請求過於頻繁，稍後再試）";
        else if (r.code == 507) hint = "（雲端空間不足）";
        return new WebDavException(what + " HTTP " + r.code + hint
            + (r.authSummary.length() > 0 ? "（各認證模式：" + r.authSummary + "）" : "")
            + (snippet(r.body).length() > 0 ? "：" + snippet(r.body) : ""), r.code);
    }

    /** PROPFIND Depth:0 on the root; falls back to the endpoint root. */
    public TestResult testConnection() throws Exception {
        TestResult tr = new TestResult();
        Response r = propfind(fullPath(""));
        if (r.code == 207 || r.code == 200) {
            tr.httpCode = r.code;
            tr.rootExists = true;
            tr.authMode = verifiedAuthMode;
            tr.message = "連線成功（HTTP " + r.code + "，認證模式 " + verifiedAuthMode
                + "），遠端根資料夾存在";
            return tr;
        }
        if (r.code == 404) {
            Response r2 = propfind("");
            if (r2.code == 207 || r2.code == 200) {
                tr.httpCode = r2.code;
                tr.rootExists = false;
                tr.authMode = verifiedAuthMode;
                tr.message = "連線成功（HTTP " + r2.code + "，認證模式 " + verifiedAuthMode
                    + "），遠端根資料夾尚不存在，同步時會自動建立";
                return tr;
            }
            throw httpError("測試連線", r2);
        }
        throw httpError("測試連線", r);
    }

    private Response propfind(String fullRelPath) throws Exception {
        final byte[] body = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<propfind xmlns=\"DAV:\"><prop><getcontentlength/>"
            + "<getetag/><resourcetype/></prop></propfind>")
            .getBytes(StandardCharsets.UTF_8);
        return request("PROPFIND", fullRelPath,
            new String[][]{{"Depth", "0"}},
            new StreamFactory() {
                @Override public InputStream open() { return new ByteArrayInputStream(body); }
            }, body.length, "application/xml; charset=utf-8", null);
    }

    /** Stat a path relative to root; null when it does not exist. */
    public Stat stat(String relPath) throws Exception {
        Response r = propfind(fullPath(relPath));
        if (r.code == 404) return null;
        if (r.code != 207 && r.code != 200) throw httpError("查詢遠端檔案", r);
        return parseStat(r.body);
    }

    static Stat parseStat(String xml) throws Exception {
        Stat st = new Stat();
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        // XXE hardening: no DOCTYPE, no external entities.
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); }
        catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-general-entities", false); }
        catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false); }
        catch (Exception ignored) { }
        f.setExpandEntityReferences(false);
        DocumentBuilder b = f.newDocumentBuilder();
        Document doc = b.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        String len = firstText(doc, "getcontentlength");
        if (len != null && len.trim().length() > 0) {
            try { st.size = Long.parseLong(len.trim()); } catch (Exception ignored) { }
        }
        String etag = firstText(doc, "getetag");
        if (etag != null) st.etag = etag.trim();
        NodeList collections = doc.getElementsByTagNameNS("*", "collection");
        boolean byType = collections != null && collections.getLength() > 0;
        // fix8 item 2: PikPak sometimes reports a folder without
        // <collection/> (Windows Explorer then shows it as a file),
        // and other servers omit the trailing slash on href. Trust
        // neither field alone: either signal means collection.
        String href = firstText(doc, "href");
        boolean byHref = href != null && href.trim().endsWith("/");
        st.collection = byType || byHref;
        return st;
    }

    private static String firstText(Document doc, String localName) {
        NodeList nl = doc.getElementsByTagNameNS("*", localName);
        if (nl == null || nl.getLength() == 0) {
            nl = doc.getElementsByTagName(localName);
        }
        if (nl == null || nl.getLength() == 0) {
            // Namespace-unaware fallback: scan all elements by suffix.
            NodeList all = doc.getElementsByTagName("*");
            for (int i = 0; i < all.getLength(); i++) {
                Element e = (Element) all.item(i);
                String tag = e.getTagName();
                int colon = tag.indexOf(':');
                String local = colon >= 0 ? tag.substring(colon + 1) : tag;
                if (localName.equals(local)) return e.getTextContent();
            }
            return null;
        }
        return nl.item(0).getTextContent();
    }

    /**
     * Create root + relPath folder chain level by level.
     * MKCOL 405/301 means the folder already exists.
     */
    public void ensureFolderPath(String relPath) throws Exception {
        String full = fullPath(relPath);
        if (full.length() == 0) return;
        String[] parts = full.split("/");
        StringBuilder cur = new StringBuilder();
        for (String part : parts) {
            if (part.length() == 0) continue;
            if (cur.length() > 0) cur.append('/');
            cur.append(part);
            String path = cur.toString();
            if (ensuredFolders.contains(path)) continue;
            Response r = request("MKCOL", path, null, null, -1, null, null);
            if (r.code == 201 || r.code == 405 || r.code == 301) {
                ensuredFolders.add(path);
            } else if (r.code == 409) {
                // Parent missing despite level-by-level walk: verify by stat.
                Stat st = statRaw(path);
                if (st != null && st.collection) ensuredFolders.add(path);
                else throw httpError("建立遠端資料夾 " + path, r);
            } else {
                throw httpError("建立遠端資料夾 " + path, r);
            }
        }
    }

    private Stat statRaw(String fullRelPath) throws Exception {
        Response r = propfind(fullRelPath);
        if (r.code == 404) return null;
        if (r.code != 207 && r.code != 200) throw httpError("查詢遠端資料夾", r);
        return parseStat(r.body);
    }

    /**
     * Upload to relPath (relative to root) via a temporary name + MOVE.
     * Verifies the remote size afterwards when size is known; a
     * mismatch re-uploads within the retry budget (fix8 item 3).
     */
    public void upload(String relPath, long size, StreamFactory factory,
                       ProgressListener progress) throws Exception {
        int slash = relPath.lastIndexOf('/');
        String parentRel = slash >= 0 ? relPath.substring(0, slash) : "";
        ensureFolderPath(parentRel);
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            if (attempt > 0) backoff(attempt - 1);
            try {
                uploadOnce(relPath, size, factory, progress);
                return;
            } catch (WebDavException e) {
                if (!e.retryable || attempt >= maxRetries) throw e;
                // Size mismatch / vanished remote file: re-upload.
            }
        }
    }

    private void uploadOnce(String relPath, long size, StreamFactory factory,
                            ProgressListener progress) throws Exception {
        String tempRel = relPath + ".part";
        // fix8 item 4: PikPak upload resume measured unsupported
        // (Content-Range PUT 501, X-Update-Range 204 false success,
        // 2026-12-24), so a leftover .part is only reported to the
        // sync log and the file is always re-uploaded whole.
        noteLeftoverPart(tempRel, relPath);
        Response put = request("PUT", fullPath(tempRel), null, factory, size,
            "application/octet-stream", progress);
        if (put.code < 200 || put.code >= 300) throw httpError("上傳 " + relPath, put);
        Response move = request("MOVE", fullPath(tempRel),
            new String[][]{
                {"Destination", urlFor(fullPath(relPath))},
                {"Overwrite", "T"}
            }, null, -1, null, null);
        if (move.code < 200 || move.code >= 300) {
            // MOVE unsupported/failed: write the final name directly.
            // The .part file is left behind (backup semantics: this app
            // never deletes remote files); a later run overwrites it
            // whole (no upload resume, see item 4 above).
            Response direct = request("PUT", fullPath(relPath), null, factory, size,
                "application/octet-stream", progress);
            if (direct.code < 200 || direct.code >= 300) {
                throw httpError("上傳 " + relPath + "（MOVE HTTP " + move.code + " 後直寫）", direct);
            }
        }
        if (size >= 0) {
            Stat st = stat(relPath);
            if (st == null) throw new WebDavException(
                "上傳後驗證失敗：遠端檔案不存在 " + relPath, 0, true);
            if (st.size >= 0 && st.size != size) {
                throw new WebDavException("上傳後大小不符 " + relPath
                    + "（本機 " + size + " / 遠端 " + st.size + "）", 0, true);
            }
        }
    }

    /**
     * Report a leftover .part from an interrupted upload to the
     * sync log. Upload resume is not attempted: PikPak measured
     * 2026-12-24 answers Content-Range PUT with 501 (nothing
     * written) and X-Update-Range with 204 false success (size
     * unchanged), so the caller always re-uploads whole. A failed
     * check must not block the upload itself.
     */
    private void noteLeftoverPart(String tempRel, String relPath) {
        try {
            Stat part = stat(tempRel);
            if (part == null || part.collection || part.size < 0) return;
            log("殘留暫存檔 " + relPath + "（" + part.size
                + " bytes）→ 整檔重傳（PikPak 上傳續傳不支援，實測 501）");
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null || msg.length() == 0)
                msg = e.getClass().getSimpleName();
            log("殘留暫存檔檢查失敗 " + relPath + "：" + msg
                + " → 整檔重傳");
        }
    }
}

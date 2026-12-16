package com.drivebackup.app;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * Minimal Google Drive REST API v3 client over HttpURLConnection.
 * Scope drive.file: only files/folders created or opened by this app.
 * Backup semantics live in SyncEngine; this class never deletes.
 */
public class DriveClient {
    private static final String API = "https://www.googleapis.com/drive/v3";
    private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3";
    private final Context ctx;
    private final Prefs prefs;

    public DriveClient(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = new Prefs(this.ctx);
    }

    public static class DriveException extends Exception {
        public DriveException(String msg) { super(msg); }
    }

    private String validAccessToken() throws Exception {
        String token = prefs.getAccessToken();
        long now = System.currentTimeMillis();
        if (token.length() > 0 && prefs.getTokenExpiryMs() > now + 60000) return token;
        String refresh = prefs.getRefreshToken();
        String clientId = OAuthHelper.CLIENT_ID;
        if (refresh.length() == 0) throw new DriveException("not signed in (no refresh token)");
        String body = "client_id=" + URLEncoder.encode(clientId, "UTF-8")
            + "&refresh_token=" + URLEncoder.encode(refresh, "UTF-8")
            + "&grant_type=refresh_token";
        JSONObject json = postForm("https://oauth2.googleapis.com/token", body);
        String access = json.getString("access_token");
        long expiresIn = json.optLong("expires_in", 3600);
        prefs.setAccessToken(access);
        prefs.setTokenExpiryMs(now + expiresIn * 1000);
        return access;
    }

    static JSONObject postForm(String urlStr, String formBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        // r12: token refresh must time out like every other request.
        // Without this, a hung connection held the sync single-flight
        // lock forever and every later run was silently skipped.
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        byte[] data = formBody.getBytes("UTF-8");
        OutputStream os = conn.getOutputStream();
        os.write(data);
        os.close();
        int code = conn.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        String text = readAll(is);
        if (code < 200 || code >= 300) throw new DriveException("token endpoint HTTP " + code + ": " + text);
        return new JSONObject(text);
    }

    static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        return bos.toString("UTF-8");
    }

    private HttpURLConnection authed(String urlStr, String method) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setRequestProperty("Authorization", "Bearer " + validAccessToken());
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(120000);
        return conn;
    }

    /** Find a child folder by exact name under parentId; returns its id or null. */
    public String findFolder(String parentId, String name) throws Exception {
        String q = "name='" + name.replace("'", "\\'") + "' and '" + parentId + "' in parents"
            + " and mimeType='application/vnd.google-apps.folder' and trashed=false";
        String url = API + "/files?q=" + URLEncoder.encode(q, "UTF-8")
            + "&fields=files(id,name)&spaces=drive";
        HttpURLConnection conn = authed(url, "GET");
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("list HTTP " + code + ": " + text);
        JSONArray files = new JSONObject(text).optJSONArray("files");
        if (files != null && files.length() > 0) return files.getJSONObject(0).getString("id");
        return null;
    }

    public String createFolder(String parentId, String name) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        meta.put("mimeType", "application/vnd.google-apps.folder");
        if (parentId != null && parentId.length() > 0 && !"root".equals(parentId)) {
            JSONArray parents = new JSONArray();
            parents.put(parentId);
            meta.put("parents", parents);
        }
        HttpURLConnection conn = authed(API + "/files?fields=id,name", "POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        byte[] data = meta.toString().getBytes("UTF-8");
        OutputStream os = conn.getOutputStream();
        os.write(data);
        os.close();
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("createFolder HTTP " + code + ": " + text);
        return new JSONObject(text).getString("id");
    }

    /** Find a non-folder file by exact name under parentId; returns {id, md5Checksum, size} or null. */
    public JSONObject findFileInFolder(String parentId, String name) throws Exception {
        String q = "name='" + name.replace("'", "\\'") + "' and '" + parentId + "' in parents"
            + " and mimeType!='application/vnd.google-apps.folder' and trashed=false";
        String url = API + "/files?q=" + URLEncoder.encode(q, "UTF-8")
            + "&fields=files(id,name,md5Checksum,size)&spaces=drive";
        HttpURLConnection conn = authed(url, "GET");
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("findFile HTTP " + code + ": " + text);
        JSONArray files = new JSONObject(text).optJSONArray("files");
        if (files != null && files.length() > 0) return files.getJSONObject(0);
        return null;
    }

    /** Find-or-create a folder chain: ensureFolder("root", "a/b") -> id of b. */
    public String ensureFolderPath(String rootId, String relPath) throws Exception {
        String parent = (rootId == null || rootId.length() == 0) ? "root" : rootId;
        if (relPath == null || relPath.length() == 0) return parent;
        String[] parts = relPath.split("/");
        for (String part : parts) {
            if (part.length() == 0) continue;
            String found = findFolder(parent, part);
            parent = (found != null) ? found : createFolder(parent, part);
        }
        return parent;
    }

    /** Upload a new file (multipart). Returns new file id. */
    public String uploadNew(String parentId, String name, String mime, InputStream in, long size) throws Exception {
        JSONObject meta = new JSONObject();
        meta.put("name", name);
        JSONArray parents = new JSONArray();
        parents.put(parentId);
        meta.put("parents", parents);
        String boundary = "drivebackup" + System.currentTimeMillis();
        HttpURLConnection conn = authed(UPLOAD + "/files?uploadType=multipart&fields=id", "POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/related; boundary=" + boundary);
        OutputStream os = conn.getOutputStream();
        os.write(("--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n").getBytes("UTF-8"));
        os.write(meta.toString().getBytes("UTF-8"));
        os.write(("\r\n--" + boundary + "\r\nContent-Type: " + (mime == null ? "application/octet-stream" : mime) + "\r\n\r\n").getBytes("UTF-8"));
        copy(in, os);
        os.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
        os.flush();
        os.close();
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("upload HTTP " + code + ": " + text);
        return new JSONObject(text).getString("id");
    }

    /** Replace the media content of an existing file. */
    public void updateMedia(String fileId, String mime, InputStream in) throws Exception {
        HttpURLConnection conn = authed(UPLOAD + "/files/" + fileId + "?uploadType=media", "PATCH");
        conn.setDoOutput(true);
        if (mime != null) conn.setRequestProperty("Content-Type", mime);
        OutputStream os = conn.getOutputStream();
        copy(in, os);
        os.flush();
        os.close();
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("update HTTP " + code + ": " + text);
    }

    public String getUserEmail() throws Exception {
        HttpURLConnection conn = authed(API + "/about?fields=user(emailAddress)", "GET");
        int code = conn.getResponseCode();
        String text = readAll(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code != 200) throw new DriveException("about HTTP " + code + ": " + text);
        return new JSONObject(text).getJSONObject("user").optString("emailAddress", "");
    }

    static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    // ------------------------------------------------------------------
    // Resumable upload (r4): Drive uploadType=resumable with 8 MiB chunks.
    // Session URIs persist in upload_sessions.json so an interrupted
    // upload resumes from the server-reported offset on the next sync.
    // ------------------------------------------------------------------

    public interface StreamFactory {
        InputStream openAt(long offset) throws Exception;
    }

    public interface ProgressListener {
        void onProgress(long sent, long total);
    }

    private static final int CHUNK = 8 * 1024 * 1024; // multiple of 256 KiB, as required

    private java.io.File sessionsFile() {
        return new java.io.File(ctx.getFilesDir(), "upload_sessions.json");
    }

    private JSONObject loadSessions() {
        java.io.File f = sessionsFile();
        if (!f.exists()) return new JSONObject();
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try { return new JSONObject(readAll(in)); } finally { in.close(); }
        } catch (Exception e) { return new JSONObject(); }
    }

    private void saveSessions(JSONObject sessions) {
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(sessionsFile());
            try { out.write(sessions.toString().getBytes("UTF-8")); } finally { out.close(); }
        } catch (Exception ignored) { }
    }

    /**
     * Uploads (new) or replaces (existingId != "") a file using a resumable
     * session. Returns the Drive file id. On any I/O failure the session is
     * kept so the next call resumes instead of restarting from zero.
     */
    public String uploadResumable(String sessionKey, String parentId, String existingId,
                                  String name, String mime, long size, long mtime,
                                  StreamFactory factory, ProgressListener progress) throws Exception {
        String mediaType = mime == null ? "application/octet-stream" : mime;
        JSONObject sessions = loadSessions();
        JSONObject saved = sessions.optJSONObject(sessionKey);
        String sessionUri = null;
        long offset = 0;
        if (saved != null) {
            if (saved.optLong("size", -1) == size && saved.optLong("mtime", -1) == mtime) {
                sessionUri = saved.optString("sessionUri", "");
                if (sessionUri.length() == 0) sessionUri = null;
            } else {
                sessions.remove(sessionKey);
                saveSessions(sessions);
            }
        }
        if (sessionUri != null) {
            // Ask the server how much it already has.
            HttpURLConnection q = authed(sessionUri, "PUT");
            q.setDoOutput(true);
            q.setRequestProperty("Content-Range", "bytes */" + size);
            q.setFixedLengthStreamingMode(0);
            int qc = q.getResponseCode();
            if (qc == 200 || qc == 201) {
                String text = readAll(q.getInputStream());
                sessions.remove(sessionKey);
                saveSessions(sessions);
                if (existingId != null && existingId.length() > 0) return existingId;
                return new JSONObject(text).getString("id");
            } else if (qc == 308) {
                readAll(q.getErrorStream());
                offset = parseRangeEnd(q.getHeaderField("Range"));
            } else {
                // 404/410: session expired. Anything else: also restart clean.
                readAll(q.getErrorStream());
                sessionUri = null;
                offset = 0;
                sessions.remove(sessionKey);
                saveSessions(sessions);
            }
        }
        if (sessionUri == null) {
            HttpURLConnection init;
            if (existingId != null && existingId.length() > 0) {
                init = authed(UPLOAD + "/files/" + existingId + "?uploadType=resumable", "PATCH");
            } else {
                init = authed(UPLOAD + "/files?uploadType=resumable", "POST");
            }
            init.setDoOutput(true);
            init.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            init.setRequestProperty("X-Upload-Content-Type", mediaType);
            init.setRequestProperty("X-Upload-Content-Length", String.valueOf(size));
            JSONObject meta = new JSONObject();
            if (existingId == null || existingId.length() == 0) {
                meta.put("name", name);
                JSONArray parents = new JSONArray();
                parents.put(parentId);
                meta.put("parents", parents);
            }
            byte[] body = meta.toString().getBytes("UTF-8");
            OutputStream os = init.getOutputStream();
            os.write(body);
            os.close();
            int code = init.getResponseCode();
            if (code != 200) {
                String text = readAll(init.getErrorStream());
                throw new DriveException("resumable init HTTP " + code + ": " + text);
            }
            readAll(init.getInputStream());
            sessionUri = init.getHeaderField("Location");
            if (sessionUri == null || sessionUri.length() == 0) {
                throw new DriveException("resumable init: no Location header");
            }
            JSONObject entry = new JSONObject();
            entry.put("sessionUri", sessionUri);
            entry.put("size", size);
            entry.put("mtime", mtime);
            sessions.put(sessionKey, entry);
            saveSessions(sessions);
            offset = 0;
        }
        if (size == 0) {
            HttpURLConnection fin = authed(sessionUri, "PUT");
            fin.setDoOutput(true);
            fin.setRequestProperty("Content-Range", "bytes */0");
            fin.setFixedLengthStreamingMode(0);
            int code = fin.getResponseCode();
            String text = readAll(code >= 200 && code < 300 ? fin.getInputStream() : fin.getErrorStream());
            if (code != 200 && code != 201) throw new DriveException("resumable zero HTTP " + code + ": " + text);
            sessions.remove(sessionKey);
            saveSessions(sessions);
            if (existingId != null && existingId.length() > 0) return existingId;
            return new JSONObject(text).getString("id");
        }
        while (offset < size) {
            long chunkLen = Math.min(CHUNK, size - offset);
            HttpURLConnection conn = authed(sessionUri, "PUT");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", mediaType);
            conn.setRequestProperty("Content-Range",
                "bytes " + offset + "-" + (offset + chunkLen - 1) + "/" + size);
            conn.setFixedLengthStreamingMode(chunkLen);
            InputStream in = factory.openAt(offset);
            if (in == null) throw new DriveException("cannot open file at offset " + offset);
            try {
                OutputStream os = conn.getOutputStream();
                byte[] buf = new byte[65536];
                long remaining = chunkLen;
                while (remaining > 0) {
                    int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) throw new DriveException("file ended early at " + (size - remaining));
                    os.write(buf, 0, n);
                    remaining -= n;
                }
                os.flush();
                os.close();
            } finally {
                in.close();
            }
            int code = conn.getResponseCode();
            if (code == 308) {
                readAll(conn.getErrorStream());
                long newOffset = parseRangeEnd(conn.getHeaderField("Range"));
                offset = newOffset > 0 ? newOffset : offset + chunkLen;
                if (progress != null) progress.onProgress(offset, size);
            } else if (code == 200 || code == 201) {
                String text = readAll(conn.getInputStream());
                sessions.remove(sessionKey);
                saveSessions(sessions);
                if (progress != null) progress.onProgress(size, size);
                if (existingId != null && existingId.length() > 0) return existingId;
                return new JSONObject(text).getString("id");
            } else {
                String text = readAll(conn.getErrorStream());
                throw new DriveException("resumable chunk HTTP " + code + ": " + text);
            }
        }
        // All bytes acknowledged via 308s but no final 200 seen; verify status once.
        HttpURLConnection q = authed(sessionUri, "PUT");
        q.setDoOutput(true);
        q.setRequestProperty("Content-Range", "bytes */" + size);
        q.setFixedLengthStreamingMode(0);
        int qc = q.getResponseCode();
        String text = readAll(qc >= 200 && qc < 300 ? q.getInputStream() : q.getErrorStream());
        if (qc == 200 || qc == 201) {
            sessions.remove(sessionKey);
            saveSessions(sessions);
            if (existingId != null && existingId.length() > 0) return existingId;
            return new JSONObject(text).getString("id");
        }
        throw new DriveException("resumable finish check HTTP " + qc + ": " + text);
    }

    /** "bytes=0-12345" -> 12346 (next offset); absent -> 0. */
    private static long parseRangeEnd(String range) {
        if (range == null) return 0;
        int dash = range.lastIndexOf('-');
        if (dash < 0) return 0;
        try { return Long.parseLong(range.substring(dash + 1).trim()) + 1; }
        catch (Exception e) { return 0; }
    }
}

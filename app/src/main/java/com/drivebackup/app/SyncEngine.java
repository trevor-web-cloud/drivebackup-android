package com.drivebackup.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-way backup sync: local SAF trees -> Google Drive folders.
 * r4: multiple folder mappings; resumable chunked uploads.
 * Backup semantics (user decision 2026-11-23): local deletions NEVER
 * propagate to Drive. Only new and changed files are uploaded.
 * Change detection: size+mtime quick check, MD5 confirms.
 * State keys are "<mappingId>|<relPath>" so mappings stay independent.
 * r13: mappings may target PikPak WebDAV instead of Google Drive
 * (dest="webdav"); state keys carry a "|webdav|" segment so the two
 * destinations never share upload state. WebDAV has no standard
 * resumable upload and no content checksum, so adoption of an existing
 * remote file is by size only.
 * r10: single-flight lock - sync() runs at most one instance process-wide
 * (manual sync and the JobScheduler service share this class). Before r10
 * an overlapping manual + scheduled run each saw the same not-yet-uploaded
 * state and created a duplicate Drive file for every new file.
 */
public class SyncEngine {
    public interface Listener {
        void onLog(String line);
        void onDone(Summary summary);
    }

    public static class Summary {
        public int scanned = 0;
        public int uploaded = 0;
        public int updated = 0;
        public int skipped = 0;
        public int failed = 0;
        public String toString() {
            return "掃描 " + scanned + " · 上傳 " + uploaded + " · 更新 " + updated
                + " · 未變 " + skipped + " · 失敗 " + failed;
        }
    }

    private final Context ctx;
    private final Prefs prefs;
    private final DriveClient drive;
    private final Map<String, String> folderIdCache = new HashMap<String, String>();
    private JSONObject state;
    private Uri treeUri;
    private String mappingId;
    private String mappingRootDriveId;
    private String mappingDest = "drive";
    private String mappingRemoteName = "";
    private WebDavClient webdav;

    public SyncEngine(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        this.prefs = new Prefs(this.ctx);
        this.drive = new DriveClient(this.ctx);
    }

    /** Thrown when a sync is already running; callers should treat this as
     *  "skipped", not as a failure. */
    public static class AlreadyRunningException extends Exception {
        /** How long the current run has held the lock, in milliseconds. */
        public final long heldMs;
        public AlreadyRunningException(long heldMs) {
            super("同步進行中");
            this.heldMs = heldMs;
        }
    }

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    // r12: when the current run took the lock, so a hung ("zombie") run is
    // observable instead of silently blocking every later attempt.
    private static volatile long runningSinceMs = 0;

    /** Milliseconds the current run has held the lock; 0 if none. */
    public static long runningHeldMs() {
        long since = runningSinceMs;
        return since > 0 ? Math.max(0, System.currentTimeMillis() - since) : 0;
    }

    public Summary sync(Listener listener) throws Exception {
        if (!RUNNING.compareAndSet(false, true)) {
            throw new AlreadyRunningException(runningHeldMs());
        }
        runningSinceMs = System.currentTimeMillis();
        try {
            Summary summary = syncLocked(listener);
            prefs.recordAttempt("成功：" + summary.toString());
            return summary;
        } catch (Exception e) {
            String msg = e.getMessage();
            if (msg == null || msg.length() == 0) msg = e.getClass().getSimpleName();
            if (msg.length() > 300) msg = msg.substring(0, 300);
            prefs.recordAttempt("失敗：" + msg);
            throw e;
        } finally {
            runningSinceMs = 0;
            RUNNING.set(false);
        }
    }

    private Summary syncLocked(Listener listener) throws Exception {
        JSONArray mappings = prefs.getMappings();
        if (mappings.length() == 0) throw new Exception("尚未新增任何備份資料夾");
        loadState();
        Summary summary = new Summary();
        for (int i = 0; i < mappings.length(); i++) {
            JSONObject m = mappings.optJSONObject(i);
            if (m == null) continue;
            mappingId = m.optString("id", "m" + i);
            String driveName = m.optString("driveName", "");
            mappingRemoteName = driveName;
            mappingDest = m.optString("dest", "drive");
            treeUri = Uri.parse(m.optString("treeUri", ""));
            if ("webdav".equals(mappingDest)) {
                if (webdav == null) {
                    if (!prefs.isWebDavConfigured()) {
                        throw new Exception("尚未設定 PikPak WebDAV 帳號／密碼／Token（三者皆必填）");
                    }
                    webdav = new WebDavClient(prefs.getWebDavEndpoint(),
                        prefs.getWebDavUser(), prefs.getWebDavPassword(),
                        prefs.getWebDavToken(), prefs.getWebDavRoot());
                }
                // fix8: leftover .part report lines go to the
                // app sync log (同步紀錄) for LOG diagnosis.
                final Listener logListener = listener;
                webdav.setLogListener(logListener == null ? null
                    : new WebDavClient.LogListener() {
                        @Override public void onLog(String line) {
                            logListener.onLog(line);
                        }
                    });
                webdav.ensureFolderPath(driveName);
                if (listener != null) listener.onLog("同步資料夾 → PikPak「"
                    + prefs.getWebDavRoot() + "/" + driveName + "」");
            } else {
                String cachedId = m.optString("driveId", "");
                mappingRootDriveId = cachedId.length() > 0
                    ? cachedId : drive.ensureFolderPath("root", driveName);
                if (!mappingRootDriveId.equals(cachedId)) {
                    prefs.updateMappingDriveId(mappingId, mappingRootDriveId);
                }
                if (listener != null) listener.onLog("同步資料夾 → Google Drive「" + driveName + "」");
                folderIdCache.clear();
                folderIdCache.put("", mappingRootDriveId);
            }
            String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
            walk(rootDocId, "", summary, listener);
            saveState();
        }
        prefs.setLastSyncMs(System.currentTimeMillis());
        prefs.setLastSyncSummary(summary.toString());
        if (listener != null) listener.onDone(summary);
        return summary;
    }

    private void walk(String parentDocId, String relDir, Summary summary, Listener listener) throws Exception {
        ContentResolver cr = ctx.getContentResolver();
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        Cursor cursor = cr.query(childrenUri, new String[]{
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        }, null, null, null);
        if (cursor == null) throw new Exception("無法列出資料夾內容：" + relDir);
        try {
            while (cursor.moveToNext()) {
                String docId = cursor.getString(0);
                String name = cursor.getString(1);
                String mime = cursor.getString(2);
                if (name == null || docId == null) continue;
                String rel = relDir.length() == 0 ? name : relDir + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(docId, rel, summary, listener);
                } else {
                    long size = cursor.isNull(3) ? -1 : cursor.getLong(3);
                    long mtime = cursor.isNull(4) ? 0 : cursor.getLong(4);
                    summary.scanned++;
                    try {
                        syncFile(docId, name, mime, size, mtime, rel, relDir, summary, listener);
                    } catch (Exception e) {
                        summary.failed++;
                        if (listener != null) listener.onLog("失敗 " + rel + "：" + e.getMessage());
                    }
                }
            }
        } finally {
            cursor.close();
        }
    }

    private void syncFile(String docId, String name, String mime, long size, long mtime,
                          String rel, String relDir, Summary summary, final Listener listener) throws Exception {
        if ("webdav".equals(mappingDest)) {
            syncFileWebDav(docId, name, size, mtime, rel, relDir, summary, listener);
            return;
        }
        final Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        String stateKey = mappingId + "|" + rel;
        JSONObject prev = state.optJSONObject(stateKey);
        String prevDriveId = prev != null ? prev.optString("driveId", "") : "";
        if (prev != null && prev.optLong("size", -2) == size && prev.optLong("mtime", -1) == mtime
                && prevDriveId.length() > 0) {
            summary.skipped++;
            return;
        }
        String md5 = md5Of(docUri);
        if (prev != null && md5.equals(prev.optString("md5", "")) && prevDriveId.length() > 0) {
            prev.put("mtime", mtime);
            state.put(stateKey, prev);
            summary.skipped++;
            return;
        }
        String parentId = ensureRemoteFolder(relDir);
        // Dedupe (r3): adopt a same-name Drive file whose content already
        // matches (another phone / reinstall), instead of duplicating it.
        if (prevDriveId.length() == 0) {
            JSONObject existing = drive.findFileInFolder(parentId, name);
            if (existing != null) {
                String existingId = existing.optString("id", "");
                if (md5.equals(existing.optString("md5Checksum", ""))) {
                    JSONObject entry = new JSONObject();
                    entry.put("size", size);
                    entry.put("mtime", mtime);
                    entry.put("md5", md5);
                    entry.put("driveId", existingId);
                    state.put(stateKey, entry);
                    summary.skipped++;
                    if (listener != null) listener.onLog("已在雲端 " + rel);
                    return;
                }
                prevDriveId = existingId;
            }
        }
        String driveId;
        boolean isUpdate = prevDriveId.length() > 0;
        if (size >= 0) {
            // Resumable chunked upload (r4).
            final String logRel = rel;
            driveId = drive.uploadResumable(stateKey, parentId, prevDriveId, name, mime,
                size, mtime,
                new DriveClient.StreamFactory() {
                    @Override public InputStream openAt(long offset) throws Exception {
                        return openAtOffset(docUri, offset);
                    }
                },
                new DriveClient.ProgressListener() {
                    private int lastPct = -10;
                    @Override public void onProgress(long sent, long total) {
                        if (listener == null || total < 16 * 1024 * 1024) return;
                        int pct = (int) (sent * 100 / total);
                        if (pct >= lastPct + 10 || sent == total) {
                            lastPct = pct;
                            listener.onLog("上傳中 " + logRel + " " + pct + "%");
                        }
                    }
                });
        } else {
            // Size unknown from provider: fall back to one-shot upload.
            InputStream in = ctx.getContentResolver().openInputStream(docUri);
            if (in == null) throw new Exception("無法讀取檔案");
            try {
                if (isUpdate) {
                    drive.updateMedia(prevDriveId, mime, in);
                    driveId = prevDriveId;
                } else {
                    driveId = drive.uploadNew(parentId, name, mime, in, -1);
                }
            } finally {
                in.close();
            }
        }
        if (isUpdate) {
            summary.updated++;
            if (listener != null) listener.onLog("更新 " + rel);
        } else {
            summary.uploaded++;
            if (listener != null) listener.onLog("上傳 " + rel);
        }
        JSONObject entry = new JSONObject();
        entry.put("size", size);
        entry.put("mtime", mtime);
        entry.put("md5", md5);
        entry.put("driveId", driveId);
        state.put(stateKey, entry);
    }

    /**
     * r13: one file to PikPak WebDAV. Same backup semantics as Drive:
     * local deletions never propagate; unchanged files are skipped by
     * size+mtime, then MD5, against local state. With no local state, an
     * existing remote file of the same size is adopted (WebDAV offers no
     * content checksum to do better); a different size is overwritten.
     * r13-fix8: WebDavClient retries transient failures and re-uploads
     * on post-upload size mismatch; a leftover .part is reported and
     * re-uploaded whole (PikPak upload resume measured unsupported,
     * Content-Range PUT 501 on 2026-12-24). A file that
     * still fails is isolated by walk()'s per-file catch and its state
     * is not recorded, so the next scheduled run retries it.
     */
    private void syncFileWebDav(String docId, String name, long size, long mtime,
                                String rel, String relDir, Summary summary,
                                final Listener listener) throws Exception {
        final Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        String stateKey = mappingId + "|webdav|" + rel;
        JSONObject prev = state.optJSONObject(stateKey);
        if (prev != null && prev.optLong("size", -2) == size
                && prev.optLong("mtime", -1) == mtime) {
            summary.skipped++;
            return;
        }
        String md5 = md5Of(docUri);
        if (prev != null && md5.equals(prev.optString("md5", ""))) {
            prev.put("mtime", mtime);
            state.put(stateKey, prev);
            summary.skipped++;
            return;
        }
        String remoteRel = mappingRemoteName + "/" + rel;
        boolean isUpdate = prev != null;
        if (prev == null) {
            WebDavClient.Stat existing = webdav.stat(remoteRel);
            if (existing != null && !existing.collection) {
                if (existing.size == size && size >= 0) {
                    JSONObject entry = new JSONObject();
                    entry.put("size", size);
                    entry.put("mtime", mtime);
                    entry.put("md5", md5);
                    entry.put("webdavPath", remoteRel);
                    state.put(stateKey, entry);
                    summary.skipped++;
                    if (listener != null) listener.onLog("已在 PikPak（大小相同，採用） " + rel);
                    return;
                }
                isUpdate = true;
            }
        }
        final String logRel = rel;
        webdav.upload(remoteRel, size,
            new WebDavClient.StreamFactory() {
                @Override public InputStream open() throws Exception {
                    return ctx.getContentResolver().openInputStream(docUri);
                }
            },
            new WebDavClient.ProgressListener() {
                private int lastPct = -10;
                @Override public void onProgress(long sent, long total) {
                    if (listener == null || total < 16 * 1024 * 1024) return;
                    int pct = (int) (sent * 100 / total);
                    if (pct >= lastPct + 10 || sent == total) {
                        lastPct = pct;
                        listener.onLog("上傳中 " + logRel + " " + pct + "%");
                    }
                }
            });
        if (isUpdate) {
            summary.updated++;
            if (listener != null) listener.onLog("更新 " + rel);
        } else {
            summary.uploaded++;
            if (listener != null) listener.onLog("上傳 " + rel);
        }
        JSONObject entry = new JSONObject();
        entry.put("size", size);
        entry.put("mtime", mtime);
        entry.put("md5", md5);
        entry.put("webdavPath", remoteRel);
        state.put(stateKey, entry);
    }

    /** Opens the document stream positioned at offset (skip, then read-discard). */
    private InputStream openAtOffset(Uri uri, long offset) throws Exception {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) return null;
        long remaining = offset;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                byte[] buf = new byte[65536];
                int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                if (n < 0) { in.close(); throw new Exception("檔案長度不足以跳至 offset"); }
                skipped = n;
            }
            remaining -= skipped;
        }
        return in;
    }

    private String ensureRemoteFolder(String relDir) throws Exception {
        String cached = folderIdCache.get(relDir);
        if (cached != null) return cached;
        String id = drive.ensureFolderPath(mappingRootDriveId, relDir);
        folderIdCache.put(relDir, id);
        return id;
    }

    private String md5Of(Uri uri) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("無法讀取檔案（MD5）");
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        byte[] digest = md.digest();
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    private File stateFile() { return new File(ctx.getFilesDir(), "sync_state.json"); }

    private void loadState() throws Exception {
        File f = stateFile();
        if (!f.exists()) { state = new JSONObject(); return; }
        FileInputStream in = new FileInputStream(f);
        try { state = new JSONObject(DriveClient.readAll(in)); } finally { in.close(); }
        // Legacy r3 state keys had no mapping prefix; leave them orphaned
        // (dedupe check will re-adopt the Drive files without re-upload).
    }

    private void saveState() throws Exception {
        // r10 hardening: merge this run's entries over the on-disk state
        // instead of blindly overwriting it, so a state file written by
        // anything else in the meantime is never silently rolled back.
        JSONObject merged = new JSONObject();
        File f = stateFile();
        if (f.exists()) {
            FileInputStream in = new FileInputStream(f);
            try { merged = new JSONObject(DriveClient.readAll(in)); } finally { in.close(); }
        }
        Iterator<String> keys = state.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            merged.put(k, state.get(k));
        }
        FileOutputStream out = new FileOutputStream(stateFile());
        try { out.write(merged.toString().getBytes("UTF-8")); } finally { out.close(); }
    }
}

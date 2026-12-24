package com.drivebackup.app;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

public class Prefs {
    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getSharedPreferences("drivebackup", Context.MODE_PRIVATE);
    }

    public String getClientId() { return sp.getString("client_id", ""); }
    public void setClientId(String v) { sp.edit().putString("client_id", v).apply(); }

    // Legacy single-mapping fields (pre-r4); kept for migration.
    public String getSourceTreeUri() { return sp.getString("source_tree_uri", ""); }
    public void setSourceTreeUri(String v) { sp.edit().putString("source_tree_uri", v).apply(); }
    public String getDriveFolderId() { return sp.getString("drive_folder_id", ""); }
    public void setDriveFolderId(String v) { sp.edit().putString("drive_folder_id", v).apply(); }
    public String getDriveFolderName() { return sp.getString("drive_folder_name", ""); }
    public void setDriveFolderName(String v) { sp.edit().putString("drive_folder_name", v).apply(); }

    /**
     * r4 multi-folder mappings: JSONArray of
     * {id, treeUri, driveName, driveId}. driveId is a cache resolved at sync.
     * r13 adds {dest}: "drive" (default when absent, legacy mappings) or
     * "webdav" (PikPak WebDAV; driveName is then the remote folder name
     * under the WebDAV root). The same local folder may be added twice,
     * once per destination, for dual backup.
     * Migrates the legacy single mapping on first read.
     */
    public JSONArray getMappings() {
        String raw = sp.getString("mappings", "");
        if (raw.length() > 0) {
            try { return new JSONArray(raw); } catch (Exception e) { return new JSONArray(); }
        }
        JSONArray arr = new JSONArray();
        String legacyTree = getSourceTreeUri();
        String legacyName = getDriveFolderName();
        if (legacyTree.length() > 0 && legacyName.length() > 0) {
            try {
                JSONObject m = new JSONObject();
                m.put("id", "m1");
                m.put("treeUri", legacyTree);
                m.put("driveName", legacyName);
                m.put("driveId", getDriveFolderId());
                arr.put(m);
                setMappings(arr);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    public void setMappings(JSONArray arr) {
        sp.edit().putString("mappings", arr.toString()).apply();
    }

    /** Adds a mapping; returns its generated id. */
    public String addMapping(String treeUri, String driveName) {
        return addMapping(treeUri, driveName, "drive");
    }

    /** r13: adds a mapping with an explicit destination ("drive"/"webdav"). */
    public String addMapping(String treeUri, String driveName, String dest) {
        JSONArray arr = getMappings();
        String id = "m" + System.currentTimeMillis();
        try {
            JSONObject m = new JSONObject();
            m.put("id", id);
            m.put("treeUri", treeUri);
            m.put("driveName", driveName);
            m.put("driveId", "");
            m.put("dest", "webdav".equals(dest) ? "webdav" : "drive");
            arr.put(m);
            setMappings(arr);
        } catch (Exception ignored) { }
        return id;
    }

    /** r13: true when any mapping targets the given destination. */
    public boolean hasDest(String dest) {
        JSONArray arr = getMappings();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m == null) continue;
            String d = m.optString("dest", "drive");
            if (dest.equals(d)) return true;
        }
        return false;
    }

    public void removeMapping(String id) {
        JSONArray arr = getMappings();
        JSONArray kept = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m != null && !id.equals(m.optString("id"))) kept.put(m);
        }
        setMappings(kept);
    }

    public void updateMappingDriveId(String id, String driveId) {
        JSONArray arr = getMappings();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m != null && id.equals(m.optString("id"))) {
                try { m.put("driveId", driveId); } catch (Exception ignored) { }
            }
        }
        setMappings(arr);
    }

    // Secrets (tokens, PKCE verifier) are stored Keystore-encrypted.
    // Legacy plaintext values are migrated to encrypted form on first read.
    private String getSecret(String key) {
        String v = sp.getString(key, "");
        if (v == null || v.isEmpty()) return "";
        if (SecureStore.isEncrypted(v)) {
            String plain = SecureStore.decrypt(v);
            if (plain == null) { sp.edit().remove(key).apply(); return ""; } // key invalidated -> re-login
            return plain;
        }
        putSecret(key, v); // migrate plaintext -> encrypted
        return v;
    }

    private void putSecret(String key, String value) {
        if (value == null || value.isEmpty()) { sp.edit().remove(key).apply(); return; }
        String enc = SecureStore.encrypt(value);
        sp.edit().putString(key, enc != null ? enc : value).apply();
    }

    public String getAccessToken() { return getSecret("access_token"); }
    public void setAccessToken(String v) { putSecret("access_token", v); }

    public String getRefreshToken() { return getSecret("refresh_token"); }
    public void setRefreshToken(String v) { putSecret("refresh_token", v); }

    public long getTokenExpiryMs() { return sp.getLong("token_expiry", 0); }
    public void setTokenExpiryMs(long v) { sp.edit().putLong("token_expiry", v).apply(); }

    public String getAccountEmail() { return sp.getString("account_email", ""); }
    public void setAccountEmail(String v) { sp.edit().putString("account_email", v).apply(); }

    public boolean isAutoSync() { return sp.getBoolean("auto_sync", true); }
    public void setAutoSync(boolean v) { sp.edit().putBoolean("auto_sync", v).apply(); }

    public long getLastSyncMs() { return sp.getLong("last_sync", 0); }
    public void setLastSyncMs(long v) { sp.edit().putLong("last_sync", v).apply(); }

    public String getLastSyncSummary() { return sp.getString("last_sync_summary", ""); }
    public void setLastSyncSummary(String v) { sp.edit().putString("last_sync_summary", v).apply(); }

    // r12: every sync attempt (scheduled or manual, success, failure or
    // skip) is recorded so a stalled backup is visible on the main screen
    // instead of failing silently. last_result is a short human-readable
    // outcome: "成功：…", "失敗：…" or "跳過：…".
    public long getLastAttemptMs() { return sp.getLong("last_attempt_ms", 0); }
    public String getLastResult() { return sp.getString("last_result", ""); }
    public void recordAttempt(String result) {
        sp.edit()
            .putLong("last_attempt_ms", System.currentTimeMillis())
            .putString("last_result", result == null ? "" : result)
            .apply();
    }

    public boolean isSectionOpen(String id, boolean defaultOpen) { return sp.getBoolean("ui_section_" + id, defaultOpen); }
    public void setSectionOpen(String id, boolean open) { sp.edit().putBoolean("ui_section_" + id, open).apply(); }

    public long getLastBootRescheduleMs() { return sp.getLong("last_boot_reschedule", 0); }
    public void setLastBootRescheduleMs(long v) { sp.edit().putLong("last_boot_reschedule", v).apply(); }

    public String getPkceVerifier() { return getSecret("pkce_verifier"); }
    public void setPkceVerifier(String v) { putSecret("pkce_verifier", v); }

    // r13: PikPak WebDAV login. Endpoint/user/root are plain prefs;
    // password and token are Keystore-encrypted secrets like the OAuth
    // tokens above. They are entered in the app dialog only and are
    // never written to logs.
    public static final String WEBDAV_DEFAULT_ENDPOINT = "https://dav.pikpak.ai/";
    public static final String WEBDAV_DEFAULT_ROOT = "Backup";

    public String getWebDavEndpoint() {
        String v = sp.getString("webdav_endpoint", "");
        return v == null || v.length() == 0 ? WEBDAV_DEFAULT_ENDPOINT : v;
    }
    public void setWebDavEndpoint(String v) { sp.edit().putString("webdav_endpoint", v).apply(); }

    public String getWebDavUser() { return sp.getString("webdav_user", ""); }
    public void setWebDavUser(String v) { sp.edit().putString("webdav_user", v).apply(); }

    public String getWebDavRoot() {
        String v = sp.getString("webdav_root", "");
        return v == null || v.length() == 0 ? WEBDAV_DEFAULT_ROOT : v;
    }
    public void setWebDavRoot(String v) { sp.edit().putString("webdav_root", v).apply(); }

    public String getWebDavPassword() { return getSecret("webdav_password"); }
    public void setWebDavPassword(String v) { putSecret("webdav_password", v); }

    public String getWebDavToken() { return getSecret("webdav_token"); }
    public void setWebDavToken(String v) { putSecret("webdav_token", v); }

    /** True when account, password and token are all present (all three
     *  are required together). Single credential set, single user. */
    public boolean isWebDavConfigured() {
        return getWebDavUser().length() > 0
            && getWebDavPassword().length() > 0
            && getWebDavToken().length() > 0;
    }
}

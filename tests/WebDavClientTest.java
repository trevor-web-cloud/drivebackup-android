import com.drivebackup.app.Prefs;
import com.drivebackup.app.WebDavClient;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Desktop harness: WebDavClient against tests/mock_webdav.py. */
public class WebDavClientTest {
    static int pass = 0, fail = 0;
    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (ok) pass++; else fail++;
    }
    interface Body { void run() throws Exception; }
    static void expectOk(String name, Body b) {
        try { b.run(); check(name, true); }
        catch (Exception e) { check(name + " (" + e.getMessage() + ")", false); }
    }

    static String fetch(String url) throws Exception {
        java.io.InputStream in = new java.net.URL(url).openStream();
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        } finally { in.close(); }
    }


    // r13-fix8 helpers: raw PUT (seed a leftover .part) and raw GET
    // (verify final bytes), Basic alice:secret like the client.
    static void rawPut(String url, byte[] body) throws Exception {
        java.net.HttpURLConnection c =
            (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setRequestProperty("Authorization", "Basic "
            + java.util.Base64.getEncoder().encodeToString(
                "alice:secret".getBytes(StandardCharsets.UTF_8)));
        c.setFixedLengthStreamingMode(body.length);
        java.io.OutputStream os = c.getOutputStream();
        os.write(body);
        os.close();
        if (c.getResponseCode() >= 300)
            throw new Exception("rawPut HTTP " + c.getResponseCode());
    }

    static byte[] rawGet(String url) throws Exception {
        java.net.HttpURLConnection c =
            (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setRequestProperty("Authorization", "Basic "
            + java.util.Base64.getEncoder().encodeToString(
                "alice:secret".getBytes(StandardCharsets.UTF_8)));
        java.io.InputStream in = c.getInputStream();
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally { in.close(); }
    }

    static WebDavClient fastClient(String endpoint) {
        WebDavClient c = new WebDavClient(endpoint, "alice", "secret", "goodtoken", "Backup");
        c.retryDelaysMs = new long[]{10, 10, 10};
        return c;
    }

    // fix8: capture leftover .part diagnostic lines (sync-log content).
    static WebDavClient loggingClient(String endpoint,
                                       final java.util.List<String> logs) {
        WebDavClient c = fastClient(endpoint);
        c.setLogListener(new WebDavClient.LogListener() {
            public void onLog(String line) { logs.add(line); }
        });
        return c;
    }

    static boolean logHas(java.util.List<String> logs, String... parts) {
        for (String line : logs) {
            boolean all = true;
            for (String p : parts) if (!line.contains(p)) all = false;
            if (all) return true;
        }
        return false;
    }

    static byte[] pattern(int len, int seed) {
        byte[] b = new byte[len];
        for (int i = 0; i < len; i++) b[i] = (byte) ((i * 31 + seed) % 251);
        return b;
    }

    public static void main(String[] args) throws Exception {
        // r13-fix4: remote-name validation (pure function in Prefs).
        check("rename validation accepts plain name",
            Prefs.validateRemoteName("手機備份") == null);
        check("rename validation trims surrounding spaces",
            Prefs.validateRemoteName("  DCIM  ") == null);
        check("rename validation rejects empty/blank/null",
            Prefs.validateRemoteName("") != null
                && Prefs.validateRemoteName("   ") != null
                && Prefs.validateRemoteName(null) != null);
        check("rename validation rejects slash",
            Prefs.validateRemoteName("Backup/DCIM") != null);

        // r13-fix5: destination checkbox expansion (pure function).
        String[] both = Prefs.expandDestinations(true, true);
        check("destinations both checked -> drive+webdav",
            both.length == 2 && "drive".equals(both[0]) && "webdav".equals(both[1]));
        String[] driveOnly = Prefs.expandDestinations(true, false);
        check("destinations drive only -> 1 group",
            driveOnly.length == 1 && "drive".equals(driveOnly[0]));
        String[] webdavOnly = Prefs.expandDestinations(false, true);
        check("destinations webdav only -> 1 group",
            webdavOnly.length == 1 && "webdav".equals(webdavOnly[0]));
        check("destinations none checked -> empty (UI rejects)",
            Prefs.expandDestinations(false, false).length == 0);

        String endpoint = "http://127.0.0.1:" + args[0] + "/";
        final byte[] payload = "hello webdav 中文內容".getBytes(StandardCharsets.UTF_8);

        final WebDavClient basic = new WebDavClient(endpoint, "alice", "secret", "goodtoken", "Backup");
        expectOk("testConnection root-missing fallback", new Body() {
            public void run() throws Exception {
                WebDavClient.TestResult tr = basic.testConnection();
                if (tr.rootExists) throw new Exception("root should not exist yet");
            }
        });
        expectOk("ensureFolderPath chain", new Body() {
            public void run() throws Exception { basic.ensureFolderPath("手機備份/相機"); }
        });
        expectOk("ensureFolderPath idempotent (405)", new Body() {
            public void run() throws Exception {
                new WebDavClient(endpoint, "alice", "secret", "goodtoken", "Backup")
                    .ensureFolderPath("手機備份/相機");
            }
        });
        expectOk("upload Chinese name + MOVE rename + size verify", new Body() {
            public void run() throws Exception {
                basic.upload("手機備份/相機/照片 1.jpg", payload.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload); }
                    }, null);
                WebDavClient.Stat st = basic.stat("手機備份/相機/照片 1.jpg");
                if (st == null || st.size != payload.length || st.collection)
                    throw new Exception("stat mismatch");
                if (basic.stat("手機備份/相機/不存在.jpg") != null)
                    throw new Exception("missing file should stat null");
            }
        });
        expectOk("testConnection root exists", new Body() {
            public void run() throws Exception {
                if (!basic.testConnection().rootExists) throw new Exception("root missing");
            }
        });
        check("basic mode (rclone-proven) verified and remembered",
            "basic".equals(basic.getVerifiedAuthMode()));
        // Wrong password + good token: basic 401 -> basic-token 401 -> bearer ok.
        final WebDavClient bearer = new WebDavClient(endpoint, "alice", "wrong", "goodtoken", "Backup");
        expectOk("basic+basic-token 401 then bearer succeeds (stat)", new Body() {
            public void run() throws Exception {
                WebDavClient.Stat st = bearer.stat("手機備份/相機/照片 1.jpg");
                if (st == null || st.size != payload.length) throw new Exception("bearer stat failed");
            }
        });
        expectOk("bearer mode remembered for upload", new Body() {
            public void run() throws Exception {
                bearer.upload("手機備份/token 上傳.txt", payload.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload); }
                    }, null);
            }
        });
        // basiconly account: basic is tried first (r13-fix3) and succeeds
        // without ever sending combined (gateway would 400 it).
        fetch(endpoint + "__reset__");
        final WebDavClient basicOnly = new WebDavClient(endpoint, "basiconly", "secret", "goodtoken", "Backup");
        expectOk("basic first succeeds, combined never sent", new Body() {
            public void run() throws Exception {
                if (basicOnly.stat("手機備份") == null) throw new Exception("stat failed");
                if (!"basic".equals(basicOnly.getVerifiedAuthMode()))
                    throw new Exception("mode=" + basicOnly.getVerifiedAuthMode());
            }
        });
        expectOk("mode memory: second request stays basic, combined=0", new Body() {
            public void run() throws Exception {
                basicOnly.stat("手機備份");
                String stats = fetch(endpoint + "__stats__");
                if (!stats.contains("combined=0"))
                    throw new Exception("stats=" + stats);
            }
        });
        // gw400: gateway would answer combined with 400 (r13-fix1 device
        // failure); basic-first order must succeed without combined.
        fetch(endpoint + "__reset__");
        final WebDavClient gw = new WebDavClient(endpoint, "gw400", "secret", "goodtoken", "Backup");
        expectOk("gw400 account succeeds via basic first (testConnection)", new Body() {
            public void run() throws Exception {
                WebDavClient.TestResult tr = gw.testConnection();
                if (!"basic".equals(tr.authMode))
                    throw new Exception("mode=" + tr.authMode + " msg=" + tr.message);
            }
        });
        expectOk("gw400 mode memory: combined never sent", new Body() {
            public void run() throws Exception {
                gw.stat("手機備份");
                String stats = fetch(endpoint + "__stats__");
                if (!stats.contains("combined=0"))
                    throw new Exception("stats=" + stats);
            }
        });
        // Swapped fields: real WebDAV password sits in the token field.
        // basic (tokpass:wrong) 401 -> basic-token (tokpass:goodtoken) ok.
        final WebDavClient tokpass = new WebDavClient(endpoint, "tokpass", "wrong", "goodtoken", "Backup");
        expectOk("basic 401 then basic-token succeeds (swapped fields)", new Body() {
            public void run() throws Exception {
                WebDavClient.TestResult tr = tokpass.testConnection();
                if (!"basic-token".equals(tr.authMode))
                    throw new Exception("mode=" + tr.authMode + " msg=" + tr.message);
            }
        });
        // Wrong password, no token: must fail with 401.
        final WebDavClient bad = new WebDavClient(endpoint, "alice", "wrong", "", "Backup");
        boolean rejected = false;
        try { bad.testConnection(); }
        catch (WebDavClient.WebDavException e) { rejected = e.httpCode == 401; }
        check("wrong password rejected 401", rejected);
        // Wrong password + wrong token: must fail, no credential leak in message.
        final WebDavClient bad2 = new WebDavClient(endpoint, "alice", "wrong", "badtoken", "Backup");
        boolean rejected2 = false, leaked = false, summary = false;
        try { bad2.testConnection(); }
        catch (WebDavClient.WebDavException e) {
            rejected2 = e.httpCode == 401;
            leaked = e.getMessage().contains("wrong") || e.getMessage().contains("badtoken");
            summary = e.getMessage().contains("basic=401 basic-token=401 bearer=401 combined=401");
        }
        check("wrong password+token rejected 401", rejected2);
        check("failure message carries per-mode status summary", summary);
        check("exception message contains no credentials", !leaked);

        // r13-fix6: delete-login key lists must cover every stored
        // login key, must not overlap, and must not swallow app
        // config (client_id) or backup groups (mappings).
        java.util.Set<String> gk = new java.util.HashSet<String>(
            java.util.Arrays.asList(Prefs.GOOGLE_LOGIN_KEYS));
        java.util.Set<String> wk = new java.util.HashSet<String>(
            java.util.Arrays.asList(Prefs.WEBDAV_LOGIN_KEYS));
        check("google login keys cover tokens/email/pkce/cache",
            gk.containsAll(java.util.Arrays.asList("access_token", "refresh_token",
                "token_expiry", "account_email", "pkce_verifier", "drive_folder_id"))
            && gk.size() == Prefs.GOOGLE_LOGIN_KEYS.length);
        check("webdav login keys cover endpoint/user/password/token/root",
            wk.containsAll(java.util.Arrays.asList("webdav_endpoint", "webdav_user",
                "webdav_password", "webdav_token", "webdav_root"))
            && wk.size() == Prefs.WEBDAV_LOGIN_KEYS.length);
        java.util.Set<String> overlap = new java.util.HashSet<String>(gk);
        overlap.retainAll(wk);
        check("login key lists do not overlap", overlap.isEmpty());
        check("login key lists keep client_id and mappings",
            !gk.contains("client_id") && !wk.contains("client_id")
            && !gk.contains("mappings") && !wk.contains("mappings"));


        // ===== r13-fix8 hardening =====
        final String ep = endpoint;
        // Item 2: folder misjudgement, both malformations.
        expectOk("fix8 folder: href no slash + collection element -> collection", new Body() {
            public void run() throws Exception {
                WebDavClient.Stat st = fastClient(ep).stat("手機備份");
                if (st == null || !st.collection) throw new Exception("not collection");
            }
        });
        expectOk("fix8 folder: href slash, no collection, has length -> collection", new Body() {
            public void run() throws Exception {
                WebDavClient.Stat st = fastClient(ep).stat("fakefile");
                if (st == null || !st.collection)
                    throw new Exception("PikPak-style folder misjudged as file");
            }
        });
        // Item 1: retry on 5xx, then success.
        fetch(endpoint + "__reset__");
        fetch(endpoint + "__fail_next__?n=2&code=503");
        expectOk("fix8 retry: 503 twice then success", new Body() {
            public void run() throws Exception {
                if (fastClient(ep).stat("手機備份") == null)
                    throw new Exception("stat failed after retries");
            }
        });
        // Item 1: retry exhausted -> error surfaces (batch isolation
        // is SyncEngine's per-file catch; state not recorded there).
        fetch(endpoint + "__fail_next__?n=10&code=503");
        boolean exhausted = false;
        try { fastClient(ep).stat("手機備份"); }
        catch (WebDavClient.WebDavException e) { exhausted = e.httpCode == 503; }
        check("fix8 retry exhausted surfaces HTTP 503", exhausted);
        fetch(endpoint + "__reset__");
        // Item 1: dropped connection retried.
        fetch(endpoint + "__drop_next__?n=1");
        expectOk("fix8 retry: dropped connection then success", new Body() {
            public void run() throws Exception {
                if (fastClient(ep).stat("手機備份") == null)
                    throw new Exception("stat failed after drop");
            }
        });
        // Item 3: truncated first PUT -> size mismatch -> re-upload.
        final byte[] payload3 = pattern(1000, 7);
        fetch(endpoint + "__truncate_next_put__");
        expectOk("fix8 verify: truncated upload re-uploaded whole", new Body() {
            public void run() throws Exception {
                fastClient(ep).upload("verify.bin", payload3.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload3); }
                    }, null);
                byte[] got = rawGet(ep + "Backup/verify.bin");
                if (!java.util.Arrays.equals(got, payload3))
                    throw new Exception("final bytes differ, len=" + got.length);
            }
        });
        // Item 4a: leftover .part smaller than local file -> whole
        // re-upload, never a Range probe / Content-Range PUT (PikPak
        // upload resume measured unsupported 2026-12-24: 501), with
        // one sync-log line.
        final byte[] payload4 = pattern(1000, 13);
        fetch(endpoint + "__reset__");
        rawPut(endpoint + "Backup/leftover.bin.part",
            java.util.Arrays.copyOf(payload4, 400));
        final java.util.List<String> logsLeft = new java.util.ArrayList<String>();
        expectOk("fix8 leftover .part -> full upload, no Content-Range, bytes exact", new Body() {
            public void run() throws Exception {
                loggingClient(ep, logsLeft).upload("leftover.bin", payload4.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload4); }
                    }, null);
                byte[] got = rawGet(ep + "Backup/leftover.bin");
                if (!java.util.Arrays.equals(got, payload4))
                    throw new Exception("full-upload bytes differ, len=" + got.length);
                String stats = fetch(ep + "__stats__");
                if (!stats.contains("crange_puts=0"))
                    throw new Exception("Content-Range must not be sent, stats=" + stats);
            }
        });
        check("fix8 log: leftover line carries file+size+whole-reupload+501",
            logHas(logsLeft, "殘留暫存檔", "leftover.bin", "400 bytes",
                "整檔重傳", "501"));
        // Item 4b: stale .part larger than local file -> full
        // overwrite, same log line with its size.
        fetch(endpoint + "__reset__");
        rawPut(endpoint + "Backup/stale.bin.part", pattern(1500, 99));
        final java.util.List<String> logsStale = new java.util.ArrayList<String>();
        expectOk("fix8 leftover: oversized stale .part overwritten whole", new Body() {
            public void run() throws Exception {
                loggingClient(ep, logsStale).upload("stale.bin", payload4.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload4); }
                    }, null);
                byte[] got = rawGet(ep + "Backup/stale.bin");
                if (!java.util.Arrays.equals(got, payload4))
                    throw new Exception("bytes differ, len=" + got.length);
            }
        });
        check("fix8 log: oversized leftover line carries size+whole-reupload",
            logHas(logsStale, "殘留暫存檔", "stale.bin", "1500 bytes",
                "整檔重傳"));
        // Item 4c: no leftover .part -> no log line (normal uploads
        // stay quiet).
        fetch(endpoint + "__reset__");
        final java.util.List<String> logsClean = new java.util.ArrayList<String>();
        expectOk("fix8 leftover: clean upload bytes exact", new Body() {
            public void run() throws Exception {
                loggingClient(ep, logsClean).upload("clean.bin", payload4.length,
                    new WebDavClient.StreamFactory() {
                        public InputStream open() { return new ByteArrayInputStream(payload4); }
                    }, null);
                byte[] got = rawGet(ep + "Backup/clean.bin");
                if (!java.util.Arrays.equals(got, payload4))
                    throw new Exception("bytes differ, len=" + got.length);
            }
        });
        check("fix8 log: no leftover line on clean upload",
            !logHas(logsClean, "殘留暫存檔"));
        fetch(endpoint + "__reset__");

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }
}

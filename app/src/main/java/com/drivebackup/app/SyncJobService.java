package com.drivebackup.app;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;

public class SyncJobService extends JobService {
    private volatile boolean cancelled = false;

    @Override
    public boolean onStartJob(final JobParameters params) {
        cancelled = false;
        new Thread(new Runnable() {
            @Override public void run() {
                boolean needsReschedule = false;
                try {
                    Prefs prefs = new Prefs(SyncJobService.this);
                    // r12: record every scheduled attempt and its outcome;
                    // silent returns hid a 19-day stall from the user.
                    if (!prefs.isAutoSync()) {
                        prefs.recordAttempt("跳過：自動同步已關閉");
                        jobFinished(params, false);
                        return;
                    }
                    if (!isOnWifi()) {
                        prefs.recordAttempt("跳過：非 Wi-Fi");
                        jobFinished(params, false);
                        return;
                    }
                    if (prefs.getMappings().length() == 0) {
                        prefs.recordAttempt("跳過：尚未新增備份資料夾");
                        jobFinished(params, false);
                        return;
                    }
                    // r13: login precondition depends on destinations;
                    // a pure-WebDAV setup never needs Google sign-in.
                    if (prefs.hasDest("drive") && prefs.getRefreshToken().length() == 0) {
                        prefs.recordAttempt("跳過：尚未登入 Google");
                        jobFinished(params, false);
                        return;
                    }
                    if (prefs.hasDest("webdav") && !prefs.isWebDavConfigured()) {
                        prefs.recordAttempt("跳過：尚未設定 PikPak WebDAV 帳號／密碼／Token");
                        jobFinished(params, false);
                        return;
                    }
                    new SyncEngine(SyncJobService.this).sync(null);
                } catch (SyncEngine.AlreadyRunningException e) {
                    // Another sync (manual or scheduled) is already doing
                    // the work; skipping is success, not a failure. Record
                    // the held duration so a hung run stays visible.
                    new Prefs(SyncJobService.this).recordAttempt(
                        "跳過：已有同步進行中（該輪已執行 "
                        + (e.heldMs / 60000) + " 分鐘）");
                    needsReschedule = false;
                } catch (Exception e) {
                    needsReschedule = true;
                }
                if (!cancelled) jobFinished(params, needsReschedule);
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        cancelled = true;
        return true;
    }

    private boolean isOnWifi() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network net = cm.getActiveNetwork();
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }
}

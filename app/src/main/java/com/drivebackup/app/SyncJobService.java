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
                    if (!prefs.isAutoSync()) { jobFinished(params, false); return; }
                    if (!isOnWifi()) { jobFinished(params, false); return; }
                    if (prefs.getMappings().length() == 0
                            || prefs.getRefreshToken().length() == 0) {
                        jobFinished(params, false);
                        return;
                    }
                    new SyncEngine(SyncJobService.this).sync(null);
                } catch (SyncEngine.AlreadyRunningException e) {
                    // Another sync (manual or scheduled) is already doing
                    // the work; skipping is success, not a failure.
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

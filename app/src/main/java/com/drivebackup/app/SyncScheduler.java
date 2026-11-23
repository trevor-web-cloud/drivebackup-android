package com.drivebackup.app;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

/** Auto-sync scheduling: periodic (15 min, system minimum) + one-off after boot. */
public class SyncScheduler {
    public static final int JOB_ID = 4201;
    public static final int JOB_ID_BOOT = 4202;

    public static void schedule(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        JobInfo info = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, SyncJobService.class))
            .setPeriodic(15 * 60 * 1000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setPersisted(true)
            .build();
        js.schedule(info);
    }

    /** One-off sync about a minute after boot (still Wi-Fi only). */
    public static void scheduleBootSync(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        JobInfo info = new JobInfo.Builder(JOB_ID_BOOT, new ComponentName(ctx, SyncJobService.class))
            .setMinimumLatency(60 * 1000L)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .build();
        js.schedule(info);
    }

    public static void cancel(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) {
            js.cancel(JOB_ID);
            js.cancel(JOB_ID_BOOT);
        }
    }
}

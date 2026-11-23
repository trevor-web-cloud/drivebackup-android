package com.drivebackup.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * After reboot (or an app update), re-register the periodic sync and queue
 * a one-off sync shortly after boot, so backups resume without the user
 * ever opening the app. Jobs run after first unlock (state lives in
 * credential-encrypted storage).
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        Prefs prefs = new Prefs(ctx);
        prefs.setLastBootRescheduleMs(System.currentTimeMillis());
        if (prefs.isAutoSync()) {
            SyncScheduler.schedule(ctx);
            SyncScheduler.scheduleBootSync(ctx);
        }
    }
}

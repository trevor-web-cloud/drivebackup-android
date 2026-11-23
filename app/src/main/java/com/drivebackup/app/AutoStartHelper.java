package com.drivebackup.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;

/**
 * Many OEM systems (vivo/iQOO, Xiaomi, OPPO, Huawei, ...) gate the
 * BOOT_COMPLETED broadcast behind a per-app "autostart" whitelist:
 * without it the app receives nothing after reboot until the user opens
 * it once. No app can grant this itself; the best we can do is deep-link
 * to the vendor's autostart settings page, falling back to the app-info
 * page when no known page resolves on this device.
 */
public class AutoStartHelper {

    private static final String[][] CANDIDATES = {
        // vivo / iQOO
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManagerActivity"},
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity"},
        // Xiaomi / Redmi / POCO
        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
        // OPPO / realme (ColorOS)
        {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
        {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
        // Huawei / Honor
        {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        // ASUS
        {"com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity"},
        // OnePlus
        {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
    };

    /** Returns true when a vendor autostart page was opened. */
    public static boolean openAutoStartSettings(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        for (String[] c : CANDIDATES) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(c[0], c[1]));
                intent.putExtra("packagename", ctx.getPackageName());
                intent.putExtra("packageName", ctx.getPackageName());
                if (pm.resolveActivity(intent, 0) != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(intent);
                    return true;
                }
            } catch (Exception ignored) {
                // try next candidate
            }
        }
        // Fallback: app-info page, where most systems expose the toggle nearby.
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + ctx.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
        } catch (Exception ignored) {
        }
        return false;
    }
}

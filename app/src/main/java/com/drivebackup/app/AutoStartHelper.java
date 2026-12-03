package com.drivebackup.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

/**
 * Many OEM systems (vivo/iQOO, Xiaomi, OPPO, Huawei, ...) gate the
 * BOOT_COMPLETED broadcast behind a per-app "autostart" whitelist:
 * without it the app receives nothing after reboot until the user opens
 * it once. No app can grant this itself; the best we can do is deep-link
 * to the vendor's autostart settings page, falling back to the app-info
 * page when no known page opens on this device.
 *
 * r11 fix, part 1: do NOT gate on PackageManager.resolveActivity().
 * Since Android 11, package visibility makes resolveActivity() return
 * null for vendor packages not declared in <queries>, even when the
 * activity exists and can be launched directly. On the user's vivo
 * phone every candidate was skipped that way and the button fell back
 * to the app-info page, which has no autostart toggle. Launch each
 * candidate directly instead and treat "no exception" as success; the
 * manifest also declares <queries> for the candidate packages.
 *
 * r11 fix, part 2 (same-day rebuild after on-device test): the vivo
 * SoftPermissionDetailActivity candidate was removed. It launches
 * successfully but lands on a per-app permission page, not the
 * autostart list, and its "success" stopped the chain before better
 * candidates could run. Added the documented iQOO AddWhiteListActivity
 * candidate instead. On Funtouch OS 14 the autostart list itself lives
 * under Settings > Apps > Special app access > Autostart; the vivo
 * BgStartUpManagerActivity remains the first candidate for it.
 */
public class AutoStartHelper {

    private static final String[][] CANDIDATES = {
        // vivo / iQOO
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManagerActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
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
        for (String[] c : CANDIDATES) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(c[0], c[1]));
                intent.putExtra("packagename", ctx.getPackageName());
                intent.putExtra("packageName", ctx.getPackageName());
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
                return true;
            } catch (Exception ignored) {
                // activity missing or not exported on this device: next candidate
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

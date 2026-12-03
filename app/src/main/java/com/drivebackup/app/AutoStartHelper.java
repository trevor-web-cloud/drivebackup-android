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
 * activity exists and can be launched directly. Launch each candidate
 * directly instead and treat "no exception" as success; the manifest
 * also declares <queries> for the candidate packages.
 *
 * r11 fix, part 2 (same-day rebuild): the vivo
 * SoftPermissionDetailActivity candidate was removed — it launches
 * successfully but lands on a per-app permission page, not the
 * autostart list, and its "success" stopped the chain.
 *
 * r11 fix, part 3 (diagnostic rebuild, Funtouch OS 14 / V2104): every
 * attempt is recorded in lastReport (component + exception type) so a
 * failed run is evidence, not a guess: ActivityNotFoundException means
 * the page does not exist under that name on this ROM;
 * SecurityException means it exists but is not exported to third-party
 * apps, in which case no deep link can reach it at all. Also added the
 * documented iQOO BgStartUpManager (no "Activity" suffix) candidate.
 */
public class AutoStartHelper {

    private static final String[][] CANDIDATES = {
        // vivo / iQOO
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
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

    /** Per-attempt diagnostic of the most recent openAutoStartSettings() call. */
    public static String lastReport = "";

    /** Returns true when a vendor autostart page was opened. */
    public static boolean openAutoStartSettings(Context ctx) {
        StringBuilder report = new StringBuilder();
        for (String[] c : CANDIDATES) {
            String shortName = c[1].substring(c[1].lastIndexOf('.') + 1);
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(c[0], c[1]));
                intent.putExtra("packagename", ctx.getPackageName());
                intent.putExtra("packageName", ctx.getPackageName());
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
                report.append(shortName).append("=OK");
                lastReport = report.toString();
                return true;
            } catch (Exception e) {
                report.append(shortName).append("=")
                      .append(e.getClass().getSimpleName()).append("; ");
            }
        }
        // Fallback: app-info page, where most systems expose the toggle nearby.
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + ctx.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            report.append("fallback=AppInfo");
        } catch (Exception e) {
            report.append("fallback=").append(e.getClass().getSimpleName());
        }
        lastReport = report.toString();
        return false;
    }
}

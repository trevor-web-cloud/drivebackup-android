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
 * failed run is evidence, not a guess. On-device result: every vendor
 * candidate returned ActivityNotFoundException — on this ROM the
 * vendor autostart activities do not exist under any known name; the
 * autostart list is hosted by the Settings app under Special app
 * access instead.
 *
 * r11 fix, part 4 (final experiment, user-approved): before falling
 * back to the app-info page, also try three routes to the Settings
 * app's "Special app access" list (the page that contains the
 * Autostart entry on Funtouch OS 14): the Settings$SpecialAccess
 * activity, SubSettings with the special-access fragment, and the
 * MANAGE_SPECIAL_APP_ACCESSES action. Outcomes are recorded in
 * lastReport like everything else. On-device result (final):
 * SpecialAccessActivity and the action returned
 * ActivityNotFoundException; SubSettings exists but returned
 * SecurityException (not exported). Conclusion, evidence-locked: on
 * Funtouch OS 14 (V2104) no third-party-callable deep link to the
 * autostart list exists; the button falls back to the app-info page
 * and the UI shows the manual path (Settings > Apps > Special app
 * access > Autostart). The candidate chain is kept for other brands,
 * where the documented pages do exist.
 *
 * r11 fix, part 5 (on-device harvest): an ADB probe captured on the
 * V2104 while the autostart list was in the foreground (mCurrentFocus
 * = SubSettings, fragment resumed) shows the page is the
 * ManageApplications fragment with arguments
 * {classname=com.android.settings.Settings$SelfStartListActivity}.
 * That Settings activity — named by the device itself, absent from
 * every published candidate list — is now tried first. On-device
 * verdict (final, 2026-12-03): it exists but returns
 * SecurityException — not exported. Every route to the autostart
 * list on Funtouch OS 14 is now accounted for with device evidence:
 * the vendor activities do not exist, and both real doors (this
 * activity and SubSettings) exist but are locked against third-party
 * callers. The chain stays as-is: on other brands and builds these
 * pages are reachable, and here each attempt fails fast and falls
 * back gracefully.
 */
public class AutoStartHelper {

    private static final String[][] CANDIDATES = {
        // vivo Funtouch OS 14 (harvested on-device, V2104, 2026-12-03):
        // the autostart list is a ManageApplications fragment inside
        // SubSettings whose arguments name this Settings activity.
        {"com.android.settings", "com.android.settings.Settings$SelfStartListActivity"},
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
        // Huawei / Honor (EMUI-era package)
        {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        // Honor (MagicOS package, after the Huawei split)
        {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        // ASUS
        {"com.asus.mobilemanager", "com.asus.mobilemanager.entry.FunctionActivity"},
        // OnePlus
        {"com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"},
    };

    /** Per-attempt diagnostic of the most recent openAutoStartSettings() call. */
    public static String lastReport = "";

    private static String shortName(String cls) {
        return cls.substring(cls.lastIndexOf('.') + 1);
    }

    /** Returns true when a vendor autostart page was opened. */
    public static boolean openAutoStartSettings(Context ctx) {
        StringBuilder report = new StringBuilder();
        for (String[] c : CANDIDATES) {
            try {
                Intent intent = new Intent();
                intent.setComponent(new ComponentName(c[0], c[1]));
                intent.putExtra("packagename", ctx.getPackageName());
                intent.putExtra("packageName", ctx.getPackageName());
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(intent);
                report.append(shortName(c[1])).append("=OK");
                lastReport = report.toString();
                return true;
            } catch (Exception e) {
                report.append(shortName(c[1])).append("=")
                      .append(e.getClass().getSimpleName()).append("; ");
            }
        }
        // Final experiment: routes to Settings > Apps > Special app access.
        if (trySpecialAccess(ctx, report)) {
            lastReport = report.toString();
            return true;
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

    private static boolean trySpecialAccess(Context ctx, StringBuilder report) {
        // 1) Dedicated Settings activity for the special-access list.
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName("com.android.settings",
                    "com.android.settings.Settings$SpecialAccessSettingsActivity"));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            report.append("SpecialAccessActivity=OK");
            return true;
        } catch (Exception e) {
            report.append("SpecialAccessActivity=")
                  .append(e.getClass().getSimpleName()).append("; ");
        }
        // 2) SubSettings hosting the special-access fragment.
        try {
            Intent intent = new Intent();
            intent.setComponent(new ComponentName("com.android.settings",
                    "com.android.settings.SubSettings"));
            intent.putExtra(":settings:show_fragment",
                    "com.android.settings.applications.SpecialAccessSettings");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            report.append("SubSettingsFrag=OK");
            return true;
        } catch (Exception e) {
            report.append("SubSettingsFrag=")
                  .append(e.getClass().getSimpleName()).append("; ");
        }
        // 3) Action-based route.
        try {
            Intent intent = new Intent("android.settings.action.MANAGE_SPECIAL_APP_ACCESSES");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            report.append("SpecialAccessAction=OK");
            return true;
        } catch (Exception e) {
            report.append("SpecialAccessAction=")
                  .append(e.getClass().getSimpleName()).append("; ");
        }
        return false;
    }
}

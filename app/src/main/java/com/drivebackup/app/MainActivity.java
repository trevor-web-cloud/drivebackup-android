package com.drivebackup.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PICK_FOLDER = 1001;

    private Prefs prefs;
    private EditText driveFolderInput;
    private CheckBox driveDestBox;
    private CheckBox webDavDestBox;
    private LinearLayout mappingsList;
    private TextView statusView;
    private TextView logView;
    private volatile boolean syncing = false;
    // r13-fix1: true when the folder picker was opened from the DCIM
    // shortcut, so an empty remote-name field defaults to "DCIM".
    private boolean pickForDcim = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new Prefs(this);
        buildUi();
        refreshAll();
        if (prefs.isAutoSync()) SyncScheduler.schedule(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshAll();
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(15);
        tv.setPadding(0, 24, 0, 8);
        return tv;
    }

    private void addSection(LinearLayout root, final String id, final String title,
                              boolean defaultOpen, View... children) {
        final TextView header = new TextView(this);
        header.setTextSize(17);
        header.setPadding(0, 30, 0, 10);
        final LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        for (View v : children) body.addView(v);
        boolean open = prefs.isSectionOpen(id, defaultOpen);
        body.setVisibility(open ? View.VISIBLE : View.GONE);
        header.setText((open ? "\u25BC " : "\u25B6 ") + title);
        header.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean nowOpen = body.getVisibility() != View.VISIBLE;
                body.setVisibility(nowOpen ? View.VISIBLE : View.GONE);
                header.setText((nowOpen ? "\u25BC " : "\u25B6 ") + title);
                prefs.setSectionOpen(id, nowOpen);
            }
        });
        root.addView(header);
        root.addView(body);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 40, 40, 40);

        TextView versionTv = new TextView(this);
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionTv.setText("Drive 備份 · 軟體版本：" + pi.versionName + "（vc" + pi.getLongVersionCode() + "）");
        } catch (Exception e) {
            versionTv.setText("Drive 備份 · 軟體版本：未知");
        }
        versionTv.setTextSize(16);
        root.addView(versionTv);

        statusView = new TextView(this);
        statusView.setTextSize(15);
        root.addView(statusView);

        Button signInBtn = new Button(this);
        signInBtn.setText("以 Google 登入（開啟瀏覽器授權）");
        signInBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(OAuthHelper.buildAuthIntent(MainActivity.this));
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });
        Button webDavBtn = new Button(this);
        webDavBtn.setText("PikPak WebDAV 登入設定（連接點／帳號／密碼／Token）");
        webDavBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showWebDavDialog(); }
        });
        // r13-fix6: delete-login-data buttons (user ruling). Each asks
        // for confirmation first; with nothing stored it just toasts.
        Button delGoogleBtn = new Button(this);
        delGoogleBtn.setText("刪除 Google 登入資料");
        delGoogleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmClearGoogleLogin(); }
        });
        Button delWebDavBtn = new Button(this);
        delWebDavBtn.setText("刪除 PikPak 登入資料");
        delWebDavBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { confirmClearWebDavLogin(); }
        });
        addSection(root, "signin", "步驟 1 · 登入（Google 或 PikPak WebDAV）",
            prefs.getRefreshToken().isEmpty() && !prefs.isWebDavConfigured(),
            signInBtn, webDavBtn, delGoogleBtn, delWebDavBtn);

        driveFolderInput = new EditText(this);
        driveFolderInput.setHint("新一組的遠端資料夾名稱（例如：手機備份、相機）");
        driveFolderInput.setSingleLine(true);
        Button pickBtn = new Button(this);
        pickBtn.setText("選擇本機資料夾並新增一組");
        pickBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!destinationChosen()) return;
                pickForDcim = false;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                startActivityForResult(intent, REQ_PICK_FOLDER);
            }
        });
        // r13-fix1: one-tap DCIM entry. Scoped storage forbids reading
        // DCIM without a grant, so this opens the SAF tree picker
        // pre-navigated to DCIM (EXTRA_INITIAL_URI, API 26+); the user
        // confirms once, the persistable grant is kept, and later syncs
        // need no further picking. The walk backs up every file in the
        // tree with no extension filter, so photos and videos are both
        // included. If a ROM ignores EXTRA_INITIAL_URI the picker opens
        // at its default location and the user picks DCIM manually.
        Button dcimBtn = new Button(this);
        dcimBtn.setText("新增 DCIM（相機照片＋影片）");
        dcimBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!destinationChosen()) return;
                pickForDcim = true;
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(
                        "com.android.externalstorage.documents", "primary:DCIM"));
                startActivityForResult(intent, REQ_PICK_FOLDER);
            }
        });
        TextView dcimHint = new TextView(this);
        dcimHint.setTextSize(13);
        dcimHint.setText("DCIM 為相機照片＋影片資料夾（全部檔案都備份，不限格式）。"
            + "首次需在選取器確認 DCIM 一次，之後自動同步免再選；"
            + "遠端資料夾名留空預設 DCIM，目的地依上方勾選。");
        // r13-fix5: two independent destination checkboxes (user ruling:
        // both must be checkable at once). Both default checked = dual
        // backup; each checked destination becomes its own mapping.
        driveDestBox = new CheckBox(this);
        driveDestBox.setText("備份到 Google Drive");
        driveDestBox.setChecked(true);
        webDavDestBox = new CheckBox(this);
        webDavDestBox.setText("備份到 PikPak WebDAV");
        webDavDestBox.setChecked(true);
        TextView destHint = new TextView(this);
        destHint.setTextSize(13);
        destHint.setText("可同時勾選雙備份，至少勾一項；每個勾選的目的地各建一組。");
        mappingsList = new LinearLayout(this);
        mappingsList.setOrientation(LinearLayout.VERTICAL);
        addSection(root, "folders", "步驟 2 · 備份資料夾（可新增多組）", true,
            driveFolderInput, driveDestBox, webDavDestBox, destHint,
            pickBtn, dcimBtn, dcimHint, mappingsList);

        Button syncBtn = new Button(this);
        syncBtn.setText("立即同步（長按＝忽略 Wi-Fi 強制同步）");
        syncBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startSync(false); }
        });
        syncBtn.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { startSync(true); return true; }
        });

        CheckBox autoBox = new CheckBox(this);
        autoBox.setText("自動同步（每 15 分鐘，僅 Wi-Fi）");
        autoBox.setChecked(prefs.isAutoSync());
        autoBox.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                prefs.setAutoSync(checked);
                if (checked) SyncScheduler.schedule(MainActivity.this);
                else SyncScheduler.cancel(MainActivity.this);
            }
        });

        Button batteryBtn = new Button(this);
        batteryBtn.setText("允許背景執行（關閉電池最佳化，避免重開機後被系統清掉）");
        batteryBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Toast.makeText(MainActivity.this, "已允許背景執行", Toast.LENGTH_SHORT).show();
                    return;
                }
                try {
                    Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    } catch (Exception e2) {
                        Toast.makeText(MainActivity.this, "無法開啟設定，請到系統設定手動允許", Toast.LENGTH_LONG).show();
                    }
                }
            }
        });

        Button autoStartBtn = new Button(this);
        autoStartBtn.setText("開機自啟動設定（品牌系統需允許，重開機才免手動開程式）");
        autoStartBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                boolean opened = AutoStartHelper.openAutoStartSettings(MainActivity.this);
                appendLog("自啟動跳轉：" + AutoStartHelper.lastReport);
                Toast.makeText(MainActivity.this,
                    opened ? "請在清單中找到 Drive備份 並允許自啟動"
                           : "無法直達自啟動清單，請依下方路徑手動設定",
                    Toast.LENGTH_LONG).show();
            }
        });
        TextView autoStartHint = new TextView(this);
        autoStartHint.setTextSize(13);
        autoStartHint.setText("無法直達時請手動設定：設定 → 應用程式 → 特殊應用程式存取權"
            + " → 自動啟動 → 允許「Drive 備份」；另至 電池 → 背景耗電管理 設為「無限制」。"
            + "（vivo Funtouch OS 14 已實機證實：自啟動頁無第三方可呼叫的入口，僅能手動前往。）");
        addSection(root, "sync", "步驟 3 · 同步（備份型 · 僅 Wi-Fi · 大檔可續傳）", true,
            syncBtn, autoBox, batteryBtn, autoStartBtn, autoStartHint);

        logView = new TextView(this);
        logView.setTextSize(13);
        addSection(root, "log", "同步紀錄", false, logView);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    /** r13-fix6: confirm then delete Google login data. */
    private void confirmClearGoogleLogin() {
        if (!prefs.hasGoogleLogin()) {
            Toast.makeText(this, "目前無 Google 登入資料可刪", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("刪除 Google 登入資料？")
            .setMessage("將清除 Google 帳號與授權 token，備份到 Google Drive 的組別"
                + "將無法同步，需重新登入。備份組設定與雲端檔案不會刪除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("刪除", new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int w) {
                    prefs.clearGoogleLogin();
                    refreshAll();
                    Toast.makeText(MainActivity.this, "Google 登入資料已刪除", Toast.LENGTH_SHORT).show();
                }
            })
            .show();
    }

    /** r13-fix6: confirm then delete PikPak WebDAV login data. */
    private void confirmClearWebDavLogin() {
        if (!prefs.hasWebDavLogin()) {
            Toast.makeText(this, "目前無 PikPak 登入資料可刪", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("刪除 PikPak 登入資料？")
            .setMessage("將清除連接點、帳號、密碼、Token 與遠端根資料夾，備份到"
                + " PikPak 的組別將無法同步，需重新輸入。備份組設定與雲端檔案不會刪除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("刪除", new android.content.DialogInterface.OnClickListener() {
                @Override public void onClick(android.content.DialogInterface d, int w) {
                    prefs.clearWebDavLogin();
                    refreshAll();
                    Toast.makeText(MainActivity.this, "PikPak 登入資料已刪除", Toast.LENGTH_SHORT).show();
                }
            })
            .show();
    }

    private void refreshAll() {
        refreshStatus();
        refreshMappings();
    }

    private void refreshStatus() {
        if (statusView == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("Google 帳號：").append(prefs.getAccountEmail().length() > 0 ? prefs.getAccountEmail() : "未登入").append("\n");
        sb.append("PikPak WebDAV：").append(prefs.isWebDavConfigured()
            ? prefs.getWebDavUser() + "（根資料夾 " + prefs.getWebDavRoot() + "）"
            : "未設定").append("\n");
        sb.append("備份資料夾：").append(prefs.getMappings().length()).append(" 組\n");
        long boot = prefs.getLastBootRescheduleMs();
        if (boot > 0) {
            String bootWhen = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(boot));
            sb.append("上次開機自動重排：").append(bootWhen).append("\n");
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean ignoring = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        sb.append("背景執行：").append(ignoring ? "已允許（不受電池最佳化限制）" : "未允許（建議開啟下方按鈕）").append("\n");
        long last = prefs.getLastSyncMs();
        if (last > 0) {
            String when = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(last));
            sb.append("上次同步：").append(when).append("（").append(prefs.getLastSyncSummary()).append("）");
        } else {
            sb.append("上次同步：尚無");
        }
        // r12: show the latest attempt outcome (success/failure/skip) so a
        // stalled backup is visible instead of silently doing nothing.
        long attempt = prefs.getLastAttemptMs();
        if (attempt > 0) {
            String attemptWhen = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(attempt));
            sb.append("\n上次嘗試：").append(attemptWhen)
              .append("（").append(prefs.getLastResult()).append("）");
        }
        statusView.setText(sb.toString());
    }

    private void refreshMappings() {
        if (mappingsList == null) return;
        mappingsList.removeAllViews();
        JSONArray arr = prefs.getMappings();
        if (arr.length() == 0) {
            TextView tv = new TextView(this);
            tv.setText("（尚未新增任何一組）");
            tv.setTextSize(14);
            mappingsList.addView(tv);
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m == null) continue;
            final String id = m.optString("id");
            final String driveName = m.optString("driveName");
            boolean toWebDav = "webdav".equals(m.optString("dest", "drive"));
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView tv = new TextView(this);
            tv.setText("第 " + (i + 1) + " 組 → " + (toWebDav
                ? "PikPak「" + prefs.getWebDavRoot() + "/" + driveName + "」"
                : "Google Drive「" + driveName + "」"));
            tv.setTextSize(14);
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            row.addView(tv);
            Button renameBtn = new Button(this);
            renameBtn.setText("改名");
            renameBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    showRenameDialog(id, driveName);
                }
            });
            row.addView(renameBtn);
            Button removeBtn = new Button(this);
            removeBtn.setText("移除");
            removeBtn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    prefs.removeMapping(id);
                    Toast.makeText(MainActivity.this, "已移除（雲端檔案保留）", Toast.LENGTH_SHORT).show();
                    refreshAll();
                }
            });
            row.addView(removeBtn);
            mappingsList.addView(row);
        }
    }

    /**
     * r13-fix4: rename one group's remote folder. Rename does not move
     * already-uploaded files; the old folder stays (backup semantics)
     * and new files go to the new name. WebDAV same-size files already
     * under the new path are adopted without re-upload.
     */
    private void showRenameDialog(final String id, String currentName) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 24, 48, 8);
        final EditText nameInput = new EditText(this);
        nameInput.setSingleLine(true);
        nameInput.setText(currentName);
        nameInput.setSelection(nameInput.getText().length());
        form.addView(nameInput);
        TextView note = new TextView(this);
        note.setText("改名不搬移已上傳檔案，舊資料夾保留；新檔案進新名稱資料夾"
            + "（WebDAV 同大小檔案自動採用不重傳）。");
        note.setTextSize(13);
        note.setPadding(0, 16, 0, 0);
        form.addView(note);
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("修改目的資料夾名稱")
            .setView(form)
            .setPositiveButton("儲存", null)
            .setNegativeButton("取消", null)
            .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(final DialogInterface d) {
                AlertDialog ad = (AlertDialog) d;
                ad.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            String name = nameInput.getText().toString();
                            String error = Prefs.validateRemoteName(name);
                            if (error != null) {
                                Toast.makeText(MainActivity.this, error,
                                    Toast.LENGTH_SHORT).show();
                                return;
                            }
                            if (prefs.renameMapping(id, name)) {
                                Toast.makeText(MainActivity.this,
                                    "已改名為「" + name.trim() + "」",
                                    Toast.LENGTH_SHORT).show();
                                d.dismiss();
                                refreshAll();
                            } else {
                                Toast.makeText(MainActivity.this,
                                    "改名失敗：找不到這一組",
                                    Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
            }
        });
        dialog.show();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FOLDER && resultCode != RESULT_OK) {
            pickForDcim = false;
        }
        if (requestCode == REQ_PICK_FOLDER && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            try {
                getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception e) {
                Toast.makeText(this, "授權保存失敗：" + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            String driveName = driveFolderInput.getText().toString().trim();
            if (driveName.length() == 0) driveName = pickForDcim ? "DCIM" : guessTreeName(uri);
            pickForDcim = false;
            String[] dests = Prefs.expandDestinations(
                driveDestBox != null && driveDestBox.isChecked(),
                webDavDestBox != null && webDavDestBox.isChecked());
            StringBuilder added = new StringBuilder();
            for (String dest : dests) {
                prefs.addMapping(uri.toString(), driveName, dest);
                if (added.length() > 0) added.append("＋");
                added.append("webdav".equals(dest)
                    ? "PikPak「" + prefs.getWebDavRoot() + "/" + driveName + "」"
                    : "Google Drive「" + driveName + "」");
            }
            driveFolderInput.setText("");
            Toast.makeText(this, "已新增 " + dests.length + " 組 → " + added,
                Toast.LENGTH_SHORT).show();
            refreshAll();
        }
    }

    /** r13-fix5: at least one destination must be checked to add. */
    private boolean destinationChosen() {
        boolean any = (driveDestBox != null && driveDestBox.isChecked())
            || (webDavDestBox != null && webDavDestBox.isChecked());
        if (!any) {
            Toast.makeText(this, "請至少勾選一個備份目的地（Google Drive 或 PikPak WebDAV）",
                Toast.LENGTH_LONG).show();
        }
        return any;
    }

    /** Best-effort display name from a tree Uri's last path segment. */
    private String guessTreeName(Uri uri) {
        try {
            String path = uri.getPath();
            if (path == null) return "備份";
            int idx = path.lastIndexOf(':');
            String tail = idx >= 0 ? path.substring(idx + 1) : path;
            int slash = tail.lastIndexOf('/');
            if (slash >= 0) tail = tail.substring(slash + 1);
            tail = URLDecoder.decode(tail, "UTF-8");
            return tail.length() > 0 ? tail : "備份";
        } catch (UnsupportedEncodingException e) {
            return "備份";
        }
    }

    private void startSync(final boolean force) {
        if (syncing) {
            Toast.makeText(this, "同步進行中", Toast.LENGTH_SHORT).show();
            return;
        }
        if (prefs.hasDest("drive") && prefs.getRefreshToken().length() == 0) {
            Toast.makeText(this, "有備份組指向 Google Drive，請先登入 Google", Toast.LENGTH_LONG).show();
            return;
        }
        if (prefs.hasDest("webdav") && !prefs.isWebDavConfigured()) {
            Toast.makeText(this, "有備份組指向 PikPak，請先填 WebDAV 登入設定", Toast.LENGTH_LONG).show();
            return;
        }
        if (!force && !isOnWifi()) {
            Toast.makeText(this, "目前不是 Wi-Fi，已依設定跳過（長按可強制）", Toast.LENGTH_LONG).show();
            return;
        }
        syncing = true;
        appendLog("開始同步…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    new SyncEngine(MainActivity.this).sync(new SyncEngine.Listener() {
                        @Override public void onLog(final String line) { uiLog(line); }
                        @Override public void onDone(SyncEngine.Summary s) { uiLog("完成：" + s.toString()); }
                    });
                } catch (SyncEngine.AlreadyRunningException e) {
                    long heldMin = e.heldMs / 60000;
                    String msg = "同步進行中，已略過本次（該輪已執行 " + heldMin + " 分鐘）";
                    if (heldMin >= 30) {
                        msg += "；疑似卡住，建議強制停止 App 後重開再試";
                    }
                    uiLog(msg);
                } catch (Exception e) {
                    uiLog("同步失敗：" + e.getMessage());
                } finally {
                    syncing = false;
                    runOnUiThread(new Runnable() {
                        @Override public void run() { refreshAll(); }
                    });
                }
            }
        }).start();
    }

    /**
     * r13: PikPak WebDAV login dialog. Endpoint/account/root are plain
     * prefs; password/token are stored Keystore-encrypted via Prefs and
     * are never shown again (empty field = keep the stored value) nor
     * written to any log. Only https endpoints are accepted.
     */
    private void showWebDavDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 24, 48, 8);

        final EditText endpointInput = dialogField(form, "連接點（https）",
            prefs.getWebDavEndpoint(), false);
        final EditText userInput = dialogField(form, "帳號",
            prefs.getWebDavUser(), false);
        userInput.setHint("須與 PikPak WebDAV 頁面用戶名一致");
        boolean hasPassword = prefs.getWebDavPassword().length() > 0;
        boolean hasToken = prefs.getWebDavToken().length() > 0;
        final EditText passwordInput = dialogField(form, "密碼",
            "", true);
        passwordInput.setHint(hasPassword ? "已儲存，留空不變更" : "WebDAV 密碼");
        final EditText tokenInput = dialogField(form, "Token",
            "", true);
        tokenInput.setHint(hasToken ? "已儲存，留空不變更" : "Bearer token（必填）");
        final EditText rootInput = dialogField(form, "遠端根資料夾",
            prefs.getWebDavRoot(), false);
        final TextView rootWarn = new TextView(this);
        rootWarn.setTextSize(13);
        form.addView(rootWarn);
        rootInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) { }
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {
                rootWarn.setText(c.toString().contains(" ")
                    ? "提示：根資料夾含空格，建議不用空格（仍可儲存）" : "");
            }
            @Override public void afterTextChanged(android.text.Editable e) { }
        });
        if (prefs.getWebDavRoot().contains(" ")) {
            rootWarn.setText("提示：根資料夾含空格，建議不用空格（仍可儲存）");
        }
        final TextView resultView = new TextView(this);
        resultView.setTextSize(14);
        resultView.setPadding(0, 16, 0, 0);
        form.addView(resultView);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("PikPak WebDAV 登入設定")
            .setView(scroll)
            .setPositiveButton("儲存", null)
            .setNeutralButton("測試連線", null)
            .setNegativeButton("取消", null)
            .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override public void onShow(final DialogInterface d) {
                AlertDialog ad = (AlertDialog) d;
                ad.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            if (saveWebDavForm(endpointInput, userInput,
                                    passwordInput, tokenInput, rootInput, resultView)) {
                                Toast.makeText(MainActivity.this,
                                    "PikPak WebDAV 設定已儲存", Toast.LENGTH_SHORT).show();
                                d.dismiss();
                                refreshAll();
                            }
                        }
                    });
                ad.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(
                    new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            testWebDavForm(endpointInput, userInput,
                                passwordInput, tokenInput, rootInput, resultView);
                        }
                    });
            }
        });
        dialog.show();
    }

    private EditText dialogField(LinearLayout form, String labelText,
                                 String value, boolean secret) {
        TextView label = new TextView(this);
        label.setText(labelText);
        label.setTextSize(14);
        label.setPadding(0, 18, 0, 4);
        form.addView(label);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(value);
        if (secret) {
            input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        form.addView(input);
        return input;
    }

    /** Validates and saves the dialog form. Empty secret = keep stored. */
    private boolean saveWebDavForm(EditText endpointInput, EditText userInput,
                                   EditText passwordInput, EditText tokenInput,
                                   EditText rootInput, TextView resultView) {
        String endpoint = endpointInput.getText().toString().trim();
        if (!endpoint.toLowerCase(Locale.ROOT).startsWith("https://")) {
            resultView.setText("連接點必須是 https:// 開頭（http 不接受，憑證不可明文傳輸）");
            return false;
        }
        String missing = missingWebDavFields(userInput, passwordInput, tokenInput);
        if (missing.length() > 0) {
            resultView.setText("帳號、密碼、Token 三者皆必填，尚缺：" + missing);
            return false;
        }
        if (!endpoint.endsWith("/")) endpoint = endpoint + "/";
        String root = rootInput.getText().toString().trim();
        while (root.startsWith("/")) root = root.substring(1);
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        if (root.length() == 0) root = Prefs.WEBDAV_DEFAULT_ROOT;
        prefs.setWebDavEndpoint(endpoint);
        prefs.setWebDavUser(userInput.getText().toString().trim());
        String password = passwordInput.getText().toString();
        if (password.length() > 0) prefs.setWebDavPassword(password);
        String token = tokenInput.getText().toString().trim();
        if (token.length() > 0) prefs.setWebDavToken(token);
        prefs.setWebDavRoot(root);
        return true;
    }

    /** Names of required-but-empty fields; stored secrets count as present. */
    private String missingWebDavFields(EditText userInput, EditText passwordInput,
                                       EditText tokenInput) {
        StringBuilder sb = new StringBuilder();
        if (userInput.getText().toString().trim().length() == 0) sb.append("帳號 ");
        if (passwordInput.getText().toString().length() == 0
                && prefs.getWebDavPassword().length() == 0) sb.append("密碼 ");
        if (tokenInput.getText().toString().trim().length() == 0
                && prefs.getWebDavToken().length() == 0) sb.append("Token ");
        return sb.toString().trim();
    }

    private void testWebDavForm(final EditText endpointInput, final EditText userInput,
                                final EditText passwordInput, final EditText tokenInput,
                                final EditText rootInput, final TextView resultView) {
        final String endpoint = endpointInput.getText().toString().trim();
        if (!endpoint.toLowerCase(Locale.ROOT).startsWith("https://")) {
            resultView.setText("連接點必須是 https:// 開頭（http 不接受）");
            return;
        }
        final String user = userInput.getText().toString().trim();
        String typedPassword = passwordInput.getText().toString();
        final String password = typedPassword.length() > 0
            ? typedPassword : prefs.getWebDavPassword();
        String typedToken = tokenInput.getText().toString().trim();
        final String token = typedToken.length() > 0 ? typedToken : prefs.getWebDavToken();
        final String root = rootInput.getText().toString().trim();
        String missing = missingWebDavFields(userInput, passwordInput, tokenInput);
        if (missing.length() > 0) {
            resultView.setText("帳號、密碼、Token 三者皆必填，尚缺：" + missing);
            return;
        }
        resultView.setText("測試連線中…");
        new Thread(new Runnable() {
            @Override public void run() {
                String message;
                try {
                    WebDavClient client = new WebDavClient(endpoint, user, password, token, root);
                    message = client.testConnection().message;
                } catch (Exception e) {
                    message = "連線失敗：" + e.getMessage();
                }
                final String shown = message;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        resultView.setText(shown);
                        appendLog("PikPak WebDAV 測試：" + shown);
                    }
                });
            }
        }).start();
    }

    private boolean isOnWifi() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network net = cm.getActiveNetwork();
        if (net == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(net);
        return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private void appendLog(String line) {
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        logView.append(time + " " + line + "\n");
    }

    private void uiLog(final String line) {
        runOnUiThread(new Runnable() {
            @Override public void run() { appendLog(line); refreshStatus(); }
        });
    }
}

package com.drivebackup.app;

import android.app.Activity;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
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
    private LinearLayout mappingsList;
    private TextView statusView;
    private TextView logView;
    private volatile boolean syncing = false;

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
        addSection(root, "signin", "步驟 1 · 登入 Google 帳號",
            prefs.getRefreshToken().isEmpty(), signInBtn);

        driveFolderInput = new EditText(this);
        driveFolderInput.setHint("新一組的 Drive 資料夾名稱（例如：手機備份、相機）");
        driveFolderInput.setSingleLine(true);
        Button pickBtn = new Button(this);
        pickBtn.setText("選擇本機資料夾並新增一組");
        pickBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                startActivityForResult(intent, REQ_PICK_FOLDER);
            }
        });
        mappingsList = new LinearLayout(this);
        mappingsList.setOrientation(LinearLayout.VERTICAL);
        addSection(root, "folders", "步驟 2 · 備份資料夾（可新增多組）", true,
            driveFolderInput, pickBtn, mappingsList);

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

    private void refreshAll() {
        refreshStatus();
        refreshMappings();
    }

    private void refreshStatus() {
        if (statusView == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("帳號：").append(prefs.getAccountEmail().length() > 0 ? prefs.getAccountEmail() : "未登入").append("\n");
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
            String driveName = m.optString("driveName");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            TextView tv = new TextView(this);
            tv.setText("第 " + (i + 1) + " 組 → Drive「" + driveName + "」");
            tv.setTextSize(14);
            tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            row.addView(tv);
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

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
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
            if (driveName.length() == 0) driveName = guessTreeName(uri);
            prefs.addMapping(uri.toString(), driveName);
            driveFolderInput.setText("");
            Toast.makeText(this, "已新增一組 → Drive「" + driveName + "」", Toast.LENGTH_SHORT).show();
            refreshAll();
        }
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
        if (prefs.getRefreshToken().length() == 0) {
            Toast.makeText(this, "請先登入 Google", Toast.LENGTH_SHORT).show();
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

package com.drivebackup.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

public class OAuthRedirectActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Uri data = getIntent() != null ? getIntent().getData() : null;
        final String code = data != null ? data.getQueryParameter("code") : null;
        String error = data != null ? data.getQueryParameter("error") : null;
        if (error != null) {
            Toast.makeText(this, "登入失敗：" + error, Toast.LENGTH_LONG).show();
            finishToMain();
            return;
        }
        if (code == null) {
            Toast.makeText(this, "登入失敗：沒有收到授權碼", Toast.LENGTH_LONG).show();
            finishToMain();
            return;
        }
        Toast.makeText(this, "正在完成登入…", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override public void run() {
                String msg;
                try {
                    OAuthHelper.exchangeCode(OAuthRedirectActivity.this, code);
                    DriveClient drive = new DriveClient(OAuthRedirectActivity.this);
                    String email = drive.getUserEmail();
                    new Prefs(OAuthRedirectActivity.this).setAccountEmail(email);
                    msg = "登入成功：" + email;
                } catch (Exception e) {
                    msg = "登入失敗：" + e.getMessage();
                }
                final String toastMsg = msg;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(OAuthRedirectActivity.this, toastMsg, Toast.LENGTH_LONG).show();
                        finishToMain();
                    }
                });
            }
        }).start();
    }

    private void finishToMain() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }
}

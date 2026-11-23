package com.drivebackup.app;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import org.json.JSONObject;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * OAuth 2.0 Authorization Code + PKCE against Google, no client secret.
 * Uses an iOS-type OAuth client: the Android-type client rejects plain
 * browser authorization flows (verified on device 2026-11-23, error 400
 * invalid_request "doesn't comply with Google's OAuth 2.0 policy").
 * The iOS-type client's reversed-ID scheme redirect is the documented
 * browser-flow pattern for public clients. Client ID is a public
 * identifier for native apps, not a secret, so it is embedded.
 */
public class OAuthHelper {
    public static final String CLIENT_ID =
        "761818008897-bo2jd0hfn5qkvko26jaq5f83s3ure54f.apps.googleusercontent.com";
    public static final String REDIRECT_URI =
        "com.googleusercontent.apps.761818008897-bo2jd0hfn5qkvko26jaq5f83s3ure54f:/oauth2redirect";
    public static final String SCOPE = "https://www.googleapis.com/auth/drive.file";

    public static Intent buildAuthIntent(Context ctx) throws Exception {
        Prefs prefs = new Prefs(ctx);
        String verifier = randomUrlSafe(64);
        prefs.setPkceVerifier(verifier);
        String challenge = pkceChallenge(verifier);
        String url = "https://accounts.google.com/o/oauth2/v2/auth"
            + "?client_id=" + URLEncoder.encode(CLIENT_ID, "UTF-8")
            + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, "UTF-8")
            + "&response_type=code"
            + "&scope=" + URLEncoder.encode(SCOPE, "UTF-8")
            + "&code_challenge=" + URLEncoder.encode(challenge, "UTF-8")
            + "&code_challenge_method=S256"
            + "&access_type=offline"
            + "&prompt=consent";
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    /** Exchange the authorization code for tokens and persist them. */
    public static void exchangeCode(Context ctx, String code) throws Exception {
        Prefs prefs = new Prefs(ctx);
        String body = "client_id=" + URLEncoder.encode(CLIENT_ID, "UTF-8")
            + "&code=" + URLEncoder.encode(code, "UTF-8")
            + "&code_verifier=" + URLEncoder.encode(prefs.getPkceVerifier(), "UTF-8")
            + "&grant_type=authorization_code"
            + "&redirect_uri=" + URLEncoder.encode(REDIRECT_URI, "UTF-8");
        JSONObject json = DriveClient.postForm("https://oauth2.googleapis.com/token", body);
        prefs.setAccessToken(json.getString("access_token"));
        if (json.has("refresh_token")) prefs.setRefreshToken(json.getString("refresh_token"));
        long expiresIn = json.optLong("expires_in", 3600);
        prefs.setTokenExpiryMs(System.currentTimeMillis() + expiresIn * 1000);
    }

    private static String randomUrlSafe(int numBytes) {
        byte[] bytes = new byte[numBytes];
        new SecureRandom().nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    private static String pkceChallenge(String verifier) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(verifier.getBytes("US-ASCII"));
        return Base64.encodeToString(digest, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }
}

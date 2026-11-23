package com.drivebackup.app;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypts secrets (OAuth tokens) at rest with an AES-256-GCM key held in
 * the Android Keystore, so the key itself never leaves the device's
 * secure storage and the stored values are useless if the app's private
 * files are copied off the device.
 *
 * Stored format: "v1:" + Base64( [ivLen:1][iv][ciphertext] )
 * Values without the prefix are legacy plaintext (see Prefs migration).
 */
public class SecureStore {
    private static final String ALIAS = "drivebackup_token_key";
    private static final String PREFIX = "v1:";
    private static SecretKey cachedKey;

    public static boolean isEncrypted(String v) {
        return v != null && v.startsWith(PREFIX);
    }

    private static SecretKey getOrCreateKey() throws Exception {
        if (cachedKey != null) return cachedKey;
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            cachedKey = (SecretKey) ks.getKey(ALIAS, null);
        } else {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
            cachedKey = kg.generateKey();
        }
        return cachedKey;
    }

    /** Returns the encrypted stored form, or null when encryption is unavailable. */
    public static String encrypt(String plain) {
        if (plain == null) return null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] blob = new byte[1 + iv.length + ct.length];
            blob[0] = (byte) iv.length;
            System.arraycopy(iv, 0, blob, 1, iv.length);
            System.arraycopy(ct, 0, blob, 1 + iv.length, ct.length);
            return PREFIX + Base64.encodeToString(blob, Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns the plaintext, or null when the value cannot be decrypted
     *  (e.g. the Keystore key was invalidated); callers treat that as
     *  "not logged in" and the user signs in again once. */
    public static String decrypt(String stored) {
        if (!isEncrypted(stored)) return null;
        try {
            byte[] blob = Base64.decode(stored.substring(PREFIX.length()), Base64.NO_WRAP);
            int ivLen = blob[0] & 0xFF;
            byte[] iv = Arrays.copyOfRange(blob, 1, 1 + ivLen);
            byte[] ct = Arrays.copyOfRange(blob, 1 + ivLen, blob.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }
}

package com.suix.reader;

import android.content.Context;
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

final class TranslationCredentials {
    private static final String ALIAS = "suiyi.azure.translator";
    private static final int IV_SIZE = 12;

    static String key(Context context, String keyPreference) {
        String stored = SettingsStore.prefs(context).getString(keyPreference, "");
        if (stored.isEmpty()) return "";
        try {
            byte[] payload = Base64.decode(stored, Base64.NO_WRAP);
            if (payload.length <= IV_SIZE) return "";
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secret(),
                    new GCMParameterSpec(128, Arrays.copyOf(payload, IV_SIZE)));
            return new String(cipher.doFinal(payload, IV_SIZE, payload.length - IV_SIZE),
                    StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException | java.io.IOException | IllegalArgumentException unavailable) {
            return "";
        }
    }

    static boolean store(Context context, String keyPreference, String key,
                         String idPreference, String id) {
        try {
            String stored = "";
            if (!key.isEmpty()) {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, secret());
                byte[] iv = cipher.getIV();
                if (iv.length != IV_SIZE) return false;
                byte[] content = cipher.doFinal(key.getBytes(StandardCharsets.UTF_8));
                byte[] combined = Arrays.copyOf(iv, iv.length + content.length);
                System.arraycopy(content, 0, combined, iv.length, content.length);
                stored = Base64.encodeToString(combined, Base64.NO_WRAP);
            }
            SettingsStore.prefs(context).edit().putString(keyPreference, stored)
                    .putString(idPreference, id).apply();
            return true;
        } catch (java.security.GeneralSecurityException | java.io.IOException unavailable) {
            return false;
        }
    }

    private static synchronized SecretKey secret()
            throws java.security.GeneralSecurityException, java.io.IOException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }
}

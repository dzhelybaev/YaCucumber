package dev.rigdisk.control;

import android.content.SharedPreferences;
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

final class TokenStore {
    private static final String ALIAS = "yacucumber.disk-token";
    private static final String ENTRY = "encrypted-token";
    private static final int IV_LENGTH = 12;
    private final SharedPreferences preferences;

    TokenStore(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    private SecretKey key(boolean create) throws Exception {
        KeyStore keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        SecretKey existing = (SecretKey) keys.getKey(ALIAS, null);
        if (existing != null || !create) return existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    String load() throws Exception {
        String saved = preferences.getString(ENTRY, null);
        if (saved == null) return null;
        byte[] data = Base64.decode(saved, Base64.NO_WRAP);
        if (data.length <= IV_LENGTH) throw new IllegalStateException("Invalid token record");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(false), new GCMParameterSpec(128, data, 0, IV_LENGTH));
        return new String(cipher.doFinal(data, IV_LENGTH, data.length - IV_LENGTH), StandardCharsets.UTF_8);
    }

    void save(String token) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key(true));
        byte[] iv = cipher.getIV();
        if (iv.length != IV_LENGTH) throw new IllegalStateException("Invalid token IV");
        byte[] ciphertext = cipher.doFinal(token.getBytes(StandardCharsets.UTF_8));
        byte[] record = Arrays.copyOf(iv, IV_LENGTH + ciphertext.length);
        System.arraycopy(ciphertext, 0, record, IV_LENGTH, ciphertext.length);
        if (!preferences.edit().putString(ENTRY, Base64.encodeToString(record, Base64.NO_WRAP)).commit()) {
            throw new IllegalStateException("Token save failed");
        }
    }

    void clear() throws Exception {
        if (!preferences.edit().remove(ENTRY).commit()) {
            throw new IllegalStateException("Token removal failed");
        }
    }
}

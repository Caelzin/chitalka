package local.reader;

import android.content.SharedPreferences;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONException;
import org.json.JSONObject;

final class SettingsBackup {
    private static final byte[] HEADER = "CHITALKA-SETTINGS-1\n".getBytes(StandardCharsets.US_ASCII);
    private static final int SALT_SIZE = 16;
    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE = 16;
    private static final int MAX_BYTES = 512 * 1024;
    private static final int ITERATIONS = 310_000;
    private static final Map<String, Class<?>> SETTINGS = Map.ofEntries(
            Map.entry("opds.catalogs", String.class), Map.entry("dav.settings", String.class),
            Map.entry("size", Integer.class), Map.entry("readingMargin", Integer.class),
            Map.entry("readingBackground", Integer.class), Map.entry("readingSpacing", Integer.class),
            Map.entry("readingPaged", Boolean.class), Map.entry("readingParagraphIndent", Boolean.class),
            Map.entry("readingTapZones", Integer.class), Map.entry("readingVolumeKeys", Boolean.class),
            Map.entry("readingTapLeft", Integer.class), Map.entry("readingTapRight", Integer.class),
            Map.entry("readingTapBottom", Integer.class), Map.entry("readingTapCenter", Integer.class));

    private SettingsBackup() {}

    static byte[] encode(SharedPreferences preferences, char[] password)
            throws JSONException, GeneralSecurityException, IOException {
        JSONObject data = new JSONObject();
        for (var entry : preferences.getAll().entrySet()) {
            Class<?> type = type(entry.getKey());
            if (type != null && type.isInstance(entry.getValue())) data.put(entry.getKey(), entry.getValue());
        }
        byte[] plain = data.toString().getBytes(StandardCharsets.UTF_8);
        if (plain.length > MAX_BYTES - HEADER.length - SALT_SIZE - NONCE_SIZE - TAG_SIZE) {
            throw new IOException("Настройки не помещаются в файл копии");
        }
        byte[] salt = new byte[SALT_SIZE];
        byte[] nonce = new byte[NONCE_SIZE];
        SecureRandom random = new SecureRandom();
        random.nextBytes(salt);
        random.nextBytes(nonce);
        ByteArrayOutputStream file = new ByteArrayOutputStream();
        try {
            file.write(HEADER);
            file.write(salt);
            file.write(nonce);
            file.write(cipher(Cipher.ENCRYPT_MODE, password, salt, nonce).doFinal(plain));
            return file.toByteArray();
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    static JSONObject decode(InputStream input, char[] password)
            throws IOException, GeneralSecurityException, JSONException {
        if (input == null) throw new IOException("Файл недоступен");
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        Book.copy(input, data, MAX_BYTES);
        byte[] file = data.toByteArray();
        int nonceStart = HEADER.length + SALT_SIZE;
        int contentStart = nonceStart + NONCE_SIZE;
        if (file.length < contentStart + TAG_SIZE || Arrays.mismatch(HEADER, 0, HEADER.length,
                file, 0, HEADER.length) != -1) throw new IOException("Это не копия настроек Читалки");
        byte[] salt = Arrays.copyOfRange(file, HEADER.length, nonceStart);
        byte[] nonce = Arrays.copyOfRange(file, nonceStart, contentStart);
        byte[] plain = cipher(Cipher.DECRYPT_MODE, password, salt, nonce)
                .doFinal(file, contentStart, file.length - contentStart);
        try {
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    static void restore(SharedPreferences preferences, JSONObject data) throws JSONException, IOException {
        SharedPreferences.Editor edit = preferences.edit();
        for (String key : preferences.getAll().keySet()) if (type(key) != null) edit.remove(key);
        for (Iterator<String> keys = data.keys(); keys.hasNext();) {
            String key = keys.next();
            Class<?> type = type(key);
            if (type == null) continue;
            Object value = data.get(key);
            if (!type.isInstance(value)) throw new IOException("Файл содержит неверные настройки");
            if (value instanceof String text) edit.putString(key, text);
            else if (value instanceof Integer number) edit.putInt(key, number);
            else if (value instanceof Boolean checked) edit.putBoolean(key, checked);
        }
        edit.remove("dav.status").remove("dav.lastLibrarySync").remove(LibrarySync.CONFIRMED);
        if (!edit.commit()) throw new IOException("Не удалось восстановить настройки");
    }

    private static Class<?> type(String key) {
        return key.startsWith("opds.pages:") ? String.class : SETTINGS.get(key);
    }

    private static Cipher cipher(int mode, char[] password, byte[] salt, byte[] nonce)
            throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, salt, ITERATIONS, 256);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            try {
                cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_SIZE * 8, nonce));
            } finally {
                Arrays.fill(key, (byte) 0);
            }
            cipher.updateAAD(HEADER);
            return cipher;
        } finally {
            spec.clearPassword();
        }
    }
}

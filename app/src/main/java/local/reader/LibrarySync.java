package local.reader;

import android.content.SharedPreferences;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import org.json.*;

final class LibrarySync {
    private static final String PREFIX = "sync.item:";
    private static final String CLOCK = "sync.clock";
    private static final String POSITION_CLOCK = "sync.positionClock";
    private static final String DEVICE = "sync.device";
    static final String CONFIRMED = "dav.confirmed";
    private static final List<String> BOOK_FIELDS = List.of("book:", "position:", "marks:");
    private final SharedPreferences store;

    LibrarySync(SharedPreferences store) {
        this.store = store;
        if (!store.contains(DEVICE)) store.edit().putString(DEVICE, UUID.randomUUID().toString()).apply();
    }

    void change(SharedPreferences.Editor edit, String key, String value) {
        long now = System.currentTimeMillis();
        if (key.startsWith("position:")) {
            // Keep the time of the local reading action, independently of server contact.
            long time = Math.max(now, store.getLong(POSITION_CLOCK, 0) + 1);
            edit.putLong(POSITION_CLOCK, time);
            update(edit, key, value, time);
        } else {
            update(edit, key, value, Math.max(now, store.getLong(CLOCK, 0) + 1));
        }
    }

    void seed(SharedPreferences.Editor edit, String key, String value) {
        if (value != null && !store.contains(PREFIX + key)) update(edit, key, value, 0);
    }

    private void update(SharedPreferences.Editor edit, String key, String value, long time) {
        try {
            JSONObject item = new JSONObject().put("time", time).put("device", store.getString(DEVICE, ""))
                    .put("value", value == null ? JSONObject.NULL : value);
            edit.putString(PREFIX + key, item.toString());
            if (time > store.getLong(CLOCK, 0)) edit.putLong(CLOCK, time);
        } catch (JSONException exception) {
            throw new IllegalStateException(exception);
        }
    }

    JSONObject snapshot() throws JSONException {
        JSONObject snapshot = new JSONObject();
        for (var entry : store.getAll().entrySet()) {
            if (entry.getKey().startsWith(PREFIX) && entry.getValue() instanceof String value) {
                String key = entry.getKey().substring(PREFIX.length());
                if (key.startsWith("list:") || key.startsWith("member:")) continue;
                snapshot.put(key, new JSONObject(value));
            }
        }
        return snapshot;
    }

    JSONObject item(String key) throws JSONException {
        String saved = store.getString(PREFIX + key, null);
        return saved == null ? null : new JSONObject(saved);
    }

    static boolean newer(JSONObject candidate, JSONObject current) {
        if (current == null) return true;
        int time = Long.compare(candidate.optLong("time"), current.optLong("time"));
        return time > 0 || time == 0 && candidate.optString("device").compareTo(current.optString("device")) > 0;
    }

    void accept(SharedPreferences.Editor edit, JSONObject remote, String key) throws JSONException {
        acceptItem(edit, key, remote.getJSONObject(key));
    }

    void acceptItem(SharedPreferences.Editor edit, String key, JSONObject item) {
        edit.putString(PREFIX + key, item.toString());
    }

    boolean confirmPosition(SharedPreferences.Editor edit, String key, JSONObject item) {
        Set<String> revisions = new HashSet<>(store.getStringSet(CONFIRMED, Set.of()));
        String updated = revision(key, item);
        if (revisions.contains(updated)) return false;
        revisions.removeIf(previous -> {
            int end = previous.lastIndexOf(':', previous.lastIndexOf(':') - 1);
            return end == key.length() && previous.startsWith(key);
        });
        revisions.add(updated);
        edit.putStringSet(CONFIRMED, revisions);
        return true;
    }

    boolean positionConfirmed(String key, JSONObject item) {
        return store.getStringSet(CONFIRMED, Set.of()).contains(revision(key, item));
    }

    boolean confirmBooks(SharedPreferences.Editor edit, JSONObject remote) {
        Set<String> revisions = new HashSet<>();
        for (Iterator<String> keys = remote.keys(); keys.hasNext();) {
            String key = keys.next();
            if (BOOK_FIELDS.stream().anyMatch(key::startsWith)) {
                revisions.add(revision(key, remote.optJSONObject(key)));
            }
        }
        if (revisions.equals(store.getStringSet(CONFIRMED, Set.of()))) return false;
        edit.putStringSet(CONFIRMED, revisions);
        return true;
    }

    boolean bookConfirmed(String bookKey) {
        Set<String> confirmed = store.getStringSet(CONFIRMED, Set.of());
        for (String field : BOOK_FIELDS) {
            String key = field + bookKey;
            String saved = store.getString(PREFIX + key, null);
            if (saved == null && !field.equals("book:")) continue;
            try {
                if (saved == null || !confirmed.contains(revision(key, new JSONObject(saved)))) return false;
            } catch (JSONException exception) {
                return false;
            }
        }
        return true;
    }

    private static String revision(String key, JSONObject item) {
        return key + ":" + item.optLong("time") + ":" + item.optString("device");
    }

    void advanceClock(SharedPreferences.Editor edit, JSONObject remote) {
        long time = store.getLong(CLOCK, 0);
        for (Iterator<String> keys = remote.keys(); keys.hasNext();) {
            time = Math.max(time, remote.optJSONObject(keys.next()).optLong("time"));
        }
        edit.putLong(CLOCK, time);
    }

    static URI directory(ReaderHttp.Server server) throws IOException {
        URI uri = server.uri();
        if (!ReaderHttp.https(uri) || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IOException("Укажите адрес папки WebDAV по HTTPS");
        }
        return URI.create(uri.toString() + (uri.toString().endsWith("/") ? "" : "/"));
    }

    static boolean bookFile(String name) {
        return name.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    static void restore(ReaderHttp.Server server, String name, File target) throws IOException {
        if (!bookFile(name)) throw new IOException("Некорректное имя файла книги");
        ReaderHttp.download(server, directory(server).resolve("chitalka-book-" + name), target);
    }

    private record Index(JSONObject items, String etag, boolean exists) {}

    static JSONObject readPosition(ReaderHttp.Server server, String key) throws IOException, JSONException {
        URI index = directory(server).resolve("chitalka-library-v1.json");
        JSONObject position = readIndex(server, index, true).items().optJSONObject(key);
        if (position != null) validateItem(position);
        return position;
    }

    static JSONObject exchangePosition(ReaderHttp.Server server, File local, String key, JSONObject item)
            throws IOException, JSONException {
        return exchange(server, local, new JSONObject().put(key, item), true).optJSONObject(key);
    }

    private static void validateItem(JSONObject item) throws JSONException {
        item.getLong("time");
        item.getString("device");
        if (!item.has("value")) throw new JSONException("Отсутствует значение");
    }

    private static HttpURLConnection indexConnection(ReaderHttp.Server server, URI index, String method, boolean quick)
            throws IOException {
        HttpURLConnection connection = ReaderHttp.connect(server, index, method);
        if (quick) {
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(3000);
        }
        return connection;
    }

    private static Index readIndex(ReaderHttp.Server server, URI index, boolean quick) throws IOException, JSONException {
        HttpURLConnection read = indexConnection(server, index, "GET", quick);
        try {
            read.setUseCaches(false);
            if (read.getResponseCode() == 404) return new Index(new JSONObject(), null, false);
            byte[] data = ReaderHttp.document(read);
            JSONObject envelope = new JSONObject(new String(data, StandardCharsets.UTF_8));
            if (envelope.getInt("version") != 1) throw new IOException("Неизвестная версия данных синхронизации");
            return new Index(envelope.getJSONObject("items"), read.getHeaderField("ETag"), true);
        } finally {
            read.disconnect();
        }
    }

    static JSONObject exchange(ReaderHttp.Server server, File local, JSONObject snapshot) throws IOException, JSONException {
        return exchange(server, local, snapshot, false);
    }

    private static JSONObject exchange(ReaderHttp.Server server, File local, JSONObject snapshot, boolean quick)
            throws IOException, JSONException {
        URI base = directory(server);
        URI index = base.resolve("chitalka-library-v1.json");
        Set<String> uploaded = new HashSet<>();
        for (int attempt = 0; attempt < 4; attempt++) {
            Index remote = readIndex(server, index, quick);
            JSONObject merged = remote.items();
            String etag = remote.etag();
            for (Iterator<String> keys = merged.keys(); keys.hasNext();) {
                validateItem(merged.getJSONObject(keys.next()));
            }
            if (remote.exists() && (etag == null || !etag.startsWith("\""))) {
                throw new IOException("Сервер WebDAV должен возвращать сильный ETag");
            }
            boolean changed = false;
            for (Iterator<String> keys = snapshot.keys(); keys.hasNext();) {
                String key = keys.next();
                JSONObject item = snapshot.getJSONObject(key);
                if (!newer(item, merged.optJSONObject(key))) continue;
                if (key.startsWith("book:") && !item.isNull("value")) {
                    String name = new JSONObject(item.getString("value")).getString("file");
                    if (!bookFile(name)) throw new IOException("Некорректное имя файла книги");
                    File file = new File(local, name);
                    if (file.isFile() && uploaded.add(name)) upload(server, base.resolve("chitalka-book-" + name), file);
                }
                merged.put(key, item);
                changed = true;
            }
            if (!changed && etag != null) return merged;
            byte[] data = new JSONObject().put("version", 1).put("items", merged)
                    .toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > ReaderHttp.DOCUMENT_LIMIT) throw new IOException("Данные библиотеки слишком велики");
            HttpURLConnection write = indexConnection(server, index, "PUT", quick);
            try {
                write.setRequestProperty("Content-Type", "application/json");
                write.setRequestProperty(etag == null ? "If-None-Match" : "If-Match", etag == null ? "*" : etag);
                write.setDoOutput(true);
                write.setFixedLengthStreamingMode(data.length);
                try (OutputStream output = write.getOutputStream()) {
                    output.write(data);
                }
                if (write.getResponseCode() == 412) continue;
                ReaderHttp.requireSuccess(write);
                return merged;
            } finally {
                write.disconnect();
            }
        }
        throw new IOException("Библиотека изменилась во время синхронизации. Повторите попытку.");
    }

    private static void upload(ReaderHttp.Server server, URI uri, File file) throws IOException {
        // Check before streaming so unchanged copies do not have to be sent again.
        HttpURLConnection head = ReaderHttp.connect(server, uri, "HEAD");
        try {
            int status = head.getResponseCode();
            if (status >= 200 && status < 300) return;
        } finally {
            head.disconnect();
        }
        HttpURLConnection put = ReaderHttp.connect(server, uri, "PUT");
        try {
            put.setRequestProperty("Content-Type", "application/octet-stream");
            put.setRequestProperty("If-None-Match", "*");
            put.setDoOutput(true);
            put.setFixedLengthStreamingMode(file.length());
            try (OutputStream output = put.getOutputStream()) {
                Files.copy(file.toPath(), output);
            }
            if (put.getResponseCode() != 412) ReaderHttp.requireSuccess(put);
        } finally {
            put.disconnect();
        }
    }
}

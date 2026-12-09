package local.reader;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

final class ReaderHttp {
    static final long BOOK_LIMIT = 100 * 1024 * 1024L;
    static final int DOCUMENT_LIMIT = 8 * 1024 * 1024;

    record Server(String url, String user, String password) {
        URI uri() throws IOException {
            URI uri = address(url);
            if ((!user.isEmpty() || !password.isEmpty()) && !https(uri)) {
                throw new IOException("Для входа нужен адрес HTTPS");
            }
            return uri;
        }
    }

    static URI address(String value) throws IOException {
        try {
            URI uri = URI.create(value);
            if (uri.getHost() != null && uri.getUserInfo() == null
                    && (https(uri) || "http".equalsIgnoreCase(uri.getScheme()))) return uri;
        } catch (IllegalArgumentException ignored) {
            // Report a readable validation error.
        }
        throw new IOException("Укажите полный адрес HTTP или HTTPS");
    }

    static boolean https(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme());
    }

    private static int port(URI uri) {
        return uri.getPort() < 0 ? (https(uri) ? 443 : 80) : uri.getPort();
    }

    static boolean sameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && left.getHost().equalsIgnoreCase(right.getHost()) && port(left) == port(right);
    }

    static HttpURLConnection connect(Server server, URI uri, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) address(uri.toString()).toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
        URI origin = server.uri();
        if (https(uri) && sameOrigin(uri, origin) && (!server.user().isEmpty() || !server.password().isEmpty())) {
            String token = Base64.getEncoder().encodeToString(
                    (server.user() + ":" + server.password()).getBytes(StandardCharsets.UTF_8));
            connection.setRequestProperty("Authorization", "Basic " + token);
        }
        return connection;
    }

    static HttpURLConnection get(Server server, URI uri, String accept) throws IOException {
        for (int i = 0; i < 6; i++) {
            HttpURLConnection connection = connect(server, uri, "GET");
            try {
                connection.setRequestProperty("Accept", accept);
                int status = connection.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (location == null) throw new IOException("Перенаправление без адреса");
                URI next = address(uri.resolve(location.replace(" ", "%20")).toString());
                if (https(uri) && !https(next)) throw new IOException("Сервер перенаправляет на HTTP");
                uri = next;
            } catch (IllegalArgumentException exception) {
                connection.disconnect();
                throw new IOException("Некорректное перенаправление");
            } catch (IOException exception) {
                connection.disconnect();
                throw exception;
            }
            connection.disconnect();
        }
        throw new IOException("Слишком много перенаправлений");
    }

    static void requireSuccess(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status < 200 || status >= 300) throw new IOException("Сервер вернул HTTP " + status);
    }

    static byte[] document(HttpURLConnection connection) throws IOException {
        requireSuccess(connection);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = connection.getInputStream()) {
            Book.copy(input, output, DOCUMENT_LIMIT);
        }
        return output.toByteArray();
    }

    static void download(Server server, URI uri, File file) throws IOException {
        HttpURLConnection connection = get(server, uri, "*/*");
        try {
            requireSuccess(connection);
            try (InputStream input = connection.getInputStream(); OutputStream output = new FileOutputStream(file)) {
                Book.copy(input, output, BOOK_LIMIT);
            }
        } finally {
            connection.disconnect();
        }
    }
}

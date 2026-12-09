package local.reader;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class CalibreCatalog {
    private static final int BOOKS_PER_PAGE = 100;
    private final ReaderHttp.Server server;
    private final Map<Integer, Set<Integer>> memberships = new HashMap<>();
    private int nextPage = 1;
    private boolean exhausted;

    record Shelf(int id, String name) {}

    CalibreCatalog(ReaderHttp.Server server) {
        this.server = server;
    }

    List<Shelf> shelves() throws IOException, JSONException {
        JSONArray items = get("shelves").getJSONArray("items");
        List<Shelf> shelves = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            shelves.add(new Shelf(item.getInt("id"), item.getString("name")));
        }
        return shelves;
    }

    Map<Integer, Set<Integer>> shelvesFor(Set<Integer> bookIds) throws IOException, JSONException {
        while (!exhausted && !memberships.keySet().containsAll(bookIds)) {
            JSONObject response = get("books?sort=id&per_page=" + BOOKS_PER_PAGE + "&page=" + nextPage);
            JSONArray books = response.getJSONArray("items");
            int requestedPage = nextPage;
            int pageSize = response.getInt("per_page");
            int total = response.getInt("total");
            if (response.getInt("page") != nextPage || pageSize <= 0) {
                throw new IOException("Сервер не вернул запрошенную страницу книг");
            }
            for (int i = 0; i < books.length(); i++) {
                JSONObject book = books.getJSONObject(i);
                JSONArray shelves = book.optJSONArray("shelves");
                if (shelves == null) throw new IOException("Сервер не сообщает полки книг");
                Set<Integer> ids = new HashSet<>();
                for (int j = 0; j < shelves.length(); j++) ids.add(shelves.getJSONObject(j).getInt("id"));
                memberships.put(book.getInt("id"), Set.copyOf(ids));
            }
            nextPage++;
            exhausted = books.length() == 0 || (long) requestedPage * pageSize >= total;
        }
        Map<Integer, Set<Integer>> result = new HashMap<>();
        for (int id : bookIds) {
            if (memberships.containsKey(id)) result.put(id, memberships.get(id));
        }
        return result;
    }

    BookDetails details(int id) throws IOException, JSONException {
        JSONObject book = get("books/" + id);
        BookDetails details = new BookDetails();
        details.title = book.optString("title");
        addNames(details, book, "authors", "Автор");
        addNames(details, book, "translators", "Переводчик");
        addNames(details, book, "publishers", "Издательство");
        addNames(details, book, "languages", "Язык");
        addNames(details, book, "tags", "Темы");
        details.add("Переводчик", text(book, "translator"));
        details.add("Опубликовано", BookDetails.catalogDate(text(book, "pubdate"), false));
        details.add("Добавлено в каталог", BookDetails.catalogDate(text(book, "date_added"), true));
        details.add("Обновлено в каталоге", BookDetails.catalogDate(text(book, "last_modified"), true));
        details.add("Аннотация", OpdsCatalog.description(text(book, "description_html")));

        JSONObject series = book.optJSONObject("series");
        if (series != null) {
            String index = text(book, "series_index").replaceFirst("\\.0+$", "");
            details.add("Серия", series.optString("name") + (index.isBlank() ? "" : " № " + index));
        }
        for (JSONObject identifier : objects(book, "identifiers")) {
            details.add(identifier.optString("label", identifier.optString("type", "Идентификатор")),
                    text(identifier, "val"));
        }
        for (JSONObject format : objects(book, "formats")) {
            long bytes = format.optLong("size_bytes", 0);
            details.add("Форматы", format.optString("format") + (bytes > 0 ? " · " + BookDetails.formatSize(bytes) : ""));
        }
        double rating = book.optDouble("rating", Double.NaN);
        if (rating >= 0 && rating <= 10) details.add("Оценка каталога", decimal(rating / 2) + " / 5");
        double personal = book.optDouble("personal_rating", Double.NaN);
        if (personal >= 0 && personal <= 10) details.add("Личная оценка", decimal(personal / 2) + " / 5");
        OpdsCatalog.ReadStatus status = OpdsCatalog.ReadStatus.from(text(book, "read_status"));
        if (status != null) details.add("Статус чтения", status.label);
        if (book.optBoolean("favorited")) details.add("В каталоге", "В избранном");
        if (book.optBoolean("archived")) details.add("В каталоге", "В архиве");
        for (JSONObject field : objects(book, "custom_columns")) {
            String label = field.optString("name", field.optString("label"));
            String key = field.optString("label").toLowerCase(java.util.Locale.ROOT);
            if (key.equals("translator") || key.equals("translators") || label.equalsIgnoreCase("translator")) {
                label = "Переводчик";
            }
            if (label.isBlank()) continue;
            for (JSONObject value : objects(field, "values")) {
                String display = text(value, "value");
                if (display.isBlank()) display = OpdsCatalog.description(text(value, "value_html"));
                if (field.optString("datatype").equals("datetime")) display = BookDetails.catalogDate(display, false);
                details.add(label, display);
            }
        }
        return details;
    }

    private static String decimal(double number) {
        var format = java.text.NumberFormat.getNumberInstance();
        format.setMaximumFractionDigits(1);
        return format.format(number);
    }

    private static void addNames(BookDetails details, JSONObject source, String key, String label) {
        JSONArray array = source.optJSONArray(key);
        if (array == null) return;
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (value instanceof JSONObject item) details.add(label, text(item, "name"));
            else if (value instanceof String name) details.add(label, name);
        }
    }

    private static List<JSONObject> objects(JSONObject source, String key) {
        List<JSONObject> values = new ArrayList<>();
        JSONArray array = source.optJSONArray(key);
        if (array != null) for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null) values.add(item);
        }
        return values;
    }

    private static String text(JSONObject source, String key) {
        return source.isNull(key) ? "" : source.optString(key, "");
    }

    private JSONObject get(String endpoint) throws IOException, JSONException {
        URI catalog = server.uri();
        String path = catalog.getRawPath();
        int opds = path.indexOf("/opds/");
        if (opds < 0 && path.endsWith("/opds")) opds = path.length() - "/opds".length();
        String prefix = opds < 0 ? "" : path.substring(0, opds);
        URI api = ReaderHttp.address(catalog.getScheme() + "://" + catalog.getRawAuthority() + prefix + "/api/v1/" + endpoint);
        HttpURLConnection connection = ReaderHttp.get(server, api, "application/json");
        try {
            return new JSONObject(new String(ReaderHttp.document(connection), StandardCharsets.UTF_8));
        } finally {
            connection.disconnect();
        }
    }
}

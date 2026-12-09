package local.reader;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

final class OpdsCatalog {
    private static final String ACQUISITION = "http://opds-spec.org/acquisition";

    record Link(String title, String href, String type) {}
    record Entry(String id, String title, BookDetails details, Link navigation, List<Link> downloads,
                 Link complete, Link cover, int calibreId, ReadStatus readStatus, long itemCount) {
        String author() {
            return String.join(", ", details.fields.getOrDefault("Автор", List.of()));
        }

        String summary() {
            return details.fields.getOrDefault("Аннотация", List.of()).stream().findFirst().orElse("");
        }
    }

    enum ReadStatus {
        READING("in_progress", "Читаю"),
        FINISHED("finished", "Прочитано"),
        UNREAD("unread", "Не прочитано"),
        ON_HOLD("on_hold", "Отложено"),
        ABANDONED("did_not_finish", "Не дочитано");

        final String value;
        final String label;

        ReadStatus(String value, String label) {
            this.value = value;
            this.label = label;
        }

        static ReadStatus from(String value) {
            for (ReadStatus status : values()) if (status.value.equals(value)) return status;
            return null;
        }
    }

    private static final Map<String, String> METADATA_LABELS = Map.ofEntries(
            Map.entry("author", "Автор"), Map.entry("creator", "Автор"),
            Map.entry("translator", "Переводчик"), Map.entry("editor", "Редактор"),
            Map.entry("illustrator", "Иллюстратор"), Map.entry("narrator", "Чтец"),
            Map.entry("contributor", "Участник"), Map.entry("publisher", "Издательство"),
            Map.entry("imprint", "Импринт"), Map.entry("published", "Опубликовано"),
            Map.entry("issued", "Дата издания"), Map.entry("date", "Дата"),
            Map.entry("updated", "Обновлено в каталоге"), Map.entry("modified", "Обновлено в каталоге"),
            Map.entry("language", "Язык"), Map.entry("sourceLanguage", "Язык оригинала"),
            Map.entry("subject", "Темы"), Map.entry("genre", "Жанр"),
            Map.entry("subtitle", "Подзаголовок"), Map.entry("rights", "Права"),
            Map.entry("identifier", "Идентификатор"), Map.entry("isbn", "ISBN"),
            Map.entry("series", "Серия"), Map.entry("collection", "Коллекция"),
            Map.entry("numberOfPages", "Страниц"), Map.entry("edition", "Издание"),
            Map.entry("rating", "Оценка"), Map.entry("status", "Статус"));
    record Facet(String group, Link link) {}
    record Page(String title, List<Entry> entries, Link next, Link search, List<Facet> facets) {}

    static Page load(ReaderHttp.Server server, URI uri) throws IOException, JSONException {
        HttpURLConnection connection = ReaderHttp.get(server, uri,
                "application/opds+json, application/opds-publication+json, application/atom+xml, application/json, application/xml");
        try {
            byte[] data = ReaderHttp.document(connection);
            URI base = URI.create(connection.getURL().toString());
            String text = new String(data, StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "").stripLeading();
            if (text.startsWith("{")) return jsonPage(new JSONObject(text), base);
            Element root = Jsoup.parse(new ByteArrayInputStream(data), null, "", Parser.xmlParser()).children().first();
            if (root == null || (!tag(root, "feed") && !tag(root, "entry"))) {
                throw new IOException("По этому адресу нет каталога OPDS");
            }
            List<Entry> entries = new ArrayList<>();
            List<Facet> facets = new ArrayList<>();
            if (tag(root, "entry")) entries.add(atomEntry(root, base));
            else {
                for (Element node : children(root, "entry")) entries.add(atomEntry(node, base));
                for (Element node : children(root, "link")) {
                    if (!hasRel(node.attr("rel"), "http://opds-spec.org/facet") || node.attr("title").isBlank()) continue;
                    Link filter = atomLink(node, base);
                    if (filter != null) {
                        facets.add(new Facet(node.attr("opds:facetGroup"), filter));
                    }
                }
            }
            return new Page(content(root, "title"), entries, atomLink(root, "next", base),
                    atomLink(root, "search", base), facets);
        } finally {
            connection.disconnect();
        }
    }

    static URI search(ReaderHttp.Server server, Link link, String query) throws IOException {
        String template = link.href();
        if (!template.contains("{")) {
            HttpURLConnection connection = ReaderHttp.get(server, ReaderHttp.address(template), "application/opensearchdescription+xml");
            try {
                byte[] data = ReaderHttp.document(connection);
                Element root = Jsoup.parse(new ByteArrayInputStream(data), null, "", Parser.xmlParser()).children().first();
                template = "";
                if (root != null) for (Element url : children(root, "Url")) {
                    if (url.attr("type").contains("atom+xml") || url.attr("type").contains("opds")) {
                        template = absolute(URI.create(connection.getURL().toString()), url.attr("template"));
                        break;
                    }
                }
            } finally {
                connection.disconnect();
            }
        }
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8).replace("+", "%20");
        template = template.replace("{searchTerms}", encoded).replace("{searchTerms?}", encoded)
                .replace("{query}", encoded).replace("{q}", encoded)
                .replace("{count}", "50").replace("{startPage}", "1").replace("{startIndex}", "0")
                .replace("{language}", "ru").replace("{inputEncoding}", "UTF-8").replace("{outputEncoding}", "UTF-8");
        for (String variable : List.of("query", "q", "searchTerms")) {
            template = template.replace("{?" + variable + "}", "?" + variable + "=" + encoded)
                    .replace("{&" + variable + "}", "&" + variable + "=" + encoded);
        }
        template = template.replaceAll("\\{[^{}]+\\?\\}", "");
        if (template.isEmpty() || template.contains("{")) throw new IOException("Формат поиска каталога не поддерживается");
        return ReaderHttp.address(template);
    }

    private static Page jsonPage(JSONObject root, URI base) throws JSONException, IOException {
        if (!root.has("metadata") && !root.has("navigation") && !root.has("publications") && !root.has("groups")) {
            throw new IOException("По этому адресу нет каталога OPDS");
        }
        List<Entry> entries = new ArrayList<>();
        if (root.has("metadata") && !root.has("navigation") && !root.has("publications") && !root.has("groups")) {
            Entry entry = jsonEntry(root, base);
            if (entry != null) entries.add(entry);
        } else addJsonEntries(root, base, entries);
        List<Facet> facets = new ArrayList<>();
        for (JSONObject facet : objects(root.optJSONArray("facets"))) {
            for (JSONObject node : objects(facet.optJSONArray("links"))) {
                if (hasRel(node.opt("rel"), "self")) continue;
                Link link = link(node, base);
                if (link != null) facets.add(new Facet(title(facet.optJSONObject("metadata")), link));
            }
        }
        return new Page(title(root.optJSONObject("metadata")), entries, jsonLink(root, "next", base),
                jsonLink(root, "search", base), facets);
    }

    private static void addJsonEntries(JSONObject root, URI base, List<Entry> entries) throws JSONException {
        for (JSONObject nav : objects(root.optJSONArray("navigation"))) {
            Link link = link(nav, base);
            if (link != null) entries.add(navigation(link, nav.optString("title", link.href()),
                    count(nav.optJSONObject("properties"))));
        }
        for (JSONObject publication : objects(root.optJSONArray("publications"))) {
            Entry entry = jsonEntry(publication, base);
            if (entry != null) entries.add(entry);
        }
        for (JSONObject group : objects(root.optJSONArray("groups"))) {
            Link more = jsonLink(group, "self", base);
            if (more != null) entries.add(navigation(more, title(group.optJSONObject("metadata")),
                    count(group.optJSONObject("metadata"))));
            addJsonEntries(group, base, entries);
        }

    }

    private static Entry jsonEntry(JSONObject publication, URI base) {
        JSONObject metadata = publication.optJSONObject("metadata");
        if (metadata == null) return null;
        BookDetails details = new BookDetails();
        details.title = title(metadata);
        for (Iterator<String> keys = metadata.keys(); keys.hasNext();) {
            String key = keys.next();
            String label = METADATA_LABELS.get(key);
            if (label != null) {
                Object value = metadata.opt(key);
                if (value instanceof String text) value = formatField(key, text);
                addMetadata(details, label, value);
            }
        }
        JSONObject collections = metadata.optJSONObject("belongsTo");
        if (collections != null) {
            addMetadata(details, "Серия", collections.opt("series"));
            addMetadata(details, "Коллекция", collections.opt("collection"));
        }
        details.add("Аннотация", description(metadataValue(metadata.opt("description"))));
        Link complete = null;
        List<Link> downloads = new ArrayList<>();
        for (JSONObject node : objects(publication.optJSONArray("links"))) {
            Link link = link(node, base);
            if (link == null) continue;
            Object rel = node.opt("rel");
            if ((acquisition(rel) || hasRel(rel, "download")) && extension(link) != null) {
                downloads.add(link);
                addFormat(details, link, node.optLong("length", 0));
            } else if (hasRel(rel, "self") && link.type().contains("opds-publication+json")) complete = link;
        }
        Link cover = null;
        for (JSONObject image : objects(publication.optJSONArray("images"))) {
            Link link = link(image, base);
            if (link != null && !link.type().equals("image/svg+xml")) {
                cover = link;
                break;
            }
        }
        return new Entry(metadata.optString("identifier"), details.title, details, null, downloads, complete, cover,
                metadata.optInt("calibreId", 0), ReadStatus.from(metadata.optString("read_status")), -1);
    }

    private static void addMetadata(BookDetails details, String label, Object value) {
        if (value instanceof JSONArray array) {
            for (int i = 0; i < array.length(); i++) addMetadata(details, label, array.opt(i));
        } else {
            details.add(label, metadataValue(value));
        }
    }

    private static String metadataValue(Object value) {
        if (value instanceof String text) return text;
        if (value instanceof Number number) return number.toString();
        if (value instanceof JSONObject object) {
            Object name = object.opt("name");
            if (name == null) name = object.opt("value");
            if (name != null) {
                String text = metadataValue(name);
                String position = object.optString("position", "");
                return text.isBlank() || position.isBlank() ? text : text + " № " + position;
            }
            return localized(object);
        }
        return "";
    }

    static String description(String source) {
        var document = Jsoup.parseBodyFragment(source);
        for (Element paragraph : document.select("p, div, li, br, blockquote, h1, h2, h3, h4")) {
            paragraph.after(new org.jsoup.nodes.TextNode("\n"));
        }
        return document.body().wholeText().replaceAll("(?m)^[ \t]+", "").strip();
    }

    private static List<JSONObject> objects(JSONArray array) {
        List<JSONObject> objects = new ArrayList<>();
        if (array != null) for (int i = 0; i < array.length(); i++) {
            JSONObject object = array.optJSONObject(i);
            if (object != null) objects.add(object);
        }
        return objects;
    }

    private static String title(JSONObject metadata) {
        if (metadata == null) return "";
        Object title = metadata.opt("title");
        return title instanceof JSONObject translations ? localized(translations) : metadata.optString("title");
    }

    private static String localized(JSONObject translations) {
        String preferred = translations.optString(Locale.getDefault().getLanguage(), "");
        if (!preferred.isBlank()) return preferred;
        preferred = translations.optString("en", "");
        if (!preferred.isBlank()) return preferred;
        for (Iterator<String> keys = translations.keys(); keys.hasNext();) {
            if (translations.opt(keys.next()) instanceof String text && !text.isBlank()) return text;
        }
        return "";
    }

    private static boolean hasRel(Object value, String relation) {
        if (value instanceof String text) return Arrays.asList(text.split("\\s+")).contains(relation);
        if (value instanceof JSONArray array) for (int i = 0; i < array.length(); i++) {
            if (hasRel(array.opt(i), relation)) return true;
        }
        return false;
    }

    private static boolean acquisition(Object value) {
        return hasRel(value, ACQUISITION) || hasRel(value, ACQUISITION + "/open-access")
                || hasRel(value, ACQUISITION + "/borrow") || hasRel(value, ACQUISITION + "/sample");
    }

    private static Link jsonLink(JSONObject root, String rel, URI base) {
        for (JSONObject node : objects(root.optJSONArray("links"))) {
            if (hasRel(node.opt("rel"), rel)) return link(node, base);
        }
        return null;
    }

    private static Link link(JSONObject node, URI base) {
        return link(node.optString("title"), node.optString("href"), node.optString("type"), base);
    }

    private static List<Element> children(Element node, String name) {
        List<Element> list = new ArrayList<>();
        for (Element child : node.children()) if (tag(child, name)) list.add(child);
        return list;
    }

    private static boolean tag(Element node, String name) {
        String qualified = node.tagName();
        return qualified.substring(qualified.lastIndexOf(':') + 1).equalsIgnoreCase(name);
    }

    private static String content(Element node, String name) {
        List<Element> elements = children(node, name);
        return elements.isEmpty() ? "" : elements.get(0).text();
    }

    private static Entry navigation(Link link, String title, long itemCount) {
        return new Entry("", title, new BookDetails(), link, List.of(), null, null, 0, null, itemCount);
    }

    private static long count(JSONObject metadata) {
        return metadata == null ? -1 : metadata.optLong("numberOfItems", -1);
    }

    private static long atomCount(Element node) {
        for (Element child : node.children()) {
            String tag = child.tagName();
            tag = tag.substring(tag.lastIndexOf(':') + 1);
            String value = switch (tag) {
                case "totalResults", "numberOfItems" -> child.text();
                case "link" -> child.attr("thr:count");
                default -> "";
            };
            if (value.isBlank()) continue;
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException ignored) {
                // Use only supplied, numeric section counts.
            }
        }
        return -1;
    }

    private static String contributorLabel(Element field) {
        String role = field.attr("opf:role");
        if (role.isBlank()) role = field.attr("role");
        if (role.isBlank()) role = content(field, "role");
        String normalized = role.toLowerCase(Locale.ROOT);
        if (normalized.equals("trl") || normalized.equals("translator") || normalized.endsWith("/trl")) {
            return "Переводчик";
        }
        return tag(field, "author") ? "Автор" : "Участник";
    }

    private static String formatField(String field, String value) {
        return switch (field) {
            case "published", "issued", "date" -> BookDetails.catalogDate(value, false);
            case "updated", "modified" -> BookDetails.catalogDate(value, true);
            default -> value;
        };
    }

    private static Entry atomEntry(Element node, URI base) {
        BookDetails details = new BookDetails();
        details.title = content(node, "title");
        List<Link> downloads = new ArrayList<>();
        Link navigation = null;
        Link complete = null;
        Link cover = null;
        Link thumbnail = null;
        boolean publication = false;
        for (Element item : children(node, "link")) {
            Link link = atomLink(item, base);
            if (link == null) continue;
            String rel = item.attr("rel");
            if (acquisition(rel)) {
                publication = true;
                if (extension(link) != null) downloads.add(link);
                addFormat(details, link, linkLength(item));
            } else if (hasRel(rel, "alternate") && catalog(link.type()) && link.type().contains("type=entry")) {
                complete = link;
            } else if (hasRel(rel, "http://opds-spec.org/image") || hasRel(rel, "http://opds-spec.org/cover")) {
                if (!link.type().equals("image/svg+xml")) cover = link;
            } else if (hasRel(rel, "http://opds-spec.org/image/thumbnail") || hasRel(rel, "http://opds-spec.org/thumbnail")) {
                if (!link.type().equals("image/svg+xml")) thumbnail = link;
            } else if (catalog(link.type()) && navigation == null) navigation = link;
        }
        int calibreId = 0;
        ReadStatus readStatus = null;
        String series = content(node, "series");
        if (series.isBlank()) series = content(node, "isPartOf");
        String volume = content(node, "series_index");
        if (!series.isBlank()) details.add("Серия", series + (volume.isBlank() ? "" : " № " + volume));
        for (Element field : node.children()) {
            String name = field.tagName();
            name = name.substring(name.lastIndexOf(':') + 1);
            if (name.equals("author") || name.equals("contributor")) {
                details.add(contributorLabel(field), content(field, "name"));
            } else if (name.equals("category")) {
                details.add("Темы", field.attr("label").isBlank() ? field.attr("term") : field.attr("label"));
            } else if (field.tagName().equals("calibre:id")) {
                try {
                    calibreId = Integer.parseInt(field.text());
                } catch (NumberFormatException ignored) {
                    // OPDS entries can lack a server-side numeric identifier.
                }
            } else if (name.equals("read_status")) {
                readStatus = ReadStatus.from(field.text());
                details.add("Статус чтения", readStatus == null ? field.text() : readStatus.label);
            } else if (name.equals("progress")) {
                details.add("Прогресс в каталоге", progressLabel(field.text()));
            } else if (!name.equals("series")) {
                String value = formatField(name, field.text());
                if (name.equals("price")) details.add("Цена", value + " " + field.attr("currencycode"));
                else details.add(METADATA_LABELS.get(name), value);
            }
        }
        List<Element> contentNodes = children(node, "content");
        if (contentNodes.isEmpty()) contentNodes = children(node, "summary");
        for (Element item : contentNodes) {
            String type = item.attr("type");
            String value = item.childrenSize() > 0 ? description(item.html()) : item.wholeText();
            if (item.childrenSize() == 0 && (type.equals("html") || type.equals("text/html"))) {
                value = description(value);
            }
            details.add("Аннотация", value);
        }
        return new Entry(content(node, "id"), details.title, details,
                publication || complete != null ? null : navigation, downloads, complete, cover == null ? thumbnail : cover,
                calibreId, readStatus, atomCount(node));
    }

    private static String progressLabel(String value) {
        try {
            double fraction = Double.parseDouble(value);
            if (fraction >= 0 && fraction <= 1) {
                var format = java.text.NumberFormat.getPercentInstance();
                format.setMaximumFractionDigits(1);
                return format.format(fraction);
            }
        } catch (NumberFormatException ignored) {
            // Keep a progress value that the feed already formatted.
        }
        return value;
    }

    private static long linkLength(Element link) {
        try {
            return Long.parseLong(link.attr("length"));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void addFormat(BookDetails details, Link link, long bytes) {
        String extension = extension(link);
        String format = extension == null ? link.title().strip() : extension.substring(1).toUpperCase(Locale.ROOT);
        if (format.isBlank()) return;
        String size = bytes > 0 ? " · " + BookDetails.formatSize(bytes) : "";
        details.add("Форматы", format + size);
    }

    private static Link atomLink(Element node, String rel, URI base) {
        for (Element item : children(node, "link")) {
            if (hasRel(item.attr("rel"), rel)) return atomLink(item, base);
        }
        return null;
    }

    private static Link atomLink(Element node, URI base) {
        List<String> bases = new ArrayList<>();
        for (Element parent = node; parent != null; parent = parent.parent()) {
            if (parent.hasAttr("xml:base")) bases.add(parent.attr("xml:base"));
        }
        Collections.reverse(bases);
        try {
            for (String part : bases) base = base.resolve(part);
            return link(node.attr("title"), node.attr("href"), node.attr("type"), base);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    private static boolean catalog(String type) {
        return type.contains("atom+xml") || type.contains("opds+json");
    }

    private static Link link(String title, String href, String type, URI base) {
        String url = absolute(base, href);
        return url.isEmpty() ? null : new Link(title, url, type);
    }

    private static String absolute(URI base, String href) {
        if (href.isBlank()) return "";
        try {
            // Keep URI-template expressions intact when resolving relative links.
            String escaped = href.replace(" ", "%20").replace("{", "%7B").replace("}", "%7D");
            // Query-only references keep the current path (java.net.URI.resolve drops it).
            URI resolved = escaped.startsWith("?") || href.startsWith("{?")
                    ? URI.create(base.toString().split("[?#]", 2)[0] + escaped) : base.resolve(escaped);
            String url = ReaderHttp.address(resolved.toString()).toString();
            return href.contains("{") ? url.replace("%7B", "{").replace("%7D", "}") : url;
        } catch (IOException | IllegalArgumentException exception) {
            return "";
        }
    }

    static String extension(Link link) {
        String type = link.type().split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        switch (type) {
            case "application/epub+zip": return ".epub";
            case "application/x-fictionbook+xml", "application/fb2+xml": return ".fb2";
            case "application/zip", "application/x-zip-compressed", "application/fb2+zip": return ".zip";
            case "text/plain": return ".txt";
            case "text/html", "application/xhtml+xml": return ".html";
        }
        try {
            String path = URI.create(link.href()).getPath().toLowerCase(Locale.ROOT);
            if (path.endsWith(".zip") || Book.supported(path)) return path.substring(path.lastIndexOf('.'));
        } catch (IllegalArgumentException ignored) {
            // Templated links are not direct book downloads.
        }
        return null;
    }
}

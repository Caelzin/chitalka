package local.reader;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

final class BookDetails {
    private static final int MAX_COVER = 4 * 1024 * 1024;

    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("creator", "Автор"), Map.entry("translator", "Переводчик"),
            Map.entry("editor", "Редактор"), Map.entry("illustrator", "Иллюстратор"),
            Map.entry("publisher", "Издательство"), Map.entry("date", "Дата"),
            Map.entry("language", "Язык"), Map.entry("subject", "Темы"),
            Map.entry("description", "Аннотация"), Map.entry("rights", "Права"));

    private static final Map<String, String> ROLES = Map.of(
            "aut", "Автор", "trl", "Переводчик", "edt", "Редактор",
            "ill", "Иллюстратор", "nrt", "Чтец");

    String title = "";
    byte[] cover;
    final Map<String, List<String>> fields = new LinkedHashMap<>();

    static String catalogDate(String value, boolean includeTime) {
        if (value.isBlank()) return value;
        var date = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM);
        var dateTime = java.time.format.DateTimeFormatter.ofLocalizedDateTime(
                java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT);
        try {
            var timestamp = java.time.OffsetDateTime.parse(value);
            return includeTime ? dateTime.format(timestamp.atZoneSameInstant(java.time.ZoneId.systemDefault()))
                    : date.format(timestamp.toLocalDate());
        } catch (java.time.format.DateTimeParseException ignored) {
            try {
                var timestamp = java.time.LocalDateTime.parse(value.replace(' ', 'T'));
                return includeTime ? dateTime.format(timestamp) : date.format(timestamp.toLocalDate());
            } catch (java.time.format.DateTimeParseException ignoredLocal) {
                try {
                    return date.format(java.time.LocalDate.parse(value));
                } catch (java.time.format.DateTimeParseException ignoredDate) {
                    return value;
                }
            }
        }
    }

    static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        double size = bytes;
        String unit = "";
        for (String candidate : List.of("КБ", "МБ", "ГБ")) {
            size /= 1024;
            unit = candidate;
            if (size < 1024) break;
        }
        var format = java.text.NumberFormat.getNumberInstance();
        format.setMaximumFractionDigits(1);
        return format.format(size) + " " + unit;
    }

    void include(BookDetails other) {
        if (title.isBlank()) title = other.title;
        if (cover == null) cover = other.cover;
        other.fields.forEach((label, values) -> values.forEach(value -> add(label, value)));
    }

    void readEpub(Document manifest) {
        Element metadata = manifest.selectFirst("metadata");
        if (metadata == null) return;
        Map<String, String> roles = new LinkedHashMap<>();
        for (Element node : metadata.children()) {
            if (node.normalName().equals("meta") && node.attr("property").equals("role")) {
                roles.putIfAbsent(node.attr("refines"), node.text());
            }
        }
        for (Element node : metadata.children()) {
            String tag = node.normalName();
            tag = tag.substring(tag.indexOf(':') + 1);
            if (tag.equals("title")) {
                if (title.isBlank()) title = node.text();
            } else if (tag.equals("creator") || tag.equals("contributor")) {
                String role = roles.getOrDefault("#" + node.id(), node.attr("opf:role"));
                if (role.isBlank()) role = node.attr("role");
                role = role.toLowerCase(Locale.ROOT);
                role = role.substring(role.lastIndexOf('/') + 1);
                add(ROLES.getOrDefault(role, role.equals("translator") ? "Переводчик"
                        : tag.equals("creator") ? "Автор" : "Участник"), node.text());
            } else if (tag.equals("identifier") && (node.attr("opf:scheme").equalsIgnoreCase("ISBN")
                    || node.text().toLowerCase(Locale.ROOT).startsWith("urn:isbn:"))) {
                add("ISBN", node.text().replaceFirst("(?i)^urn:isbn:", ""));
            } else if (tag.equals("meta") && (node.attr("property").equals("dcterms:translator")
                    || node.attr("name").equals("translator"))) {
                add("Переводчик", node.hasAttr("content") ? node.attr("content") : node.text());
            } else if (node.attr("property").equals("belongs-to-collection")) {
                add("Серия", node.text());
            } else {
                add(LABELS.get(tag), node.text());
            }
        }
    }

    void readFb2(Document document) {
        Element info = document.selectFirst("description > title-info");
        if (info == null) return;
        title = text(info, "book-title");
        addPeople(info, "author", "Автор");
        addPeople(info, "translator", "Переводчик");
        add("Жанр", text(info, "genre"));
        add("Язык", text(info, "lang"));
        add("Язык оригинала", text(info, "src-lang"));
        add("Аннотация", text(info, "annotation"));
        for (Element sequence : info.select("sequence[name]")) {
            String number = sequence.attr("number");
            add("Серия", sequence.attr("name") + (number.isBlank() ? "" : " № " + number));
        }
        Element publication = document.selectFirst("description > publish-info");
        if (publication != null) {
            add("Издательство", text(publication, "publisher"));
            add("Город", text(publication, "city"));
            add("Год", text(publication, "year"));
            add("ISBN", text(publication, "isbn"));
        }
        Element image = info.selectFirst("coverpage image");
        if (image == null) return;
        String link = image.attr("l:href");
        if (link.isEmpty()) link = image.attr("xlink:href");
        if (link.isEmpty()) link = image.attr("href");
        if (!link.startsWith("#")) return;
        Element binary = document.getElementById(link.substring(1));
        if (binary == null || !binary.normalName().equals("binary")) return;
        readBase64Cover(binary.wholeText());
    }

    private void readBase64Cover(String encoded) {
        if (encoded.length() > MAX_COVER * 2) return;
        try (InputStream stream = Base64.getMimeDecoder().wrap(
                new java.io.ByteArrayInputStream(encoded.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))) {
            readCover(stream);
        } catch (IOException ignored) {
            // The book remains readable if the optional cover is invalid.
        }
    }

    private void addPeople(Element info, String tag, String label) {
        for (Element person : info.children()) {
            if (!person.normalName().equals(tag)) continue;
            List<String> parts = new ArrayList<>();
            for (String part : List.of("first-name", "middle-name", "last-name")) {
                String value = text(person, part);
                if (!value.isBlank()) parts.add(value);
            }
            add(label, parts.isEmpty() ? text(person, "nickname") : String.join(" ", parts));
        }
    }

    void readHtml(Document document) {
        title = document.title();
        for (Element node : document.select("head meta[content]")) {
            String name = node.attr("name").toLowerCase(Locale.ROOT);
            if (name.isBlank()) name = node.attr("itemprop").toLowerCase(Locale.ROOT);
            if (name.startsWith("dc.") || name.startsWith("dcterms.")) name = name.substring(name.indexOf('.') + 1);
            String content = node.attr("content");
            if (name.equals("author")) add("Автор", content);
            else add(LABELS.get(name), content);
            if (title.isBlank() && node.attr("property").equals("og:title")) title = content;
        }
        add("Язык", document.selectFirst("html").attr("lang"));
    }

    void readCover(InputStream stream) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Book.copy(stream, output, MAX_COVER);
        cover = output.toByteArray();
    }

    private static String text(Element parent, String tag) {
        Element element = parent.selectFirst(tag);
        return element == null ? "" : element.text();
    }

    void add(String label, String raw) {
        String value = raw.strip();
        if (label == null || value.isBlank()) return;
        if (value.length() > 8000) value = value.substring(0, 8000) + "…";
        List<String> values = fields.computeIfAbsent(label, unused -> new ArrayList<>());
        if (!values.contains(value)) values.add(value);
    }
}

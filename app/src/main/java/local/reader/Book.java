package local.reader;

import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.jsoup.Jsoup;
import org.jsoup.nodes.*;
import org.jsoup.parser.Parser;

final class Book {
    record Chapter(String title, int block) {}

    private static final int MAX_TEXT = 20 * 1024 * 1024;
    private static final Set<String> BLOCKS = Set.of(
            "p", "div", "section", "article", "body", "title", "subtitle", "li", "tr",
            "blockquote", "pre", "v", "stanza", "empty-line", "h1", "h2", "h3", "h4", "h5", "h6");
    private static final Set<String> HEADING_TAGS = Set.of("h1", "h2", "h3", "h4", "h5", "h6", "title", "subtitle");
    private static final Set<String> IGNORED_TAGS = Set.of("script", "style", "head", "binary", "svg", "template", "noscript");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Set<String> TEXT_HEADING_PREFIXES = Set.of(
            "глава", "часть", "книга", "пролог", "эпилог", "chapter", "part", "prologue", "epilogue");

    final BookDetails details = new BookDetails();
    final List<String> paragraphs = new ArrayList<>();
    final List<Chapter> chapters = new ArrayList<>();
    final Set<Integer> headings = new HashSet<>();
    private final Map<String, Integer> anchors = new HashMap<>();
    private int textRemaining = MAX_TEXT;

    static boolean supported(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".epub") || lower.endsWith(".fb2") || lower.endsWith(".txt")
                || lower.endsWith(".html") || lower.endsWith(".htm");
    }

    static List<String> entries(File file) throws IOException {
        try (ZipFile zip = new ZipFile(file)) {
            return zip.stream().filter(entry -> !entry.isDirectory() && supported(entry.getName()))
                    .map(ZipEntry::getName).sorted().collect(java.util.stream.Collectors.toList());
        }
    }

    static Book read(File file, String name, String entry) throws IOException {
        Book book = new Book();
        if (entry == null && name.toLowerCase(Locale.ROOT).endsWith(".epub")) {
            book.readEpub(file);
        } else if (entry == null) {
            try (InputStream input = new FileInputStream(file)) {
                book.readContent(name, input);
            }
        } else {
            try (ZipFile archive = new ZipFile(file); InputStream input = open(archive, entry)) {
                if (entry.toLowerCase(Locale.ROOT).endsWith(".epub")) {
                    File temp = File.createTempFile("nested-", ".epub", file.getParentFile());
                    try {
                        try (OutputStream output = new FileOutputStream(temp)) {
                            copy(input, output, 100 * 1024 * 1024L);
                        }
                        book.readEpub(temp);
                    } finally {
                        temp.delete();
                    }
                } else {
                    book.readContent(entry, input);
                }
            }
        }
        if (book.paragraphs.isEmpty()) throw new IOException("В книге нет текста");
        return book;
    }

    static void copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[16384];
        int count;
        while ((count = input.read(buffer)) != -1) {
            limit -= count;
            if (limit < 0) throw new IOException("Файл слишком большой");
            output.write(buffer, 0, count);
        }
    }

    private byte[] readText(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        copy(input, output, textRemaining);
        textRemaining -= output.size();
        return output.toByteArray();
    }

    private static String decode(byte[] bytes) {
        if (bytes.length >= 2 && ((bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe)
                || (bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff))) {
            return new String(bytes, StandardCharsets.UTF_16);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                    .replaceFirst("^\\uFEFF", "");
        } catch (CharacterCodingException ignored) {
            return new String(bytes, Charset.forName("windows-1251"));
        }
    }

    private void readContent(String name, InputStream input) throws IOException {
        byte[] bytes = readText(input);
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".txt")) {
            for (String line : decode(bytes).split("\\R")) {
                String text = line.strip();
                add(text, isTextHeading(text));
            }
        } else if (lower.endsWith(".fb2")) {
            Document document = parse(bytes, Parser.xmlParser());
            details.readFb2(document);
            for (Element body : document.select("FictionBook > body")) walk(body, new StringBuilder(), "");
        } else if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            Document document = parse(bytes, Parser.htmlParser());
            details.readHtml(document);
            walk(document.body(), new StringBuilder(), "");
        } else {
            throw new IOException("Формат книги не поддерживается");
        }
    }

    private static boolean isTextHeading(String text) {
        for (String prefix : TEXT_HEADING_PREFIXES) {
            if (text.length() - prefix.length() > 100
                    || !text.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
            if (text.length() == prefix.length()) return true;
            int next = text.codePointAt(prefix.length());
            if (!Character.isLetterOrDigit(next) && next != '_') return true;
        }
        return false;
    }

    private static Document parse(byte[] bytes, Parser parser) throws IOException {
        return Jsoup.parse(new ByteArrayInputStream(bytes), null, "", parser);
    }

    private static InputStream open(ZipFile zip, String path) throws IOException {
        ZipEntry entry = zip.getEntry(path);
        if (entry == null || entry.isDirectory()) throw new IOException("В архиве отсутствует файл " + path);
        return zip.getInputStream(entry);
    }

    private Document readDocument(ZipFile zip, String path, Parser parser) throws IOException {
        try (InputStream input = open(zip, path)) {
            return parse(readText(input), parser);
        }
    }

    private void readEpub(File file) throws IOException {
        try (ZipFile zip = new ZipFile(file)) {
            Element root = readDocument(zip, "META-INF/container.xml", Parser.xmlParser()).selectFirst("rootfile");
            if (root == null) throw new IOException("Не найдено описание EPUB");
            String packagePath = root.attr("full-path");
            Document manifest = readDocument(zip, packagePath, Parser.xmlParser());
            details.readEpub(manifest);
            Map<String, Element> items = new HashMap<>();
            Element nav = null;
            Element cover = null;
            for (Element item : manifest.select("manifest > item")) {
                items.put(item.id(), item);
                List<String> properties = Arrays.asList(item.attr("properties").split("\\s+"));
                if (properties.contains("nav")) nav = item;
                if (properties.contains("cover-image")) cover = item;
            }
            if (cover == null) {
                Element legacyCover = manifest.selectFirst("metadata > meta[name=cover]");
                if (legacyCover != null) cover = items.get(legacyCover.attr("content"));
            }
            if (cover != null && cover.attr("media-type").startsWith("image/")) {
                try (InputStream stream = open(zip, resolve(packagePath, cover.attr("href")).getPath())) {
                    details.readCover(stream);
                } catch (IOException | IllegalArgumentException ignored) {
                    // A broken optional cover does not prevent opening the book.
                }
            }
            List<Chapter> spine = new ArrayList<>();
            for (Element ref : manifest.select("spine > itemref")) {
                Element item = items.get(ref.attr("idref"));
                if (item == null || !item.attr("media-type").equals("application/xhtml+xml")) continue;
                String path = resolve(packagePath, item.attr("href")).getPath();
                Document page = readDocument(zip, path, Parser.htmlParser());
                int start = paragraphs.size();
                anchors.put(path, start);
                walk(page.body(), new StringBuilder(), path);
                if (paragraphs.size() > start) {
                    String heading = page.select("h1,h2,h3").first() == null
                            ? page.title() : page.select("h1,h2,h3").first().text();
                    spine.add(new Chapter(heading.isBlank() ? "Раздел " + (spine.size() + 1) : heading, start));
                }
            }

            List<Chapter> published = new ArrayList<>();
            if (nav != null) {
                String path = resolve(packagePath, nav.attr("href")).getPath();
                Document document = readDocument(zip, path, Parser.htmlParser());
                for (Element toc : document.select("nav")) {
                    if (!Arrays.asList(toc.attr("epub:type").split("\\s+")).contains("toc")
                            && !toc.attr("role").equals("doc-toc")) continue;
                    for (Element link : toc.select("a[href]")) addLink(published, path, link.attr("href"), link.text());
                    break;
                }
            }
            Element spineElement = manifest.selectFirst("spine");
            Element ncx = spineElement == null ? null : items.get(spineElement.attr("toc"));
            if (published.isEmpty() && ncx != null) {
                String path = resolve(packagePath, ncx.attr("href")).getPath();
                Document document = readDocument(zip, path, Parser.xmlParser());
                for (Element point : document.select("navPoint")) {
                    Element content = directChild(point, "content");
                    Element label = directChild(point, "navlabel");
                    if (content != null && label != null) addLink(published, path, content.attr("src"), label.text());
                }
            }
            if (!published.isEmpty()) {
                chapters.clear();
                chapters.addAll(published);
            } else if (chapters.isEmpty()) {
                chapters.addAll(spine);
            }
        } catch (IllegalArgumentException exception) {
            throw new IOException("Некорректная ссылка внутри EPUB", exception);
        }
    }

    private static Element directChild(Element parent, String name) {
        for (Element child : parent.children()) {
            if (child.normalName().equals(name)) return child;
        }
        return null;
    }

    private void addLink(List<Chapter> toc, String base, String href, String title) {
        URI target = resolve(base, href);
        String path = target.getPath();
        Integer block = target.getFragment() == null ? anchors.get(path) : anchors.get(path + "#" + target.getFragment());
        if (block != null && block < paragraphs.size() && !title.isBlank()) toc.add(new Chapter(title, block));
    }

    private static URI resolve(String base, String href) {
        try {
            URI relative = URI.create(href.replace(" ", "%20"));
            URI resolved = new URI(null, null, base, null).resolve(relative).normalize();
            if (resolved.isAbsolute() || resolved.getAuthority() != null || resolved.getPath() == null) {
                throw new IllegalArgumentException("Invalid book path");
            }
            return resolved;
        } catch (java.net.URISyntaxException exception) {
            throw new IllegalArgumentException(exception);
        }
    }

    private void walk(Element element, StringBuilder pending, String path) {
        String tag = element.normalName();
        if (IGNORED_TAGS.contains(tag)) return;
        boolean block = BLOCKS.contains(tag);
        if (block || element.hasAttr("id")) flush(pending);
        if (element.hasAttr("id")) anchors.putIfAbsent(path + "#" + element.id(), paragraphs.size());
        if (HEADING_TAGS.contains(tag)) {
            add(element.text(), true);
            return;
        }
        if (tag.equals("br")) flush(pending);
        for (Node node : element.childNodes()) {
            if (node instanceof TextNode text) pending.append(WHITESPACE.matcher(text.getWholeText()).replaceAll(" "));
            if (node instanceof Element child) walk(child, pending, path);
        }
        if (block) flush(pending);
    }

    private void flush(StringBuilder pending) {
        add(pending.toString().strip(), false);
        pending.setLength(0);
    }

    private void add(String text, boolean heading) {
        if (text.isBlank()) return;
        if (heading) {
            chapters.add(new Chapter(text, paragraphs.size()));
            headings.add(paragraphs.size());
        }
        paragraphs.add(text);
    }
}

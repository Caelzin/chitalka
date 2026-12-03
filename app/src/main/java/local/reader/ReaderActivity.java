package local.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.*;

public final class ReaderActivity extends Activity {
    private static final int OPEN_BOOK = 1;
    private static final int PAPER = Color.rgb(255, 253, 248);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable saveLater = this::saveReadingPosition;
    private SharedPreferences store;
    private ReaderView reader;
    private ScrollThumb bookThumb;
    private TextView title;
    private Button open;
    private Button back;
    private Button diagnostics;
    private LinearLayout library;
    private LibraryPager libraryPages;
    private Button booksTab;
    private Button marksTab;
    private int libraryTab;
    private final OnBackInvokedCallback closeBook = this::returnToLibrary;
    private boolean backRegistered;
    private boolean closingBook;
    private FrameLayout readerPage;
    private Button contents;
    private Button bookmarks;
    private ImageButton addBookmark;
    private ImageButton bookInfo;
    private LinearLayout bookTools;
    private Selection current;
    private Book book;
    private String script;
    private boolean ready;
    private boolean bookmarkPreview;
    private JSONObject requestedMark;

    private record LibraryMark(Selection selection, JSONObject position, int index) {}
    private record ListRow(String title, String subtitle) {}

    private static final class ReaderView extends WebView {
        ReaderView(Context context) {
            super(context);
        }

        int maximumScroll() {
            return Math.max(0, computeVerticalScrollRange() - computeVerticalScrollExtent());
        }
    }

    private record Selection(String source, String file, String name, String entry) {
        static Selection fromJson(JSONObject json) throws JSONException {
            return new Selection(json.getString("source"), json.getString("file"),
                    json.getString("name"), json.isNull("entry") ? null : json.getString("entry"));
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("source", source).put("file", file)
                    .put("name", name).put("entry", entry == null ? JSONObject.NULL : entry);
        }

        String key() {
            return source.length() + ":" + source + (entry == null ? "" : entry);
        }
        String label() {
            String label = entry == null ? name : entry;
            return label.substring(label.lastIndexOf('/') + 1);
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = getSharedPreferences("reader", MODE_PRIVATE);
        try (InputStream input = getAssets().open("reader.js")) {
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAPER);
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            WindowInsetsController controller = view.getWindowInsetsController();
            if (controller != null) {
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBars, lightBars);
            }
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header);
        back = button("‹", this::returnToLibrary);
        back.setTextSize(26);
        back.setContentDescription("Назад к списку книг");
        header.addView(back, new LinearLayout.LayoutParams(dp(42), dp(48)));
        title = new TextView(this);
        title.setTextSize(20);
        title.setTextColor(Color.rgb(38, 36, 32));
        title.setPadding(dp(18), 0, dp(8), 0);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        diagnostics = button("Журнал", this::showDiagnostics);
        header.addView(diagnostics, new LinearLayout.LayoutParams(dp(68), dp(48)));
        open = button("+", this::pickBook);
        open.setTextSize(24);
        open.setContentDescription("Открыть файл");
        header.addView(open, new LinearLayout.LayoutParams(dp(54), dp(48)));

        bookTools = new LinearLayout(this);
        root.addView(bookTools);
        contents = bookButton("Оглавление", this::showContents);
        bookmarks = bookButton("Закладки", this::showBookmarks);
        addBookmark = bookIcon(ReaderIcon.Kind.BOOKMARK, "Поставить закладку", () -> capture(true, null));
        bookInfo = bookIcon(ReaderIcon.Kind.INFO, "Информация о книге", this::showBookInfo);

        library = new LinearLayout(this);
        library.setOrientation(LinearLayout.VERTICAL);
        root.addView(library, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout tabs = new LinearLayout(this);
        tabs.setBaselineAligned(false);
        library.addView(tabs, new LinearLayout.LayoutParams(-1, dp(48)));
        booksTab = libraryTab(tabs, "Книги", 0);
        marksTab = libraryTab(tabs, "Закладки", 1);
        libraryPages = new LibraryPager(this, this::selectLibraryTab);
        library.addView(libraryPages, new LinearLayout.LayoutParams(-1, 0, 1));
        libraryTab = state == null ? 0 : state.getInt("libraryTab");
        FrameLayout page = readerPage = new FrameLayout(this);
        root.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
        reader = new ReaderView(this);
        reader.setVerticalScrollBarEnabled(false);
        reader.setBackgroundColor(PAPER);
        reader.getSettings().setJavaScriptEnabled(true);
        reader.getSettings().setBlockNetworkLoads(true);
        reader.getSettings().setAllowFileAccess(false);
        reader.getSettings().setAllowContentAccess(false);
        reader.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                if (current != null) {
                    ready = true;
                    setControls();
                    bookThumb.update();
                    scheduleSave();
                }
            }
        });
        reader.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            bookThumb.update();
            scheduleSave();
        });
        reader.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_POINTER_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL) scheduleSave();
            return false;
        });
        page.addView(reader, new FrameLayout.LayoutParams(-1, -1));
        bookThumb = new ScrollThumb(this, reader::getScrollY, reader::maximumScroll,
                y -> reader.scrollTo(0, y));
        page.addView(bookThumb, new FrameLayout.LayoutParams(dp(28), -1, Gravity.END));
        reader.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom)
                -> bookThumb.update());
        setContentView(root);
        setControls();

        renderLibrary();
        if (store.getBoolean("reading", true)) {
            try {
                JSONObject saved = new JSONObject(store.getString("last", "{}"));
                if (saved.has("file")) load(Selection.fromJson(saved), false);
            } catch (JSONException exception) {
                log().record("Ошибка восстановления книги", exception);
            }
        }
        loadMissingLibraryDetails();
    }

    private ReaderApplication log() {
        return (ReaderApplication) getApplication();
    }

    private void showDiagnostics() {
        String text = log().readDiagnostics();
        ScrollView scroll = new ScrollView(this);
        TextView details = new TextView(this);
        details.setPadding(dp(20), dp(12), dp(20), dp(12));
        details.setTextIsSelectable(true);
        details.setText(text);
        scroll.addView(details);
        new AlertDialog.Builder(this).setTitle("Журнал ошибок").setView(scroll)
                .setPositiveButton("Копировать", (dialog, button) -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    clipboard.setPrimaryClip(ClipData.newPlainText("Журнал Читалки", text));
                }).setNegativeButton("Закрыть", null).show();
    }

    private List<Selection> libraryBooks() {
        List<Selection> books = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(store.getString("library", "[]"));
            for (int i = 0; i < saved.length(); i++) books.add(Selection.fromJson(saved.getJSONObject(i)));
            if (books.isEmpty()) {
                JSONObject last = new JSONObject(store.getString("last", "{}"));
                if (last.has("file")) books.add(Selection.fromJson(last));
            }
        } catch (JSONException exception) {
            log().record("Ошибка чтения библиотеки", exception);
        }
        return books;
    }

    private Set<String> hiddenBooks() {
        return new HashSet<>(store.getStringSet("hiddenBooks", Set.of()));
    }

    private ListRow bookRow(Selection selection) {
        try {
            JSONObject details = new JSONObject(store.getString("details:" + selection.key(), "{}"));
            String title = details.optString("title");
            String author = details.optString("author");
            String primary = title.isBlank() ? selection.label() : title;
            if (!author.isBlank()) primary = author + " — " + primary;
            return new ListRow(primary, selection.label());
        } catch (JSONException exception) {
            return new ListRow(selection.label(), selection.label());
        }
    }

    private String bookDetailsJson(BookDetails details) throws JSONException {
        return new JSONObject().put("title", details.title)
                .put("author", String.join(", ", details.fields.getOrDefault("Автор", List.of()))).toString();
    }

    private void loadMissingLibraryDetails() {
        List<Selection> missing = new ArrayList<>();
        for (Selection selection : libraryBooks()) {
            if (!store.contains("details:" + selection.key())) missing.add(selection);
        }
        if (missing.isEmpty()) return;
        worker.execute(() -> {
            for (Selection selection : missing) {
                String key = "details:" + selection.key();
                if (store.contains(key)) continue;
                try {
                    Book parsed = Book.read(new File(getFilesDir(), selection.file()), selection.name(), selection.entry());
                    store.edit().putString(key, bookDetailsJson(parsed.details)).apply();
                } catch (IOException | JSONException | RuntimeException exception) {
                    log().record("Ошибка чтения сведений о книге", exception);
                }
            }
            runOnUiThread(() -> {
                if (!isDestroyed() && current == null) renderLibrary();
            });
        });
    }

    private void renderLibrary() {
        libraryPages.removeAllViews();
        List<Selection> visibleBooks = new ArrayList<>();
        List<LibraryMark> allMarks = new ArrayList<>();
        List<ListRow> books = new ArrayList<>();
        Set<String> hidden = hiddenBooks();
        for (Selection selection : libraryBooks()) {
            if (!hidden.contains(selection.key())) {
                visibleBooks.add(selection);
                books.add(bookRow(selection));
            }
            JSONArray saved = marks(selection);
            for (int i = saved.length() - 1; i >= 0; i--) {
                JSONObject mark = saved.optJSONObject(i);
                if (mark != null) allMarks.add(new LibraryMark(selection, mark, i));
            }
        }
        allMarks.sort(Comparator.comparingLong((LibraryMark mark) -> mark.position().optLong("time")).reversed());
        List<ListRow> markRows = new ArrayList<>();
        for (LibraryMark mark : allMarks) {
            markRows.add(new ListRow(bookRow(mark.selection()).title(),
                    mark.position().optString("excerpt", "Закладка")));
        }
        addLibraryPage("Нет книг", books, index -> openFromLibrary(visibleBooks.get(index), null),
                index -> showDeleteBook(visibleBooks.get(index)));
        addLibraryPage("Нет закладок", markRows, index -> {
            LibraryMark mark = allMarks.get(index);
            openFromLibrary(mark.selection(), mark.position());
        }, index -> {
            LibraryMark mark = allMarks.get(index);
            showDeleteBookmark(mark.selection(), mark.index(), this::renderLibrary);
        });
        selectLibraryTab(libraryTab);
    }

    private void showDeleteBook(Selection selection) {
        new AlertDialog.Builder(this).setItems(new String[]{"Удалить из списка"}, (dialog, index) -> {
            Set<String> hidden = hiddenBooks();
            hidden.add(selection.key());
            store.edit().putStringSet("hiddenBooks", hidden).apply();
            renderLibrary();
        }).show();
    }

    private void showDeleteBookmark(Selection selection, int index, Runnable update) {
        new AlertDialog.Builder(this).setItems(new String[]{"Удалить закладку"}, (dialog, which) -> {
            JSONArray saved = marks(selection);
            if (saved.remove(index) == null) return;
            store.edit().putString("marks:" + selection.key(), saved.toString()).apply();
            if (current != null && current.key().equals(selection.key())) {
                reader.evaluateJavascript("setBookmarkMarkers(" + markerPositions(selection) + ")", null);
            }
            update.run();
        }).show();
    }

    private Button libraryTab(LinearLayout tabs, String title, int index) {
        Button tab = button(title, () -> selectLibraryTab(index));
        tab.setTextSize(17);
        tabs.addView(tab, new LinearLayout.LayoutParams(0, -1, 1));
        return tab;
    }

    private void selectLibraryTab(int index) {
        if (index < 0 || index >= libraryPages.getChildCount()) return;
        libraryTab = index;
        libraryPages.setDisplayedChild(index);
        styleLibraryTab(booksTab, index == 0);
        styleLibraryTab(marksTab, index == 1);
    }

    private void styleLibraryTab(Button tab, boolean active) {
        tab.setSelected(active);
        tab.setTypeface(android.graphics.Typeface.DEFAULT, active
                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        int background = active ? Color.rgb(242, 235, 222) : PAPER;
        tab.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Color.rgb(224, 214, 194)),
                new android.graphics.drawable.ColorDrawable(background), null));
        tab.setTextColor(active ? Color.rgb(57, 48, 36) : Color.rgb(92, 83, 70));
    }

    private void addLibraryPage(String empty, List<ListRow> rows, Consumer<Integer> select, Consumer<Integer> longPress) {
        FrameLayout list = scrollingRows(rows.isEmpty() ? List.of(new ListRow(empty, null)) : rows,
                rows.isEmpty() ? null : select, longPress, 14, libraryPages.getChildCount() == 0 ? 1 : 3);
        libraryPages.addView(list, new FrameLayout.LayoutParams(-1, -1));
    }

    private void openFromLibrary(Selection selection, JSONObject mark) {
        if (!open.isEnabled()) return;
        requestedMark = mark;
        load(selection, false);
    }

    private void returnToLibrary() {
        if (current == null || closingBook) return;
        closingBook = true;
        store.edit().putBoolean("reading", false).apply();
        handler.removeCallbacks(saveLater);
        capture(false, () -> {
            closingBook = false;
            current = null;
            book = null;
            ready = false;
            bookmarkPreview = false;
            reader.stopLoading();
            setControls();
            renderLibrary();
        });
    }

    @Override public void onBackPressed() {
        if (current != null) returnToLibrary();
        else super.onBackPressed();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("libraryTab", libraryTab);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Button bookButton(String text, Runnable click) {
        Button button = button(text, click);
        bookTools.addView(button, new LinearLayout.LayoutParams(0, dp(48), 1));
        return button;
    }

    private ImageButton bookIcon(ReaderIcon.Kind kind, String description, Runnable click) {
        ImageButton button = new ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        FrameLayout iconBox = new FrameLayout(this);
        bookTools.addView(iconBox, new LinearLayout.LayoutParams(dp(48), dp(48)));
        iconBox.addView(button, new FrameLayout.LayoutParams(-1, -1));
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setImageDrawable(new ReaderIcon(kind));
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private Button button(String text, Runnable click) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private void setControls() {
        boolean reading = current != null;
        if (reading && !backRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, closeBook);
            backRegistered = true;
        } else if (!reading && backRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeBook);
            backRegistered = false;
        }
        int visibility = reading ? View.VISIBLE : View.GONE;
        title.setText(reading ? current.label() : "Библиотека");
        bookTools.setVisibility(visibility);
        readerPage.setVisibility(visibility);
        back.setVisibility(visibility);
        library.setVisibility(reading ? View.GONE : View.VISIBLE);
        diagnostics.setVisibility(reading ? View.GONE : View.VISIBLE);
        contents.setEnabled(ready);
        bookmarks.setEnabled(ready);
        addBookmark.setEnabled(ready);
        bookInfo.setEnabled(ready);
    }

    private void pickBook() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, OPEN_BOOK);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == OPEN_BOOK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            importBook(data.getData());
        }
    }

    private void importBook(Uri uri) {
        open.setEnabled(false);
        worker.execute(() -> {
            File file = new File(getFilesDir(), UUID.randomUUID().toString());
            try {
                String name = fileName(uri);
                boolean zip = name.toLowerCase(Locale.ROOT).endsWith(".zip");
                if (!zip && !Book.supported(name)) throw new IOException("Откройте EPUB, FB2, HTML, TXT или ZIP");
                try (InputStream input = getContentResolver().openInputStream(uri);
                     OutputStream output = new FileOutputStream(file)) {
                    if (input == null) throw new IOException("Файл недоступен");
                    Book.copy(input, output, 100 * 1024 * 1024L);
                }
                Selection selection = new Selection(uri.toString(), file.getName(), name, null);
                if (zip) {
                    List<String> entries = Book.entries(file);
                    if (entries.isEmpty()) throw new IOException("В архиве нет поддерживаемых книг");
                    runOnUiThread(() -> selectEntry(selection, entries));
                } else {
                    runOnUiThread(() -> load(selection, true));
                }
            } catch (IOException | RuntimeException exception) {
                file.delete();
                runOnUiThread(() -> failed(exception));
            }
        });
    }

    private String fileName(Uri uri) throws IOException {
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) return cursor.getString(0);
        }
        throw new IOException("Не удалось определить имя файла");
    }

    private void selectEntry(Selection selection, List<String> entries) {
        if (isDestroyed() || isFinishing()) {
            new File(getFilesDir(), selection.file()).delete();
            return;
        }
        if (entries.size() == 1) {
            load(new Selection(selection.source(), selection.file(), selection.name(), entries.get(0)), true);
            return;
        }
        AlertDialog dialog = listDialog("Книги в ZIP", entries.toArray(new String[0]), index ->
                load(new Selection(selection.source(), selection.file(), selection.name(), entries.get(index)), true));
        dialog.setOnCancelListener(window -> cancelImport(selection));
        dialog.show();
    }

    private void cancelImport(Selection selection) {
        new File(getFilesDir(), selection.file()).delete();
        open.setEnabled(true);
    }

    private void load(Selection selection, boolean imported) {
        if (isDestroyed() || isFinishing()) {
            if (imported) cancelImport(selection);
            return;
        }
        open.setEnabled(false);
        worker.execute(() -> {
            File file = new File(getFilesDir(), selection.file());
            try {
                Book parsed = Book.read(file, selection.name(), selection.entry());
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) {
                        if (imported) file.delete();
                        return;
                    }
                    capture(false, () -> showBook(selection, parsed, imported));
                });
            } catch (IOException | RuntimeException exception) {
                if (imported) file.delete();
                runOnUiThread(() -> failed(exception));
            }
        });
    }

    private void failed(Exception exception) {
        if (isDestroyed() || isFinishing()) return;
        requestedMark = null;
        log().record("Ошибка открытия книги", exception);
        open.setEnabled(true);
        error(exception.getLocalizedMessage());
    }

    private void error(String message) {
        new AlertDialog.Builder(this).setTitle("Не удалось открыть книгу")
                .setMessage(message).setPositiveButton("ОК", null).show();
    }

    private void showBook(Selection selection, Book parsed, boolean imported) {
        current = selection;
        book = parsed;
        ready = false;
        handler.removeCallbacks(saveLater);
        setControls();
        bookmarkPreview = requestedMark != null;
        JSONObject saved = bookmarkPreview ? requestedMark : position(selection);
        requestedMark = null;
        int size = store.getInt("size", 20);
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="ru"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'">
                <style>
                html { color-scheme: light; overflow-anchor: none; }
                body { margin: 0; background: #fffdf8; color: #262420; font-family: sans-serif; line-height: 1.55; }
                main { max-width: 39em; margin: auto; padding: 18px 28px 18px 22px; box-sizing: border-box; }
                p, h2 { margin: 0 0 .76em; overflow-wrap: anywhere; }
                h2 { font-size: 1.25em; font-weight: 650; }
                .bookmark-mark { position: absolute; left: 0; width: 2px; background: #c04a47; pointer-events: none; }
                </style></head>
                """);
        html.append("<body style=\"font-size:").append(size).append("px\" data-size=\"").append(size)
                .append("\" data-block=\"").append(saved.optInt("block")).append("\" data-offset=\"")
                .append(saved.optInt("offset")).append("\" data-marks=\"")
                .append(markerPositions(selection)).append("\"><main>");
        for (int i = 0; i < parsed.paragraphs.size(); i++) {
            String tag = parsed.headings.contains(i) ? "h2" : "p";
            html.append('<').append(tag).append('>').append(TextUtils.htmlEncode(parsed.paragraphs.get(i)))
                    .append("</").append(tag).append('>');
        }
        html.append("</main><script>").append(script).append("</script></body></html>");
        reader.loadDataWithBaseURL(null, html.toString(), "text/html", "UTF-8", null);
        try {
            List<Selection> existing = libraryBooks();
            JSONArray ordered = new JSONArray().put(selection.toJson());
            Selection replaced = null;
            for (Selection candidate : existing) {
                if (candidate.key().equals(selection.key())) replaced = candidate;
                else ordered.put(candidate.toJson());
            }
            SharedPreferences.Editor edit = store.edit().putString("last", selection.toJson().toString())
                    .putString("library", ordered.toString()).putBoolean("reading", true)
                    .putString("details:" + selection.key(), bookDetailsJson(parsed.details));
            if (imported) {
                Set<String> hidden = hiddenBooks();
                hidden.remove(selection.key());
                edit.putStringSet("hiddenBooks", hidden);
            }
            boolean savedLibrary = edit.commit();
            if (savedLibrary && replaced != null && !replaced.file().equals(selection.file())) {
                new File(getFilesDir(), replaced.file()).delete();
            }
        } catch (JSONException exception) {
            throw new IllegalStateException(exception);
        }
        open.setEnabled(true);
    }

    private JSONObject position(Selection selection) {
        try {
            return new JSONObject(store.getString("position:" + selection.key(), "{}"));
        } catch (JSONException exception) {
            return new JSONObject();
        }
    }

    private JSONArray marks(Selection selection) {
        try {
            return new JSONArray(store.getString("marks:" + selection.key(), "[]"));
        } catch (JSONException exception) {
            return new JSONArray();
        }
    }

    private void scheduleSave() {
        if (!handler.hasCallbacks(saveLater)) handler.postDelayed(saveLater, 120);
    }

    private void saveReadingPosition() {
        bookThumb.update();
        capture(false, null);
    }

    private void capture(boolean bookmark, Runnable whenDone) {
        if (!ready || current == null) {
            if (whenDone != null) whenDone.run();
            return;
        }
        Selection selection = current;
        reader.evaluateJavascript("snapshot()", result -> {
            if (isDestroyed() || selection != current) return;
            try {
                JSONObject position = new JSONObject(result);
                SharedPreferences.Editor edit = store.edit()
                        .putInt("size", position.getInt("size"));
                JSONObject savedPosition = new JSONObject().put("block", position.getInt("block"))
                        .put("offset", position.getInt("offset"));
                if (!bookmarkPreview) edit.putString("position:" + selection.key(), savedPosition.toString());
                if (bookmark) {
                    JSONArray saved = marks(selection);
                    saved.put(position.put("time", System.currentTimeMillis()));
                    edit.putString("marks:" + selection.key(), saved.toString());
                    reader.evaluateJavascript("addBookmarkMarker(" + position.getInt("block") + ","
                            + position.getInt("offset") + ")", null);
                    Toast.makeText(this, "Закладка добавлена", Toast.LENGTH_SHORT).show();
                }
                edit.apply();
            } catch (JSONException ignored) {
                // A page may be replaced before its script is ready.
            }
            if (whenDone != null) whenDone.run();
        });
    }

    private JSONArray markerPositions(Selection selection) {
        JSONArray points = new JSONArray();
        JSONArray saved = marks(selection);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject mark = saved.optJSONObject(i);
            if (mark != null) points.put(new JSONArray().put(mark.optInt("block")).put(mark.optInt("offset")));
        }
        return points;
    }

    private void showBookInfo() {
        BookDetails details = book.details;
        ScrollView scroll = new ScrollView(this);
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(24), dp(12), dp(24), dp(16));
        scroll.addView(rows);

        Bitmap cover = decodeCover(details.cover);
        if (cover != null) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(cover);
            image.setContentDescription("Обложка");
            image.setAdjustViewBounds(true);
            image.setMaxHeight(dp(240));
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            rows.addView(image, new LinearLayout.LayoutParams(-1, -2));
        }
        addInfoRow(rows, "Название", details.title.isBlank() ? current.label() : details.title);
        details.fields.forEach((label, values) -> addInfoRow(rows, label, String.join(", ", values)));
        if (!details.title.isBlank() && !current.label().equals(details.title)) {
            addInfoRow(rows, "Файл", current.label());
        }
        new AlertDialog.Builder(this).setTitle("О книге").setView(scroll)
                .setPositiveButton("Закрыть", null).show();
    }

    private Bitmap decodeCover(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        int dimension = Math.max(options.outWidth, options.outHeight);
        if (dimension <= 0) return null;
        options.inSampleSize = 1;
        while (dimension / options.inSampleSize > 1200) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
    }

    private void addInfoRow(LinearLayout parent, String label, String value) {
        TextView heading = new TextView(this);
        heading.setText(label);
        heading.setTextSize(13);
        heading.setTextColor(Color.rgb(109, 91, 67));
        heading.setPadding(0, dp(12), 0, dp(2));
        parent.addView(heading);
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(16);
        text.setTextIsSelectable(true);
        parent.addView(text);
    }

    private void jump(int block, int offset) {
        reader.evaluateJavascript("goTo(" + block + "," + offset + ")", value -> scheduleSave());
    }

    private void showContents() {
        List<Book.Chapter> chapters = book.chapters;
        showList("Оглавление", "В книге нет оглавления",
                chapters.stream().map(Book.Chapter::title).toArray(String[]::new),
                index -> jump(chapters.get(index).block(), 0));
    }

    private void showBookmarks() {
        Selection selection = current;
        JSONArray saved = marks(selection);
        if (saved.length() == 0) {
            showList("Закладки", "Закладок пока нет", new String[0], index -> {});
            return;
        }
        List<ListRow> rows = new ArrayList<>();
        for (int i = 0; i < saved.length(); i++) {
            rows.add(new ListRow(saved.optJSONObject(i).optString("excerpt", "Закладка"), null));
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Закладки")
                .setNegativeButton("Закрыть", null).create();
        dialog.setView(scrollingRows(rows, index -> {
            dialog.dismiss();
            JSONObject mark = saved.optJSONObject(index);
            capture(false, () -> {
                bookmarkPreview = true;
                jump(mark.optInt("block"), mark.optInt("offset"));
            });
        }, index -> showDeleteBookmark(selection, index, () -> {
            dialog.dismiss();
            showBookmarks();
        }), 24, 1));
        dialog.show();
    }

    private void showList(String heading, String emptyMessage, String[] labels, Consumer<Integer> select) {
        if (labels.length == 0) {
            new AlertDialog.Builder(this).setTitle(heading).setMessage(emptyMessage)
                    .setPositiveButton("ОК", null).show();
        } else {
            listDialog(heading, labels, select).show();
        }
    }

    private AlertDialog listDialog(String heading, String[] labels, Consumer<Integer> select) {
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(heading)
                .setNegativeButton("Отмена", (window, which) -> window.cancel()).create();
        List<ListRow> rows = new ArrayList<>(labels.length);
        for (String label : labels) rows.add(new ListRow(label, null));
        dialog.setView(scrollingRows(rows, index -> {
            dialog.dismiss();
            select.accept(index);
        }, null, 24, 1));
        return dialog;
    }

    private FrameLayout scrollingRows(List<ListRow> entries, Consumer<Integer> select,
                                      Consumer<Integer> longPress, int padding, int subtitleLines) {
        FrameLayout panel = new FrameLayout(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, new ScrollView.LayoutParams(-1, -2));
        panel.addView(scroll, new FrameLayout.LayoutParams(-1, -2));
        ScrollThumb thumb = new ScrollThumb(this, scroll::getScrollY,
                () -> Math.max(0, rows.getHeight() - scroll.getHeight()), y -> scroll.scrollTo(0, y));
        panel.addView(thumb, new FrameLayout.LayoutParams(dp(28), -1, Gravity.END));
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> thumb.update());
        panel.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom)
                -> thumb.update());

        android.util.TypedValue selectable = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, selectable, true);
        for (int i = 0; i < entries.size(); i++) {
            int index = i;
            ListRow entry = entries.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(padding), dp(12), dp(30), dp(12));
            row.setMinimumHeight(dp(48));
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView primary = new TextView(this);
            primary.setText(entry.title());
            primary.setTextSize(16);
            primary.setTextColor(Color.rgb(38, 36, 32));
            if (entry.subtitle() != null) {
                primary.setMaxLines(3);
                primary.setEllipsize(TextUtils.TruncateAt.END);
            }
            row.addView(primary, new LinearLayout.LayoutParams(-1, -2));
            if (entry.subtitle() != null) {
                TextView subtitle = new TextView(this);
                subtitle.setText(entry.subtitle());
                subtitle.setTextSize(12);
                subtitle.setTextColor(Color.rgb(117, 110, 97));
                subtitle.setPadding(0, dp(3), 0, 0);
                subtitle.setMaxLines(subtitleLines);
                subtitle.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));
            }
            if (select != null) {
                row.setBackgroundResource(selectable.resourceId);
                row.setFocusable(true);
                row.setOnClickListener(view -> select.accept(index));
            }
            if (longPress != null) row.setOnLongClickListener(view -> {
                longPress.accept(index);
                return true;
            });
            rows.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        return panel;
    }

    @Override protected void onPause() {
        handler.removeCallbacks(saveLater);
        capture(false, null);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (backRegistered) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeBook);
        handler.removeCallbacks(saveLater);
        worker.shutdown();
        reader.destroy();
        super.onDestroy();
    }
}

package local.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.json.*;

public final class ReaderActivity extends Activity {
    private static final int OPEN_BOOK = 1;
    private static final int EXPORT_SETTINGS = 2;
    private static final int IMPORT_SETTINGS = 3;
    private static final long SCROLL_UNDO_TIMEOUT_MS = 10_000;
    private static final long LIBRARY_SYNC_INTERVAL_MS = 30 * 60 * 1000L;
    private static final long POSITION_SYNC_INTERVAL_MS = 10 * 60 * 1000L;
    private static final String LAST_LIBRARY_SYNC = "dav.lastLibrarySync";
    private static final int MIN_TEXT_SIZE = 12;
    private static final int MAX_TEXT_SIZE = 42;
    private static final ReadingStyle DEFAULT_READING_STYLE = new ReadingStyle(1, 0, 1, false, 20, false);
    private static final int E_INK_BACKGROUND = 4;
    private static final int[] READING_MARGINS = {12, 22, 36};
    private static final int[] READING_PALETTES = {
            R.style.ReaderPalette_Cream, R.style.ReaderPalette_White,
            R.style.ReaderPalette_Sepia, R.style.ReaderPalette_Green, R.style.ReaderPalette_White
    };
    private static final float[] PAGE_TAP_EDGES = {0f, .2f, .3f};
    private enum TapAction {
        NONE("Без действия"), PREVIOUS("Предыдущая страница"),
        NEXT("Следующая страница"), MENU("Показать или скрыть панели");

        final String label;

        TapAction(String label) {
            this.label = label;
        }
    }

    private enum TapZone {
        LEFT("Слева", "readingTapLeft", TapAction.PREVIOUS),
        RIGHT("Справа", "readingTapRight", TapAction.NEXT),
        BOTTOM("Снизу", "readingTapBottom", TapAction.NEXT),
        CENTER("В центре", "readingTapCenter", TapAction.MENU);

        final String label;
        final String key;
        final TapAction defaultAction;

        TapZone(String label, String key, TapAction defaultAction) {
            this.label = label;
            this.key = key;
            this.defaultAction = defaultAction;
        }
    }

    private static final String[] READING_LINE_HEIGHTS = {"1.35", "1.55", "1.8"};
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService catalogDownloadWorker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable saveLater = this::saveReadingPosition;
    private final Runnable hideScrollUndo = this::hideScrollUndo;
    private SharedPreferences store;
    private ReaderView reader;
    private ScrollThumb bookThumb;
    private Button pageCounter;
    private PageJump pageJump;
    private Button scrollUndo;
    private int scrollUndoPosition;
    private TextView title;
    private Button open;
    private Button back;
    private LinearLayout library;
    private LibraryPager libraryPages;
    private LinearLayout libraryTabs;
    private ImageButton historyTab;
    private ImageButton downloadsTab;
    private ImageButton catalogsTab;
    private CatalogBrowser catalogs;
    private boolean catalogDownloadRunning;
    private String downloadingPublication;
    private LibrarySync sync;
    private boolean syncing;
    private PendingLibrarySync pendingLibrarySync;
    private boolean resumed;
    private final Runnable syncLater = () -> synchronize(false);
    private final Runnable positionSyncLater = this::syncOpenPosition;
    private long lastPositionSync;
    private String lastViewportPosition;
    private String displayedSavedPosition;
    private int resumeGeneration;
    private JSONObject searchOrigin;
    private static final String DAV_SETTINGS = "dav.settings";
    private static final String OPENED_BOOKS = "openedBooks";
    private int libraryTab;
    private final OnBackInvokedCallback navigateBack = this::backWithinLibrary;
    private boolean backRegistered;
    private boolean closingBook;
    private FrameLayout screen;
    private FrameLayout readerPage;
    private Button contents;
    private ImageButton bookMenu;
    private ImageButton libraryMenu;
    private ImageButton addBookmark;
    private ImageButton bookInfo;
    private LinearLayout chrome;
    private LinearLayout header;
    private LinearLayout bookTools;
    private boolean readingChromeHidden;
    private Selection current;
    private Book book;
    private String script;
    private boolean ready;
    private boolean bookmarkPreview;
    private boolean pagedReading;
    private boolean pageGesture;
    private boolean pageMoved;
    private boolean systemEdgeGesture;
    private final int[] screenLocation = new int[2];
    private float pageDownX;
    private float pageDownY;
    private static final long MAX_IMPORT_BYTES = 100 * 1024 * 1024L;
    private FileObserver copyObserver;
    private boolean copyLossShown;
    private Relink pendingRelink;

    private record Relink(Selection selection, JSONObject bookmark) {}

    private record PendingLibrarySync(ReaderHttp.Server server, JSONObject items) {}
    private JSONObject requestedMark;

    private record LibraryMark(Selection selection, JSONObject position, int index) {}
    record ListRow(String title, String subtitle, ReaderIcon.Kind icon) {
        ListRow(String title, String subtitle) {
            this(title, subtitle, null);
        }
    }

    private record ReadingStyle(int margin, int background, int spacing, boolean paged, int size, boolean paragraphIndent) {}

    private static final class ReaderView extends WebView {
        ReaderView(Context context) {
            super(context);
        }

        int maximumScroll() {
            return Math.max(0, computeVerticalScrollRange() - computeVerticalScrollExtent());
        }
    }

    private record Selection(String source, String file, String name, String entry, String libraryKey) {
        Selection(String source, String file, String name, String entry) {
            this(source, file, name, entry, "");
        }

        Selection withEntry(String selectedEntry) {
            String key = libraryKey.startsWith("opds:") && entry == null
                    ? libraryKey + ":" + selectedEntry : libraryKey;
            return new Selection(source, file, name, selectedEntry, key);
        }

        static Selection fromJson(JSONObject json) throws JSONException {
            return new Selection(json.getString("source"), json.getString("file"),
                    json.getString("name"), json.isNull("entry") ? null : json.getString("entry"), json.optString("key"));
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("source", source).put("file", file)
                    .put("name", name).put("entry", entry == null ? JSONObject.NULL : entry).put("key", libraryKey);
        }

        String key() {
            return libraryKey.isEmpty() ? source.length() + ":" + source + (entry == null ? "" : entry) : libraryKey;
        }
        String label() {
            String label = entry == null ? name : entry;
            return label.substring(label.lastIndexOf('/') + 1);
        }
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        store = getSharedPreferences("reader", MODE_PRIVATE);
        pagedReading = store.getBoolean("readingPaged", DEFAULT_READING_STYLE.paged());
        catalogs = new CatalogBrowser(this, store, worker);
        sync = new LibrarySync(store);
        if (!store.contains(OPENED_BOOKS)) {
            Set<String> opened = new HashSet<>();
            for (Selection selection : libraryBooks()) opened.add(selection.key());
            store.edit().putStringSet(OPENED_BOOKS, opened).apply();
        }
        new File(getFilesDir(), "diagnostics.log").delete();
        if (state != null && state.containsKey("relink")) {
            try {
                pendingRelink = new Relink(Selection.fromJson(new JSONObject(state.getString("relink"))),
                        state.containsKey("relinkMark") ? new JSONObject(state.getString("relinkMark")) : null);
            } catch (JSONException ignored) {
                // An invalid picker state can be discarded without changing the saved library.
            }
        }
        try (InputStream input = getAssets().open("reader.js")) {
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }

        FrameLayout root = screen = new FrameLayout(this);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setNavigationBarContrastEnforced(false);
        WindowManager.LayoutParams window = getWindow().getAttributes();
        window.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(window);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int top = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            view.setPadding(bars.left, 0, bars.right, bars.bottom);
            chrome.setPadding(0, top, 0, 0);
            updateCatalogChrome();
            int cameraInset = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout()).top;
            FrameLayout.LayoutParams pageLayout = (FrameLayout.LayoutParams) readerPage.getLayoutParams();
            if (pageLayout.topMargin != cameraInset) {
                pageLayout.topMargin = cameraInset;
                readerPage.setLayoutParams(pageLayout);
                updateReadingInset();
            }
            WindowInsetsController controller = view.getWindowInsetsController();
            if (controller != null) {
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBars, lightBars);
            }
            return insets;
        });

        LinearLayout foreground = new LinearLayout(this);
        foreground.setOrientation(LinearLayout.VERTICAL);
        root.addView(foreground, new FrameLayout.LayoutParams(-1, -1));
        chrome = new LinearLayout(this);
        chrome.setOrientation(LinearLayout.VERTICAL);
        foreground.addView(chrome, new LinearLayout.LayoutParams(-1, -2));
        chrome.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom)
                -> updateReadingInset());

        header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        chrome.addView(header);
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
        libraryTabs = new LinearLayout(this);
        libraryTabs.setBaselineAligned(false);
        header.addView(libraryTabs, new LinearLayout.LayoutParams(0, dp(48), 1));
        historyTab = libraryTab(ReaderIcon.Kind.HISTORY, "История", 0);
        downloadsTab = libraryTab(ReaderIcon.Kind.DOWNLOAD, "Скачанные", 1);
        catalogsTab = libraryTab(ReaderIcon.Kind.NETWORK, "Сетевые библиотеки", 2);
        open = button("+", this::pickBook);
        open.setTextSize(24);
        open.setContentDescription("Открыть файл");
        header.addView(open, new LinearLayout.LayoutParams(dp(54), dp(48)));
        libraryMenu = iconButton(ReaderIcon.Kind.MORE, "Меню библиотеки", () -> showMenu(libraryMenu));
        header.addView(libraryMenu, new LinearLayout.LayoutParams(dp(48), dp(48)));

        bookTools = new LinearLayout(this);
        chrome.addView(bookTools);
        contents = bookButton("Оглавление", this::showContents);
        addBookmark = bookIcon(ReaderIcon.Kind.BOOKMARK, "Поставить закладку", () -> capture(true, null));
        bookInfo = bookIcon(ReaderIcon.Kind.INFO, "Информация о книге", this::showBookInfo);
        bookMenu = bookIcon(ReaderIcon.Kind.MORE, "Меню книги", () -> showMenu(bookMenu));

        library = new LinearLayout(this);
        library.setOrientation(LinearLayout.VERTICAL);
        foreground.addView(library, new LinearLayout.LayoutParams(-1, 0, 1));
        libraryPages = new LibraryPager(this, this::selectLibraryTab);
        library.addView(libraryPages, new LinearLayout.LayoutParams(-1, 0, 1));
        libraryTab = state == null ? 0 : state.getInt("libraryTab");
        FrameLayout page = readerPage = new FrameLayout(this);
        root.addView(page, 0, new FrameLayout.LayoutParams(-1, -1));
        reader = new ReaderView(this);
        reader.setVerticalScrollBarEnabled(false);
        reader.setHorizontalScrollBarEnabled(false);
        applyPalette(readingStyle());
        reader.getSettings().setSupportZoom(false);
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
                    capture(false, null);
                    schedulePositionSync();
                }
            }
        });
        reader.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
            bookThumb.update();
            scheduleSave();
        });
        GestureDetector readingTaps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                if (!ready || !hasWindowFocus() || !inMenuZone(tapX(event), tapY(event))) return false;
                toggleReadingMenu();
                return true;
            }
        });
        reader.setOnTouchListener((view, event) -> {
            if (pagedReading) handlePageTouch(event, null);
            else readingTaps.onTouchEvent(event);
            if (event.getActionMasked() == MotionEvent.ACTION_POINTER_DOWN) hideScrollUndo();
            if (event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_POINTER_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL) scheduleSave();
            return false;
        });
        page.addView(reader, new FrameLayout.LayoutParams(-1, -1));
        bookThumb = new ScrollThumb(this, reader::getScrollY, reader::maximumScroll,
                y -> reader.scrollTo(0, y), this::showScrollUndo);
        page.addView(bookThumb, new FrameLayout.LayoutParams(dp(28), -1, Gravity.END));
        pageCounter = button("", this::showPageJump);
        pageCounter.setTextSize(12);
        pageCounter.setTextColor(Color.BLACK);
        pageCounter.setPadding(dp(20), 0, dp(20), 0);
        pageCounter.setVisibility(View.GONE);
        page.addView(pageCounter, new FrameLayout.LayoutParams(-2, dp(36), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        scrollUndo = button("Отменить скролл", () -> {
            hideScrollUndo();
            reader.scrollTo(0, scrollUndoPosition);
            scheduleSave();
        });
        GradientDrawable undoBackground = new GradientDrawable();
        undoBackground.setCornerRadius(dp(24));
        undoBackground.setColor(Color.rgb(65, 53, 38));
        scrollUndo.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33ffffff), undoBackground, null));
        scrollUndo.setElevation(dp(4));
        scrollUndo.setTextColor(Color.WHITE);
        scrollUndo.setTextSize(14);
        scrollUndo.setPadding(dp(20), 0, dp(20), 0);
        scrollUndo.setVisibility(View.GONE);
        FrameLayout.LayoutParams undoLayout = new FrameLayout.LayoutParams(-2, dp(48),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        undoLayout.bottomMargin = dp(16);
        page.addView(scrollUndo, undoLayout);
        reader.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            bookThumb.update();
            if (pagedReading && (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)) {
                scheduleSave();
            }
        });
        setContentView(root);
        setControls();

        recoverInterruptedDeletions();
        renderLibrary();
        observeLocalCopies();
        if (pendingRelink == null && store.getBoolean("reading", true)) {
            try {
                JSONObject saved = new JSONObject(store.getString("last", "{}"));
                if (saved.has("file")) load(Selection.fromJson(saved), false);
            } catch (JSONException ignored) {
                store.edit().putBoolean("reading", false).apply();
            }
        }
        loadMissingLibraryDetails();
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
        } catch (JSONException ignored) {
            // Keep any entries already read.
        }
        return books;
    }

    private Set<String> hiddenBooks() {
        return new HashSet<>(store.getStringSet("hiddenBooks", Set.of()));
    }

    private List<Selection> visibleLibraryBooks() {
        Set<String> hidden = hiddenBooks();
        return libraryBooks().stream().filter(book -> !hidden.contains(book.key())).toList();
    }

    private ListRow bookRow(Selection selection) {
        return bookRow(selection, false);
    }

    private ListRow bookRow(Selection selection, boolean showSource) {
        String subtitle = null;
        ReaderIcon.Kind source = null;
        if (showSource) {
            source = selection.libraryKey().startsWith("opds:") ? ReaderIcon.Kind.NETWORK : ReaderIcon.Kind.DEVICE;
        }
        if (store.contains(DAV_SETTINGS)) {
            boolean confirmed = sync.bookConfirmed(selection.key());
            if (confirmed) {
                subtitle = localCopy(selection).isFile() ? "Сохранено в WebDAV" : "Только в WebDAV";
            } else {
                subtitle = "Ожидает отправки в WebDAV";
            }
        }
        try {
            JSONObject details = new JSONObject(store.getString("details:" + selection.key(), "{}"));
            String title = details.optString("title");
            String author = details.optString("author");
            String primary = title.isBlank() ? selection.label() : title;
            if (!author.isBlank()) primary = author + " — " + primary;
            return new ListRow(primary, subtitle, source);
        } catch (JSONException exception) {
            return new ListRow(selection.label(), subtitle, source);
        }
    }

    private String bookDetailsJson(BookDetails details) throws JSONException {
        return new JSONObject().put("title", details.title)
                .put("author", String.join(", ", details.fields.getOrDefault("Автор", List.of()))).toString();
    }

    private void loadMissingLibraryDetails() {
        List<Selection> missing = new ArrayList<>();
        for (Selection selection : libraryBooks()) {
            if (localCopy(selection).isFile() && !store.contains("details:" + selection.key())) missing.add(selection);
        }
        if (missing.isEmpty()) return;
        worker.execute(() -> {
            for (Selection selection : missing) {
                String key = "details:" + selection.key();
                if (store.contains(key)) continue;
                try {
                    Book parsed = Book.read(localCopy(selection), selection.name(), selection.entry());
                    store.edit().putString(key, bookDetailsJson(parsed.details)).apply();
                } catch (IOException | JSONException | RuntimeException ignored) {
                    // The filename remains available if metadata cannot be read.
                }
            }
            runOnUiThread(() -> {
                if (!isDestroyed() && current == null) renderLibrary();
            });
        });
    }

    private void renderLibrary() {
        libraryPages.removeAllViews();
        Set<String> opened = store.getStringSet(OPENED_BOOKS, Set.of());
        List<Selection> visible = visibleLibraryBooks();
        addBooksPage("История пока пуста",
                visible.stream().filter(book -> opened.contains(book.key())).toList(), true);
        addBooksPage("Нет неоткрытых книг",
                visible.stream().filter(book -> !opened.contains(book.key())).toList(), false);
        libraryPages.addView(catalogs.libraryPage(), new FrameLayout.LayoutParams(-1, -1));
        selectLibraryTab(libraryTab);
    }

    private void addBooksPage(String empty, List<Selection> books, boolean showSource) {
        addLibraryPage(empty, books.stream().map(book -> bookRow(book, showSource)).toList(),
                index -> openFromLibrary(books.get(index), null), index -> showBookActions(books.get(index)));
    }

    private void showLibraryBookmarks() {
        List<LibraryMark> allMarks = new ArrayList<>();
        for (Selection selection : visibleLibraryBooks()) {
            JSONArray saved = marks(selection);
            for (int i = saved.length() - 1; i >= 0; i--) {
                JSONObject mark = saved.optJSONObject(i);
                if (mark != null) allMarks.add(new LibraryMark(selection, mark, i));
            }
        }
        allMarks.sort(Comparator.comparingLong((LibraryMark mark) -> mark.position().optLong("time")).reversed());
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Закладки")
                .setNegativeButton("Закрыть", null).create();
        if (allMarks.isEmpty()) {
            dialog.setMessage("Нет закладок");
        } else {
            List<ListRow> rows = new ArrayList<>();
            for (LibraryMark mark : allMarks) {
                rows.add(new ListRow(bookRow(mark.selection()).title(),
                        mark.position().optString("excerpt", "Закладка")));
            }
            dialog.setView(scrollingRows(rows, index -> {
                dialog.dismiss();
                LibraryMark mark = allMarks.get(index);
                visibleLibraryBooks().stream().filter(book -> book.key().equals(mark.selection().key()))
                        .findFirst().ifPresent(book -> openFromLibrary(book, mark.position()));
            }, index -> {
                LibraryMark mark = allMarks.get(index);
                showDeleteBookmark(mark.selection(), mark.index(), () -> {
                    dialog.dismiss();
                    showLibraryBookmarks();
                });
            }, 24, 2));
        }
        showDialog(dialog);
    }

    private void showBookSearch() {
        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Название или автор");
        showDialog(new AlertDialog.Builder(this).setTitle("Найти в библиотеке").setView(search)
                .setNegativeButton("Отмена", null).setPositiveButton("Найти", (window, button) -> {
                    String query = search.getText().toString().strip().toLowerCase(Locale.ROOT);
                    Set<String> hidden = hiddenBooks();
                    List<Selection> matches = libraryBooks().stream()
                            .filter(book -> !hidden.contains(book.key()))
                            .filter(book -> bookRow(book).title().toLowerCase(Locale.ROOT).contains(query)
                                    || book.label().toLowerCase(Locale.ROOT).contains(query)).toList();
                    AlertDialog result = new AlertDialog.Builder(this).setTitle("Результаты поиска")
                            .setNegativeButton("Закрыть", null)
                            .setNeutralButton("Новый поиск", (dialog, index) -> showBookSearch()).create();
                    if (matches.isEmpty()) result.setMessage("Ничего не найдено");
                    else result.setView(scrollingRows(matches.stream().map(this::bookRow).toList(), index -> {
                        result.dismiss();
                        openFromLibrary(matches.get(index), null);
                    }, index -> {
                        result.dismiss();
                        showBookActions(matches.get(index));
                    }, 24, 2));
                    showDialog(result);
                }).create());
    }

    private void showBookActions(Selection selection) {
        showDialog(new AlertDialog.Builder(this).setTitle("Удалить копию книги?")
                .setMessage(bookRow(selection).title() + "\nКопия будет убрана из синхронизации Читалки. "
                        + "Позиция, закладки и данные в сетевом каталоге сохранятся.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить копию", (window, button) -> deleteLibraryBook(selection)).create());
    }

    private void deleteLibraryBook(Selection selection) {
        if (!open.isEnabled()) return;
        File copy = localCopy(selection);
        File staged = new File(getFilesDir(), selection.file() + ".deleting");
        try {
            JSONArray remaining = new JSONArray();
            for (Selection book : libraryBooks()) {
                if (!book.key().equals(selection.key())) remaining.put(book.toJson());
            }
            Set<String> hidden = hiddenBooks();
            hidden.remove(selection.key());
            SharedPreferences.Editor edit = store.edit().putString("library", remaining.toString())
                    .putStringSet("hiddenBooks", hidden);
            sync.change(edit, "book:" + selection.key(), null);
            JSONObject last = new JSONObject(store.getString("last", "{}"));
            if (last.has("file") && Selection.fromJson(last).key().equals(selection.key())) {
                edit.remove("last").putBoolean("reading", false);
            }
            if (copy.exists()) Files.move(copy.toPath(), staged.toPath());
            if (!edit.commit()) {
                if (staged.exists()) Files.move(staged.toPath(), copy.toPath());
                throw new IOException("Не удалось сохранить изменения библиотеки");
            }
            if (staged.exists()) Files.delete(staged.toPath());
            renderLibrary();
            if (davServer() != null && !syncing) synchronize(false);
        } catch (IOException | JSONException exception) {
            renderLibrary();
            showDialog(new AlertDialog.Builder(this).setTitle("Не удалось удалить копию")
                    .setMessage(exception.getLocalizedMessage()).setPositiveButton("ОК", null).create());
        }
    }

    private File localCopy(Selection selection) {
        return new File(getFilesDir(), selection.file());
    }

    private void observeLocalCopies() {
        copyObserver = new FileObserver(getFilesDir(), FileObserver.DELETE | FileObserver.MOVED_FROM | FileObserver.ATTRIB) {
            @Override public void onEvent(int event, String path) {
                runOnUiThread(() -> {
                    if (current != null && current.file().equals(path)) checkCurrentCopy();
                });
            }
        };
        copyObserver.startWatching();
    }

    private void checkCurrentCopy() {
        if (isDestroyed() || current == null || copyLossShown) return;
        File file = localCopy(current);
        if (file.isFile() && file.canRead()) return;
        copyLossShown = true;
        Toast.makeText(this, "Копия книги недоступна. Открытый текст можно дочитать.", Toast.LENGTH_LONG).show();
    }

    private void recoverInterruptedDeletions() {
        File[] stagedFiles = getFilesDir().listFiles((dir, name) -> name.endsWith(".deleting"));
        if (stagedFiles == null) return;
        Set<String> existing = new HashSet<>();
        for (Selection selection : libraryBooks()) existing.add(selection.file());
        for (File staged : stagedFiles) {
            String name = staged.getName().substring(0, staged.getName().length() - ".deleting".length());
            try {
                File original = new File(getFilesDir(), name);
                if (existing.contains(name) && !original.exists()) Files.move(staged.toPath(), original.toPath());
                else Files.delete(staged.toPath());
            } catch (IOException ignored) {
                // Leave the staged file so recovery can retry on the next launch.
            }
        }
    }

    private void showDeleteBookmark(Selection selection, int index, Runnable update) {
        showDialog(new AlertDialog.Builder(this).setItems(new String[]{"Удалить закладку"}, (dialog, which) -> {
            JSONArray saved = marks(selection);
            if (saved.remove(index) == null) return;
            SharedPreferences.Editor edit = store.edit();
            setSynced(edit, "marks:" + selection.key(), saved.toString());
            edit.apply();
            if (current != null && current.key().equals(selection.key())) {
                reader.evaluateJavascript("setBookmarkMarkers(" + markerPositions(selection) + ")", null);
            }
            update.run();
        }).create());
    }

    private ImageButton libraryTab(ReaderIcon.Kind icon, String label, int index) {
        ImageButton tab = iconButton(icon, label, () -> selectLibraryTab(index));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(10));
        background.setColor(new ColorStateList(new int[][]{{android.R.attr.state_selected}, {}},
                new int[]{Color.rgb(48, 42, 34), Color.TRANSPARENT}));
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(10));
        mask.setColor(Color.WHITE);
        tab.setBackground(new InsetDrawable(new RippleDrawable(
                ColorStateList.valueOf(0x407B7060), background, mask), dp(6), dp(5), dp(6), dp(5)));
        tab.setPadding(dp(12), dp(12), dp(12), dp(12));
        libraryTabs.addView(tab, new LinearLayout.LayoutParams(0, -1, 1));
        return tab;
    }

    private void selectLibraryTab(int index) {
        if (index < 0 || index >= libraryPages.getChildCount()) return;
        libraryTab = index;
        libraryPages.setDisplayedChild(index);
        styleLibraryTab(historyTab, index == 0);
        styleLibraryTab(downloadsTab, index == 1);
        styleLibraryTab(catalogsTab, index == 2);
        updateCatalogChrome();
        updateImportButton();
        updateBackNavigation();
    }

    private void styleLibraryTab(ImageButton tab, boolean active) {
        tab.setSelected(active);
        tab.setColorFilter(active ? Color.WHITE : Color.rgb(65, 53, 38));
    }

    private void updateImportButton() {
        open.setVisibility(current != null ? View.GONE : libraryTab <= 1 ? View.VISIBLE : View.INVISIBLE);
    }

    private void addLibraryPage(String empty, List<ListRow> rows, Consumer<Integer> select, Consumer<Integer> longPress) {
        FrameLayout list = scrollingRows(rows.isEmpty() ? List.of(new ListRow(empty, null)) : rows,
                rows.isEmpty() ? null : select, rows.isEmpty() ? null : longPress, 14, libraryPages.getChildCount() == 0 ? 2 : 3);
        libraryPages.addView(list, new FrameLayout.LayoutParams(-1, -1));
    }

    private void openFromLibrary(Selection selection, JSONObject mark) {
        if (!open.isEnabled()) return;
        requestedMark = mark;
        load(selection, false);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            systemEdgeGesture = false;
            if (current != null) {
                screen.getLocationOnScreen(screenLocation);
                systemEdgeGesture = event.getRawY() - screenLocation[1] < chrome.getPaddingTop();
            }
        }
        if (systemEdgeGesture) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                systemEdgeGesture = false;
            }
            return true;
        }
        return super.dispatchTouchEvent(event);
    }

    private void handlePageTouch(MotionEvent event, PageJump jump) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                pageGesture = ready && hasWindowFocus();
                pageMoved = false;
                pageDownX = event.getX();
                pageDownY = event.getY();
            }
            case MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> pageGesture = false;
            case MotionEvent.ACTION_MOVE -> {
                if (pageGesture) {
                    for (int i = 0; i < event.getHistorySize(); i++) {
                        trackPageMovement(event.getHistoricalX(i), event.getHistoricalY(i));
                    }
                    trackPageMovement(event.getX(), event.getY());
                }
            }
            case MotionEvent.ACTION_UP -> {
                if (!pageGesture) return;
                pageGesture = false;
                trackPageMovement(event.getX(), event.getY());
                int direction = pageTurnDirection(event.getX() - pageDownX, event.getY() - pageDownY);
                if (direction != 0) {
                    if (jump == null) turnReadingPage(direction);
                    else jump.close(direction);
                } else if (!pageMoved && jump == null) {
                    handlePageTap(tapX(event), tapY(event));
                }
            }
        }
    }

    private void trackPageMovement(float x, float y) {
        pageMoved |= Math.max(Math.abs(x - pageDownX), Math.abs(y - pageDownY)) > dp(12);
    }

    private int pageTurnDirection(float dx, float dy) {
        float horizontal = Math.abs(dx);
        float vertical = Math.abs(dy);
        if (horizontal >= dp(16) && horizontal >= 1.25f * vertical) return dx < 0 ? 1 : -1;
        if (vertical >= dp(16) && vertical >= 1.25f * horizontal) return dy < 0 ? 1 : -1;
        return 0;
    }

    private void handlePageTap(float x, float y) {
        float edge = PAGE_TAP_EDGES[tapZones()];
        TapZone zone;
        if (y >= .8f) zone = TapZone.BOTTOM;
        else if (x > 1f - edge) zone = TapZone.RIGHT;
        else if (x < edge) zone = TapZone.LEFT;
        else if (inMenuZone(x, y)) zone = TapZone.CENTER;
        else return;

        switch (TapAction.values()[savedStyleOption(zone.key, zone.defaultAction.ordinal(),
                TapAction.values().length)]) {
            case PREVIOUS -> turnReadingPage(-1);
            case NEXT -> turnReadingPage(1);
            case MENU -> toggleReadingMenu();
            case NONE -> {}
        }
    }

    private float tapX(MotionEvent event) {
        return event.getX() / Math.max(1, reader.getWidth());
    }

    private float tapY(MotionEvent event) {
        return event.getY() / Math.max(1, reader.getHeight());
    }

    private boolean inMenuZone(float x, float y) {
        return x >= .3f && x <= .7f && y >= .35f && y <= .65f;
    }

    private void toggleReadingMenu() {
        readingChromeHidden = !readingChromeHidden;
        updateReadingChrome();
    }

    private void turnReadingPage(int direction) {
        if (!ready || closingBook || !pagedReading) return;
        if (!readingChromeHidden) {
            readingChromeHidden = true;
            updateReadingChrome();
        }
        reader.evaluateJavascript("turnPage(" + direction + ")", result -> {
            if ("true".equals(result)) scheduleSave();
        });
    }

    private void updatePageCounter(int page, int pages) {
        if (!pagedReading || !ready || pages <= 0) return;
        pageCounter.setText((page + 1) + " / " + pages);
        String description = "Страница " + (page + 1) + " из " + pages;
        pageCounter.setContentDescription(pages == 1 ? description : description + ". Перейти к странице");
        pageCounter.setClickable(pages > 1);
        pageCounter.setVisibility(View.VISIBLE);
    }

    private void showPageJump() {
        Selection selection = current;
        if (!ready || !pagedReading || selection == null || pageJump != null) return;
        reader.evaluateJavascript("snapshot()", value -> {
            if (isDestroyed() || isFinishing() || closingBook || current != selection
                    || !pagedReading || pageJump != null) return;
            try {
                JSONObject start = new JSONObject(value);
                if (start.getInt("pages") <= 1) return;
                handler.removeCallbacks(saveLater);
                savePosition(selection, start, store.edit()).apply();
                pageJump = new PageJump(start);
                screen.addView(pageJump.overlay, new FrameLayout.LayoutParams(-1, -1));
            } catch (JSONException ignored) {
                // A book may close before the WebView responds.
            }
        });
    }

    private final class PageJump {
        final FrameLayout overlay = new FrameLayout(ReaderActivity.this);
        private final SeekBar slider = new SeekBar(ReaderActivity.this);
        private final TextView label = new TextView(ReaderActivity.this);
        private final int originPage;
        private final int originBlock;
        private final int originOffset;
        private final int pages;
        private final Runnable previewFrame = this::previewPage;
        private boolean previewQueued;
        private boolean closing;

        PageJump(JSONObject start) throws JSONException {
            originPage = start.getInt("page");
            originBlock = start.getInt("block");
            originOffset = start.getInt("offset");
            pages = start.getInt("pages");

            overlay.setClickable(true);
            overlay.setOnTouchListener((view, event) -> {
                handlePageTouch(event, this);
                return true;
            });
            overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            int background = paletteColor(readingStyle());
            LinearLayout top = new LinearLayout(ReaderActivity.this);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.setBackgroundColor(background);
            top.setPadding(0, chrome.getPaddingTop(), dp(12), 0);
            Button done = button("‹", this::close);
            done.setTextSize(26);
            done.setContentDescription("Назад к книге");
            top.addView(done, new LinearLayout.LayoutParams(dp(48), dp(48)));
            top.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
            label.setTextSize(16);
            Button undo = button("Отменить", this::undo);
            undo.setTextSize(14);
            undo.setPadding(dp(12), 0, dp(12), 0);
            top.addView(undo, new LinearLayout.LayoutParams(-2, dp(48)));
            overlay.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

            slider.setId(View.generateViewId());
            slider.setPadding(dp(18), 0, dp(18), 0);
            label.setLabelFor(slider.getId());
            slider.setBackgroundColor(background);
            slider.setMax(pages - 1);
            slider.setProgress(originPage);
            showPreviewPosition(originPage);
            overlay.addView(slider, new FrameLayout.LayoutParams(-1, dp(36), Gravity.BOTTOM));
            slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar bar, int page, boolean fromUser) {
                    showPreviewPosition(page);
                    if (fromUser && !previewQueued && !closing) {
                        previewQueued = true;
                        overlay.postOnAnimation(previewFrame);
                    }
                }

                @Override public void onStartTrackingTouch(SeekBar bar) {}
                @Override public void onStopTrackingTouch(SeekBar bar) {}
            });
        }

        private void showPreviewPosition(int page) {
            label.setText((page + 1) + " из " + pages + " · " + Math.round(page * 100.0 / (pages - 1)) + "%");
            updatePageCounter(page, pages);
        }

        private String jumpScript(boolean preview) {
            int page = slider.getProgress();
            return page == originPage ? "goTo(" + originBlock + "," + originOffset + ")"
                    : "goToPage(" + page + "," + preview + ")";
        }

        private void previewPage() {
            previewQueued = false;
            reader.evaluateJavascript(jumpScript(true), null);
        }

        private void undo() {
            if (closing) return;
            overlay.removeCallbacks(previewFrame);
            slider.setProgress(originPage);
            previewPage();
        }

        private void close() {
            close(0);
        }

        private void close(int direction) {
            if (closing) return;
            closing = true;
            slider.setEnabled(false);
            overlay.removeCallbacks(previewFrame);
            reader.evaluateJavascript(jumpScript(false), value -> {
                if (isDestroyed()) return;
                screen.removeView(overlay);
                pageJump = null;
                if (direction == 0) {
                    capture(false, null);
                } else {
                    turnReadingPage(direction);
                    scheduleSave();
                }
            });
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (pageJump == null && pagedReading && ready && current != null && !closingBook) {
            boolean volume = store.getBoolean("readingVolumeKeys", false);
            int direction = switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1;
                case KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> 1;
                case KeyEvent.KEYCODE_VOLUME_UP -> volume ? -1 : 0;
                case KeyEvent.KEYCODE_VOLUME_DOWN -> volume ? 1 : 0;
                default -> 0;
            };
            if (direction != 0) {
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    turnReadingPage(direction);
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void updateReadingMode() {
        bookThumb.setVisibility(pagedReading ? View.GONE : View.VISIBLE);
        if (!pagedReading || !ready) pageCounter.setVisibility(View.GONE);
        reader.setOverScrollMode(pagedReading ? View.OVER_SCROLL_NEVER : View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        pageGesture = false;
    }

    private void showScrollUndo(int previousPosition) {
        if (!ready || closingBook || pagedReading) return;
        scrollUndoPosition = previousPosition;
        scrollUndo.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideScrollUndo);
        handler.postDelayed(hideScrollUndo, SCROLL_UNDO_TIMEOUT_MS);
    }

    private void hideScrollUndo() {
        handler.removeCallbacks(hideScrollUndo);
        scrollUndo.setVisibility(View.GONE);
    }

    private void returnToLibrary() {
        if (current == null || closingBook) return;
        closingBook = true;
        Selection selection = current;
        hideScrollUndo();
        store.edit().putBoolean("reading", false).apply();
        handler.removeCallbacks(saveLater);
        capture(false, () -> {
            closingBook = false;
            current = null;
            book = null;
            ready = false;
            bookmarkPreview = false;
            reader.stopLoading();
            handler.removeCallbacks(positionSyncLater);
            applyPendingLibrarySync();
            setControls();
            renderLibrary();
            synchronizePosition(selection);
        });
    }

    private boolean hasBackDestination() {
        return current != null || libraryTab == 2 && catalogs.canGoBack();
    }

    private void backWithinLibrary() {
        if (pageJump != null) pageJump.close();
        else if (current != null) returnToLibrary();
        else catalogs.goBack();
    }

    @Override public void onBackPressed() {
        if (hasBackDestination()) backWithinLibrary();
        else super.onBackPressed();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("libraryTab", libraryTab);
        if (pendingRelink != null) {
            try {
                state.putString("relink", pendingRelink.selection().toJson().toString());
                if (pendingRelink.bookmark() != null) state.putString("relinkMark", pendingRelink.bookmark().toString());
            } catch (JSONException ignored) {
                // The user can choose the file again if the activity is recreated.
            }
        }
    }

    int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Button bookButton(String text, Runnable click) {
        Button button = button(text, click);
        bookTools.addView(button, new LinearLayout.LayoutParams(0, dp(48), 1));
        return button;
    }

    private ImageButton bookIcon(ReaderIcon.Kind kind, String description, Runnable click) {
        ImageButton button = iconButton(kind, description, click);
        bookTools.addView(button, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }

    ImageButton iconButton(ReaderIcon.Kind kind, String description, Runnable click) {
        ImageButton button = new ImageButton(this, null, android.R.attr.borderlessButtonStyle);
        button.setPadding(dp(12), dp(12), dp(12), dp(12));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setImageDrawable(new ReaderIcon(kind));
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setOnClickListener(view -> click.run());
        return button;
    }

    Button button(String text, Runnable click) {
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

    void updateBackNavigation() {
        boolean hasDestination = hasBackDestination();
        if (hasDestination == backRegistered) return;
        if (hasDestination) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY, navigateBack);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(navigateBack);
        }
        backRegistered = hasDestination;
    }

    private void setControls() {
        boolean reading = current != null;
        updateBackNavigation();
        updateReadingMode();
        int visibility = reading ? View.VISIBLE : View.GONE;
        title.setVisibility(visibility);
        if (reading) title.setText(currentBookTitle());
        libraryTabs.setVisibility(reading ? View.GONE : View.VISIBLE);
        updateImportButton();
        readerPage.setVisibility(visibility);
        back.setVisibility(visibility);
        library.setVisibility(reading ? View.GONE : View.VISIBLE);
        libraryMenu.setVisibility(reading ? View.GONE : View.VISIBLE);
        contents.setEnabled(ready);
        bookMenu.setEnabled(ready);
        addBookmark.setEnabled(ready);
        bookInfo.setEnabled(ready);
        updateReadingChrome();
    }

    private String currentBookTitle() {
        if (!book.details.title.isBlank()) return book.details.title;
        try {
            String title = new JSONObject(store.getString("details:" + current.key(), "{}")).optString("title");
            if (!title.isBlank()) return title;
        } catch (JSONException ignored) {
            // The book may not have stored metadata.
        }
        return current.label();
    }

    void updateCatalogChrome() {
        boolean catalogOpen = current == null && libraryTab == 2 && catalogs.isOpen();
        boolean readingHidden = current != null && readingChromeHidden;
        chrome.setVisibility(catalogOpen || readingHidden ? View.GONE : View.VISIBLE);
        library.setPadding(0, catalogOpen ? chrome.getPaddingTop() : 0, 0, 0);
        libraryPages.setSwipeEnabled(!catalogOpen);
    }

    private void updateReadingChrome() {
        boolean reading = current != null;
        boolean hidden = reading && readingChromeHidden;
        updateCatalogChrome();
        bookTools.setVisibility(reading ? View.VISIBLE : View.GONE);
        updateReadingInset();
        WindowInsetsController controller = getWindow().getDecorView().getWindowInsetsController();
        if (controller == null) return;
        if (hidden) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.statusBars());
        } else {
            controller.show(WindowInsets.Type.statusBars());
        }
    }

    private void updateReadingInset() {
        if (!ready || current == null) return;
        int cameraInset = ((FrameLayout.LayoutParams) readerPage.getLayoutParams()).topMargin;
        int covered = readingChromeHidden ? 0 : Math.max(0, chrome.getHeight() - cameraInset);
        float inset = covered / getResources().getDisplayMetrics().density;
        reader.evaluateJavascript("setReadingInset(" + inset + ")", null);
    }

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(paletteContext(readingStyle()), anchor, Gravity.END);
        if (anchor == bookMenu) {
            menu.getMenu().add("Закладки").setOnMenuItemClickListener(item -> {
                showBookmarks();
                return true;
            });
            menu.getMenu().add("Найти в тексте").setOnMenuItemClickListener(item -> {
                showTextSearch("");
                return true;
            });
            if (searchOrigin != null) {
                menu.getMenu().add("Вернуться к месту до поиска").setOnMenuItemClickListener(item -> {
                    jumpToTextSearchResult(searchOrigin);
                    searchOrigin = null;
                    return true;
                });
            }
        } else {
            menu.getMenu().add("Найти книгу").setOnMenuItemClickListener(item -> {
                showBookSearch();
                return true;
            });
            menu.getMenu().add("Закладки").setOnMenuItemClickListener(item -> {
                showLibraryBookmarks();
                return true;
            });
            menu.getMenu().add("Синхронизация").setOnMenuItemClickListener(item -> {
                showSyncSettings();
                return true;
            });
        }
        menu.getMenu().add("Настройки").setOnMenuItemClickListener(item -> {
            showReadingSettings();
            return true;
        });
        if (anchor == libraryMenu) {
            menu.getMenu().add("Копия настроек").setOnMenuItemClickListener(item -> {
                showSettingsBackup();
                return true;
            });
            menu.getMenu().add("О приложении").setOnMenuItemClickListener(item -> {
                showAbout();
                return true;
            });
        }
        menu.show();
    }

    private void showAbout() {
        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException exception) {
            version = null;
        }
        showDialog(new AlertDialog.Builder(this).setTitle("Читалка")
                .setMessage(version == null ? "Версия недоступна" : "Версия " + version)
                .setPositiveButton("Закрыть", null).create());
    }

    private void showTextSearch(String previousQuery) {
        Selection selection = current;
        if (selection == null || !ready) return;
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint("Слово или фраза");
        field.setText(previousQuery);
        showDialog(new AlertDialog.Builder(this).setTitle("Найти в тексте").setView(field)
                .setPositiveButton("Найти", (dialog, button) -> {
                    String query = field.getText().toString().strip();
                    if (query.isEmpty()) return;
                    reader.evaluateJavascript("findBookText(" + JSONObject.quote(query) + ")", value -> {
                        if (isDestroyed() || current != selection || closingBook) return;
                        try {
                            showTextMatches(selection, query, new JSONObject(value));
                        } catch (JSONException ignored) {
                            // The reader can close while the search is running.
                        }
                    });
                }).setNegativeButton("Отмена", null).create());
    }

    private void showTextMatches(Selection selection, String query, JSONObject result) throws JSONException {
        JSONArray matches = result.getJSONArray("matches");
        List<ListRow> rows = new ArrayList<>();
        for (int i = 0; i < matches.length(); i++) {
            rows.add(new ListRow(matches.getJSONObject(i).getString("excerpt"), null));
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(result.optBoolean("more") ? "Первые 200 совпадений" : "Совпадений: " + matches.length())
                .setNegativeButton("Закрыть", null)
                .setNeutralButton("Новый поиск", (window, button) -> showTextSearch(query)).create();
        if (rows.isEmpty()) dialog.setMessage("Ничего не найдено");
        else dialog.setView(scrollingRows(rows, index -> {
            JSONObject match = matches.optJSONObject(index);
            if (current != selection || match == null) return;
            dialog.dismiss();
            if (searchOrigin == null) searchOrigin = result.optJSONObject("origin");
            jumpToTextSearchResult(match);
        }, null, 24, 2));
        showDialog(dialog);
    }

    private void jumpToTextSearchResult(JSONObject point) {
        reader.evaluateJavascript("goTo(" + point.optInt("block") + "," + point.optInt("offset") + ",true)",
                value -> scheduleSave());
    }

    private int tapZones() {
        return savedStyleOption("readingTapZones", 2, PAGE_TAP_EDGES.length);
    }

    private ReadingStyle readingStyle() {
        return new ReadingStyle(
                savedStyleOption("readingMargin", DEFAULT_READING_STYLE.margin(), READING_MARGINS.length),
                savedStyleOption("readingBackground", DEFAULT_READING_STYLE.background(), READING_PALETTES.length),
                savedStyleOption("readingSpacing", DEFAULT_READING_STYLE.spacing(), READING_LINE_HEIGHTS.length),
                pagedReading, Math.max(MIN_TEXT_SIZE,
                        Math.min(MAX_TEXT_SIZE, store.getInt("size", DEFAULT_READING_STYLE.size()))),
                store.getBoolean("readingParagraphIndent", DEFAULT_READING_STYLE.paragraphIndent()));
    }

    private int savedStyleOption(String key, int fallback, int count) {
        int value = store.getInt(key, fallback);
        return value >= 0 && value < count ? value : fallback;
    }

    private Context paletteContext(ReadingStyle style) {
        return new ContextThemeWrapper(this, READING_PALETTES[style.background()]);
    }

    private int paletteColor(ReadingStyle style) {
        android.util.TypedValue value = new android.util.TypedValue();
        paletteContext(style).getTheme().resolveAttribute(android.R.attr.colorBackground, value, true);
        return value.data;
    }

    private String readingCss(ReadingStyle style) {
        String color = String.format(Locale.ROOT, "#%06x", paletteColor(style) & 0xffffff);
        return "--margin:" + READING_MARGINS[style.margin()] + "px;--paper:" + color
                + ";--line-height:" + READING_LINE_HEIGHTS[style.spacing()]
                + (style.paragraphIndent() ? ";--paragraph-gap:0;--paragraph-indent:2em" : "")
                + (style.background() == E_INK_BACKGROUND ? ";--ink:#000;--mark:#000" : "");
    }

    private void applyPalette(ReadingStyle style) {
        int color = paletteColor(style);
        screen.setBackgroundColor(color);
        chrome.setBackgroundColor(color);
        reader.setBackgroundColor(color);
    }

    void showDialog(AlertDialog dialog) {
        dialog.show();
        tintDialog(dialog, readingStyle());
    }

    private void tintDialog(AlertDialog dialog, ReadingStyle style) {
        Window window = dialog.getWindow();
        Drawable background = window.getDecorView().getBackground();
        if (background != null) background.mutate().setTint(paletteColor(style));
    }

    private void showReadingSettings() {
        ReadingStyle style = readingStyle();
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Настройки чтения")
                .setView(scroll).create();

        TextView sizeLabel = new TextView(this);
        sizeLabel.setText("Размер текста · " + style.size());
        sizeLabel.setGravity(Gravity.CENTER_VERTICAL);
        sizeLabel.setTextSize(15);
        LinearLayout sizeControls = new LinearLayout(this);
        sizeControls.addView(sizeLabel, new LinearLayout.LayoutParams(0, dp(48), 1));
        for (int step : new int[]{-1, 1}) {
            Button adjust = button(step < 0 ? "−" : "+", () -> {
                ReadingStyle currentStyle = readingStyle();
                int size = currentStyle.size() + step;
                if (size < MIN_TEXT_SIZE || size > MAX_TEXT_SIZE) return;
                applyReadingStyle(new ReadingStyle(currentStyle.margin(), currentStyle.background(),
                        currentStyle.spacing(), currentStyle.paged(), size, currentStyle.paragraphIndent()), dialog);
                sizeLabel.setText("Размер текста · " + size);
            });
            adjust.setTextSize(20);
            adjust.setContentDescription(step < 0 ? "Уменьшить размер текста" : "Увеличить размер текста");
            sizeControls.addView(adjust, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        form.addView(sizeControls, new LinearLayout.LayoutParams(-1, -2));

        Switch pageMode = new Switch(this);
        pageMode.setText("Постраничный режим");
        pageMode.setChecked(style.paged());
        pageMode.setMinHeight(dp(48));
        pageMode.setOnCheckedChangeListener((view, checked) -> {
            ReadingStyle currentStyle = readingStyle();
            if (currentStyle.paged() != checked) {
                applyReadingStyle(new ReadingStyle(currentStyle.margin(), currentStyle.background(),
                        currentStyle.spacing(), checked, currentStyle.size(), currentStyle.paragraphIndent()), dialog);
            }
        });
        form.addView(pageMode, new LinearLayout.LayoutParams(-1, -2));
        Button tapSettings = button("Зоны нажатия", this::showTapSettings);
        form.addView(tapSettings, new LinearLayout.LayoutParams(-1, dp(48)));
        Switch volumeKeys = new Switch(this);
        volumeKeys.setText("Листать кнопками громкости");
        volumeKeys.setChecked(store.getBoolean("readingVolumeKeys", false));
        volumeKeys.setMinHeight(dp(48));
        volumeKeys.setOnCheckedChangeListener((view, checked) ->
                store.edit().putBoolean("readingVolumeKeys", checked).apply());
        form.addView(volumeKeys, new LinearLayout.LayoutParams(-1, -2));

        SeekBar margins = styleOption(form, "Боковые поля", style.margin(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(value, currentStyle.background(), currentStyle.spacing(),
                    currentStyle.paged(), currentStyle.size(), currentStyle.paragraphIndent()), dialog);
        }, "Узкие", "Обычные", "Широкие");
        SeekBar background = styleOption(form, "Фон приложения", style.background(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(currentStyle.margin(), value, currentStyle.spacing(),
                    currentStyle.paged(), currentStyle.size(), currentStyle.paragraphIndent()), dialog);
        }, "Кремовый", "Белый", "Сепия", "Светло-зелёный", "Чёрно-белый (E Ink)");
        SeekBar spacing = styleOption(form, "Межстрочный интервал", style.spacing(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(currentStyle.margin(), currentStyle.background(),
                    value, currentStyle.paged(), currentStyle.size(), currentStyle.paragraphIndent()), dialog);
        }, "Компактный", "Обычный", "Увеличенный");

        Switch paragraphIndent = new Switch(this);
        paragraphIndent.setText("Красная строка без промежутков между абзацами");
        paragraphIndent.setChecked(style.paragraphIndent());
        paragraphIndent.setMinHeight(dp(48));
        paragraphIndent.setOnCheckedChangeListener((view, checked) -> {
            ReadingStyle currentStyle = readingStyle();
            if (currentStyle.paragraphIndent() != checked) {
                applyReadingStyle(new ReadingStyle(currentStyle.margin(), currentStyle.background(),
                        currentStyle.spacing(), currentStyle.paged(), currentStyle.size(), checked), dialog);
            }
        });
        form.addView(paragraphIndent, new LinearLayout.LayoutParams(-1, -2));

        Button reset = button("Сбросить настройки", () -> {
            resetTapSettings();
            store.edit().remove("readingVolumeKeys").apply();
            volumeKeys.setChecked(false);
            margins.setProgress(DEFAULT_READING_STYLE.margin());
            background.setProgress(DEFAULT_READING_STYLE.background());
            spacing.setProgress(DEFAULT_READING_STYLE.spacing());
            applyReadingStyle(DEFAULT_READING_STYLE, dialog);
            sizeLabel.setText("Размер текста · " + DEFAULT_READING_STYLE.size());
            pageMode.setChecked(DEFAULT_READING_STYLE.paged());
            paragraphIndent.setChecked(DEFAULT_READING_STYLE.paragraphIndent());
        });
        reset.setTextSize(14);
        form.addView(reset, new LinearLayout.LayoutParams(-1, dp(48)));
        showDialog(dialog);
    }

    private void showTapSettings() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), dp(8));
        TextView hint = new TextView(this);
        hint.setText("В постраничном режиме. Нижняя зона занимает пятую часть экрана, включая углы.");
        form.addView(hint);
        styleOption(form, "Ширина боковых зон", tapZones(),
                value -> store.edit().putInt("readingTapZones", value).apply(), "Выкл.", "Узкие", "Широкие");
        TapAction[] actions = TapAction.values();
        String[] labels = new String[actions.length];
        for (TapAction action : actions) labels[action.ordinal()] = action.label;
        for (TapZone zone : TapZone.values()) {
            TextView label = new TextView(this);
            label.setText(zone.label);
            label.setPadding(0, dp(8), 0, 0);
            Spinner choice = new Spinner(this);
            choice.setId(View.generateViewId());
            label.setLabelFor(choice.getId());
            ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            choice.setAdapter(adapter);
            int fallback = zone.defaultAction.ordinal();
            choice.setSelection(savedStyleOption(zone.key, fallback, actions.length));
            choice.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                    if (position != savedStyleOption(zone.key, fallback, actions.length)) {
                        store.edit().putInt(zone.key, position).apply();
                    }
                }

                @Override public void onNothingSelected(AdapterView<?> parent) {}
            });
            form.addView(label);
            form.addView(choice, new LinearLayout.LayoutParams(-1, dp(48)));
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        showDialog(new AlertDialog.Builder(this).setTitle("Зоны нажатия").setView(scroll)
                .setPositiveButton("Готово", null)
                .setNeutralButton("Сбросить", (dialog, button) -> resetTapSettings()).create());
    }

    private void resetTapSettings() {
        SharedPreferences.Editor edit = store.edit().remove("readingTapZones");
        for (TapZone zone : TapZone.values()) edit.remove(zone.key);
        edit.apply();
    }

    private void applyReadingStyle(ReadingStyle style, AlertDialog dialog) {
        ReadingStyle previous = readingStyle();
        boolean changedMode = previous.paged() != style.paged();
        if (previous.size() != style.size() || changedMode || previous.margin() != style.margin()
                || previous.spacing() != style.spacing() || previous.paragraphIndent() != style.paragraphIndent()) {
            hideScrollUndo();
        }
        store.edit().putInt("readingMargin", style.margin())
                .putInt("readingBackground", style.background()).putInt("readingSpacing", style.spacing())
                .putBoolean("readingPaged", style.paged()).putInt("size", style.size())
                .putBoolean("readingParagraphIndent", style.paragraphIndent()).apply();
        pagedReading = style.paged();
        if (changedMode) updateReadingMode();
        if (previous.background() != style.background()) {
            applyPalette(style);
            tintDialog(dialog, style);
        }
        if (ready && current != null) {
            reader.evaluateJavascript("setReadingStyle(" + JSONObject.quote(readingCss(style)) + ","
                    + style.paged() + "," + style.size() + ")",
                    value -> scheduleSave());
        }
    }

    private SeekBar styleOption(LinearLayout form, String label, int selection,
                                IntConsumer changed, String... options) {
        TextView heading = new TextView(this);
        heading.setPadding(0, dp(12), 0, 0);
        form.addView(heading);
        SeekBar slider = new SeekBar(this);
        slider.setId(View.generateViewId());
        heading.setLabelFor(slider.getId());
        slider.setMax(options.length - 1);
        slider.setKeyProgressIncrement(1);
        GradientDrawable tick = new GradientDrawable();
        tick.setShape(GradientDrawable.RECTANGLE);
        tick.setSize(dp(2), dp(9));
        tick.setColor(Color.rgb(109, 91, 67));
        slider.setTickMark(tick);
        slider.setProgress(selection);
        heading.setText(label + " · " + options[selection]);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                heading.setText(label + " · " + options[value]);
                if (fromUser) changed.accept(value);
            }

            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        form.addView(slider, new LinearLayout.LayoutParams(-1, dp(48)));
        return slider;
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) pageGesture = false;
        if (hasFocus && header != null) updateReadingChrome();
    }

    record CatalogDownload(OpdsCatalog.Entry entry, OpdsCatalog.Link link) {}

    private String publicationKey(ReaderHttp.Server server, OpdsCatalog.Entry entry, OpdsCatalog.Link link) {
        String identity = entry.id().isBlank() ? link.href() : entry.id();
        return server.url() + "\n" + identity;
    }

    private String catalogBookKey(ReaderHttp.Server server, OpdsCatalog.Entry entry, OpdsCatalog.Link link) {
        return "opds:" + UUID.nameUUIDFromBytes((publicationKey(server, entry, link) + "\n" + OpdsCatalog.extension(link))
                .getBytes(StandardCharsets.UTF_8));
    }

    boolean catalogBookLoading(ReaderHttp.Server server, OpdsCatalog.Entry entry) {
        if (downloadingPublication == null) return false;
        if (!entry.id().isBlank()) return downloadingPublication.equals(server.url() + "\n" + entry.id());
        return entry.downloads().stream().anyMatch(link -> downloadingPublication.equals(publicationKey(server, entry, link)));
    }

    private List<Selection> downloadedCatalogBooks(ReaderHttp.Server server, OpdsCatalog.Entry entry, OpdsCatalog.Link link) {
        String key = catalogBookKey(server, entry, link);
        return visibleLibraryBooks().stream().filter(book ->
                (book.key().equals(key) || book.key().startsWith(key + ":")) && localCopy(book).isFile()).toList();
    }

    Set<String> downloadedCatalogKeys() {
        Set<String> keys = new HashSet<>();
        for (Selection book : visibleLibraryBooks()) {
            String key = book.libraryKey();
            if (!key.startsWith("opds:") || !localCopy(book).isFile()) continue;
            int archiveEntry = key.indexOf(':', "opds:".length());
            keys.add(archiveEntry < 0 ? key : key.substring(0, archiveEntry));
        }
        return keys;
    }

    boolean catalogBookDownloaded(ReaderHttp.Server server, OpdsCatalog.Entry entry, OpdsCatalog.Link link,
                                  Set<String> downloadedKeys) {
        return downloadedKeys.contains(catalogBookKey(server, entry, link));
    }

    void openDownloadedCatalogBook(ReaderHttp.Server server, OpdsCatalog.Entry entry, OpdsCatalog.Link link) {
        List<Selection> books = downloadedCatalogBooks(server, entry, link);
        if (books.size() == 1) openFromLibrary(books.get(0), null);
        else if (!books.isEmpty()) showDialog(listDialog("Скачанные книги из ZIP",
                books.stream().map(Selection::label).toArray(String[]::new),
                index -> openFromLibrary(books.get(index), null)));
    }

    void downloadCatalogBooks(ReaderHttp.Server server, List<CatalogDownload> queue, Runnable revealCatalog) {
        if (queue.isEmpty() || isDestroyed() || isFinishing()) return;
        if (catalogDownloadRunning) {
            Toast.makeText(this, "Скачивание уже идёт", Toast.LENGTH_SHORT).show();
            return;
        }
        catalogDownloadRunning = true;
        Toast.makeText(this, "Скачивание началось", Toast.LENGTH_SHORT).show();
        if (revealCatalog != null) revealCatalog.run();
        downloadCatalogBook(server, queue, 0, new ArrayList<>(), new ArrayList<>());
    }

    private void downloadCatalogBook(ReaderHttp.Server server, List<CatalogDownload> queue, int index,
                                     List<String> errors, List<Selection> saved) {
        if (isDestroyed() || isFinishing()) return;
        if (index == queue.size()) {
            catalogDownloadRunning = false;
            downloadingPublication = null;
            catalogs.updateDownloadIndicator();
            showDownloadResult(errors, saved);
            return;
        }
        CatalogDownload request = queue.get(index);
        OpdsCatalog.Entry entry = request.entry();
        OpdsCatalog.Link link = request.link();
        String suffix = OpdsCatalog.extension(link);
        String id = catalogBookKey(server, entry, link);
        Runnable next = () -> downloadCatalogBook(server, queue, index + 1, errors, saved);
        List<Selection> existing = downloadedCatalogBooks(server, entry, link);
        if (!".zip".equals(suffix) && !existing.isEmpty()) {
            saved.add(existing.get(0));
            next.run();
            return;
        }
        Consumer<Exception> onFailure = exception -> {
            errors.add(entry.title() + " · " + exception.getLocalizedMessage());
            next.run();
        };
        downloadingPublication = publicationKey(server, entry, link);
        catalogs.updateDownloadIndicator();
        catalogDownloadWorker.execute(() -> {
            File file = new File(getFilesDir(), UUID.randomUUID().toString());
            try {
                ReaderHttp.download(server, ReaderHttp.address(link.href()), file);
                String title = entry.title().isBlank() ? "Книга" : entry.title().replace('/', ' ');
                Selection selection = new Selection(link.href(), file.getName(), title + suffix, null, id);
                if (".zip".equals(suffix)) {
                    List<String> entries = Book.entries(file);
                    if (entries.isEmpty()) throw new IOException("В архиве нет поддерживаемых книг");
                    if (entries.size() > 1) {
                        runOnUiThread(() -> selectEntry(selection, entries, book ->
                                        catalogDownloadWorker.execute(() -> finishCatalogDownload(book, entry, saved, next, onFailure)),
                                next));
                        return;
                    }
                    finishCatalogDownload(selection.withEntry(entries.get(0)), entry, saved, next, onFailure);
                } else {
                    finishCatalogDownload(selection, entry, saved, next, onFailure);
                }
            } catch (IOException | RuntimeException exception) {
                file.delete();
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) onFailure.accept(exception);
                });
            }
        });
    }

    private void finishCatalogDownload(Selection selection, OpdsCatalog.Entry entry, List<Selection> saved,
                                       Runnable next, Consumer<Exception> onFailure) {
        JSONObject metadata;
        try {
            Book book = Book.read(localCopy(selection), selection.name(), selection.entry());
            metadata = new JSONObject(bookDetailsJson(book.details));
            if (metadata.optString("title").isBlank()) metadata.put("title", entry.title());
            if (metadata.optString("author").isBlank()) metadata.put("author", entry.author());
        } catch (IOException | JSONException | RuntimeException exception) {
            localCopy(selection).delete();
            runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) onFailure.accept(exception);
            });
            return;
        }
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing()) {
                localCopy(selection).delete();
                return;
            }
            try {
                Selection copy = saveLibraryCopy(selection, metadata);
                rememberCatalogInfo(copy, entry.details(), entry.calibreId());
                saved.add(copy);
                if (current == null) renderLibrary();
                next.run();
            } catch (IOException | JSONException exception) {
                localCopy(selection).delete();
                onFailure.accept(exception);
            }
        });
    }

    private Selection saveLibraryCopy(Selection selection, JSONObject metadata) throws JSONException, IOException {
        List<Selection> books = libraryBooks();
        Set<String> hidden = hiddenBooks();
        Selection replaced = null;
        for (int i = 0; i < books.size(); i++) {
            Selection book = books.get(i);
            if (!book.key().equals(selection.key())) continue;
            if (localCopy(book).isFile() && !hidden.contains(book.key())) {
                localCopy(selection).delete();
                return book;
            }
            replaced = books.set(i, selection);
            break;
        }
        if (replaced == null) books.add(0, selection);
        JSONArray ordered = new JSONArray();
        for (Selection book : books) ordered.put(book.toJson());
        hidden.remove(selection.key());
        SharedPreferences.Editor edit = store.edit().putString("library", ordered.toString())
                .putStringSet("hiddenBooks", hidden);
        sync.change(edit, "book:" + selection.key(), selection.toJson().toString());
        setSynced(edit, "details:" + selection.key(), metadata.toString());
        if (!edit.commit()) throw new IOException("Не удалось сохранить книгу в библиотеке");
        if (replaced != null) localCopy(replaced).delete();
        return selection;
    }

    private void showDownloadResult(List<String> errors, List<Selection> saved) {
        if (errors.isEmpty() && saved.isEmpty()) return;
        if (current != null) {
            String notice = saved.isEmpty() ? "Не удалось скачать книгу"
                    : errors.isEmpty() ? "Скачивание завершено" : "Часть книг не удалось скачать";
            Toast.makeText(this, notice, Toast.LENGTH_LONG).show();
            return;
        }
        Set<String> opened = store.getStringSet(OPENED_BOOKS, Set.of());
        long inDownloads = saved.stream().filter(book -> !opened.contains(book.key())).count();
        long inHistory = saved.size() - inDownloads;
        if (inDownloads > 0) showUnopenedFromHistory();
        List<String> lines = new ArrayList<>();
        if (inDownloads != 0) lines.add("В «Скачанных»: " + inDownloads);
        if (inHistory != 0) lines.add("Доступно офлайн в «Истории»: " + inHistory);
        if (!errors.isEmpty()) lines.add("Не удалось скачать\n" + String.join("\n", errors));
        AlertDialog.Builder result = new AlertDialog.Builder(this)
                .setTitle(saved.isEmpty() ? "Не удалось скачать" : "Скачивание завершено")
                .setMessage(String.join("\n\n", lines)).setNegativeButton("Закрыть", null);
        if (!saved.isEmpty()) {
            result.setPositiveButton(inDownloads > 0 ? "К скачанным" : "К истории", (dialog, button) -> {
                catalogs.close();
                selectLibraryTab(inDownloads > 0 ? 1 : 0);
            });
        }
        showDialog(result.create());
    }

    private void showUnopenedFromHistory() {
        if (current == null && libraryTab == 0) selectLibraryTab(1);
    }

    private ReaderHttp.Server davServer() {
        try {
            String saved = store.getString(DAV_SETTINGS, "");
            return saved.isEmpty() ? null : CatalogBrowser.server(new JSONObject(saved));
        } catch (JSONException exception) {
            return null;
        }
    }

    private void showSyncSettings() {
        ReaderHttp.Server server = davServer();
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("Синхронизация WebDAV");
        if (server == null) {
            dialog.setMessage("Укажите одну и ту же папку WebDAV на устройствах. В папку будут отправляться книги, "
                            + "закладки и позиции чтения.")
                    .setPositiveButton("Подключить", (d, w) -> editSync(null));
        } else {
            String last = store.getString("dav.status", "");
            dialog.setMessage(server.url() + (last.isEmpty() ? "" : "\n\n" + last))
                    .setPositiveButton("Синхронизировать", (d, w) -> synchronize(true))
                    .setNeutralButton("Изменить", (d, w) -> editSync(server))
                    .setNegativeButton("Отключить", (d, w) -> {
                        store.edit().remove(DAV_SETTINGS).remove("dav.status").remove(LAST_LIBRARY_SYNC)
                                .remove(LibrarySync.CONFIRMED).apply();
                        handler.removeCallbacks(syncLater);
                        handler.removeCallbacks(positionSyncLater);
                        pendingLibrarySync = null;
                        renderLibrary();
                    });
        }
        showDialog(dialog.create());
    }

    private void editSync(ReaderHttp.Server server) {
        catalogs.serverDialog("Папка WebDAV", null, server == null ? new ReaderHttp.Server("", "", "") : server,
                (name, updated) -> {
                    LibrarySync.directory(updated);
                    try {
                        SharedPreferences.Editor edit = store.edit()
                                .putString(DAV_SETTINGS, CatalogBrowser.settings(updated).toString())
                                .remove("dav.status");
                        if (server == null || !LibrarySync.directory(server).equals(LibrarySync.directory(updated))) {
                            edit.remove(LibrarySync.CONFIRMED);
                        }
                        edit.apply();
                        renderLibrary();
                    } catch (JSONException exception) {
                        throw new IOException(exception);
                    }
                    handler.post(() -> synchronize(true));
                });
    }

    private void scheduleLibrarySync() {
        handler.removeCallbacks(syncLater);
        if (!resumed || davServer() == null) return;
        long now = System.currentTimeMillis();
        long last = store.getLong(LAST_LIBRARY_SYNC, 0);
        if (last == 0 || last > now) {
            last = now;
            store.edit().putLong(LAST_LIBRARY_SYNC, last).apply();
        }
        handler.postDelayed(syncLater, Math.max(0, LIBRARY_SYNC_INTERVAL_MS - (now - last)));
    }

    private void schedulePositionSync() {
        handler.removeCallbacks(positionSyncLater);
        if (!resumed || !ready || current == null || davServer() == null) return;
        long elapsed = SystemClock.elapsedRealtime() - lastPositionSync;
        handler.postDelayed(positionSyncLater, Math.max(0, POSITION_SYNC_INTERVAL_MS - elapsed));
    }

    private void syncOpenPosition() {
        Selection selection = current;
        if (!resumed || !ready || selection == null) return;
        lastPositionSync = SystemClock.elapsedRealtime();
        schedulePositionSync();
        capture(false, () -> synchronizePosition(selection));
    }

    private void refreshResumedPosition() {
        Selection selection = current;
        ReaderHttp.Server server = davServer();
        if (!ready || selection == null || server == null || bookmarkPreview || pageJump != null) return;
        int generation = resumeGeneration;
        String key = "position:" + selection.key();
        String viewport = lastViewportPosition;
        if (viewport == null) return;
        worker.execute(() -> {
            JSONObject remote = readRemotePosition(server, key);
            if (remote == null) return;
            runOnUiThread(() -> {
                if (!resumed || generation != resumeGeneration || selection != current
                        || !ready || closingBook || bookmarkPreview || pageJump != null
                        || isFinishing() || isDestroyed() || !server.equals(davServer())
                        || !viewport.equals(lastViewportPosition)) return;
                try {
                    applyRemotePosition(key, remote);
                    String saved = store.getString(key, null);
                    if (saved == null || saved.equals(displayedSavedPosition)) return;
                    JSONObject target = new JSONObject(saved);
                    reader.evaluateJavascript("restoreSyncedPosition(" + viewport + "," + target + ")", result -> {
                        if ("null".equals(result) || selection != current || isDestroyed()) return;
                        try {
                            JSONObject actual = new JSONObject(result);
                            lastViewportPosition = viewportPosition(actual);
                            displayedSavedPosition = saved;
                            hideScrollUndo();
                            updatePageCounter(actual.optInt("page"), actual.optInt("pages"));
                            bookThumb.update();
                        } catch (JSONException ignored) {
                            // The reader can be reloaded before the script runs.
                        }
                    });
                } catch (JSONException ignored) {
                    // Keep the locally saved position if the remote entry is invalid.
                }
            });
        });
    }

    private void applyRemotePosition(String key, JSONObject remote) throws JSONException {
        if (remote == null || remote.isNull("value")) return;
        JSONObject position = new JSONObject(remote.getString("value"));
        if (position.getInt("block") < 0 || position.getInt("offset") < 0) return;
        JSONObject local = sync.item(key);
        if (local != null && LibrarySync.newer(local, remote)) return;
        SharedPreferences.Editor edit = store.edit();
        boolean newer = LibrarySync.newer(remote, local);
        if (newer) {
            writeValue(edit, key, position.toString());
            sync.acceptItem(edit, key, remote);
            sync.advanceClock(edit, new JSONObject().put(key, remote));
        }
        boolean confirmationChanged = sync.confirmPosition(edit, key, remote);
        if (newer || confirmationChanged) edit.apply();
    }

    private void synchronizePosition(Selection selection) {
        ReaderHttp.Server server = davServer();
        if (server == null || isDestroyed() || isFinishing()) return;
        String key = "position:" + selection.key();
        JSONObject local;
        try {
            local = sync.item(key);
        } catch (JSONException exception) {
            return;
        }
        if (local == null || sync.positionConfirmed(key, local)) return;
        worker.execute(() -> {
            try {
                JSONObject remote = LibrarySync.exchangePosition(server, getFilesDir(), key, local);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing() || !server.equals(davServer())) return;
                    try {
                        applyRemotePosition(key, remote);
                        if (current == null && open.isEnabled()) renderLibrary();
                    } catch (JSONException ignored) {
                        // Keep the locally saved position if the remote entry is invalid.
                    }
                });
            } catch (IOException | JSONException | RuntimeException ignored) {
                // The next automatic exchange can retry the locally saved position.
            }
        });
    }

    private void setSynced(SharedPreferences.Editor edit, String key, String value) {
        if (java.util.Objects.equals(store.getString(key, null), value)) {
            sync.seed(edit, key, value);
            return;
        }
        writeValue(edit, key, value);
        sync.change(edit, key, value);
    }

    private void writeValue(SharedPreferences.Editor edit, String key, String value) {
        if (value == null) edit.remove(key);
        else edit.putString(key, value);
    }

    private void seedLibrarySync() throws JSONException {
        SharedPreferences.Editor edit = store.edit();
        Set<String> hidden = hiddenBooks();
        for (Selection selection : libraryBooks()) {
            if (hidden.contains(selection.key())) continue;
            String key = selection.key();
            sync.seed(edit, "book:" + key, selection.toJson().toString());
            for (String prefix : List.of("position:", "marks:", "details:")) {
                sync.seed(edit, prefix + key, store.getString(prefix + key, null));
            }
        }
        edit.apply();
    }

    private void synchronize(boolean manual) {
        ReaderHttp.Server server = davServer();
        if (server == null || isDestroyed() || isFinishing()) return;
        if (syncing) {
            if (manual) Toast.makeText(this, "Синхронизация уже выполняется", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!open.isEnabled() || manual && current != null) {
            handler.removeCallbacks(syncLater);
            if (resumed) handler.postDelayed(syncLater, 5000);
            return;
        }
        store.edit().putLong(LAST_LIBRARY_SYNC, System.currentTimeMillis()).apply();
        JSONObject snapshot;
        try {
            seedLibrarySync();
            snapshot = sync.snapshot();
        } catch (JSONException exception) {
            syncStatus(manual, exception);
            scheduleLibrarySync();
            return;
        }
        syncing = true;
        AlertDialog progress = manual ? new AlertDialog.Builder(this).setTitle("Синхронизация")
                .setMessage("Обмен данными с WebDAV…").setCancelable(false).create() : null;
        if (progress != null) showDialog(progress);
        worker.execute(() -> {
            JSONObject result = null;
            Exception failure = null;
            try {
                result = LibrarySync.exchange(server, getFilesDir(), snapshot);
            } catch (IOException | JSONException | RuntimeException exception) {
                failure = exception;
            }
            JSONObject remote = result;
            Exception error = failure;
            runOnUiThread(() -> {
                syncing = false;
                if (progress != null) progress.dismiss();
                if (isDestroyed() || isFinishing()) return;
                if (server.equals(davServer())) {
                    try {
                        if (error == null) {
                            if (current == null && open.isEnabled()) {
                                pendingLibrarySync = null;
                                if (applySync(remote)) renderLibrary();
                            } else {
                                pendingLibrarySync = new PendingLibrarySync(server, remote);
                            }
                        }
                        syncStatus(manual, error);
                    } catch (JSONException | RuntimeException exception) {
                        syncStatus(manual, exception);
                    }
                }
                scheduleLibrarySync();
            });
        });
    }

    private void applyPendingLibrarySync() {
        PendingLibrarySync pending = pendingLibrarySync;
        pendingLibrarySync = null;
        if (pending == null || !pending.server().equals(davServer())) return;
        try {
            applySync(pending.items());
        } catch (JSONException | RuntimeException exception) {
            syncStatus(false, exception);
        }
    }

    private boolean applySync(JSONObject remote) throws JSONException {
        JSONObject local = sync.snapshot();
        Map<String, Selection> books = new LinkedHashMap<>();
        for (Selection selection : libraryBooks()) books.put(selection.key(), selection);
        SharedPreferences.Editor edit = store.edit();
        boolean changed = false;
        JSONObject last = new JSONObject(store.getString("last", "{}"));
        String lastKey = last.has("file") ? Selection.fromJson(last).key() : "";
        List<Selection> obsolete = new ArrayList<>();
        for (Iterator<String> keys = remote.keys(); keys.hasNext();) {
            String key = keys.next();
            JSONObject item = remote.getJSONObject(key);
            if (!LibrarySync.newer(item, local.optJSONObject(key))) continue;
            String value = item.isNull("value") ? null : item.getString("value");
            if (key.startsWith("book:")) {
                String bookKey = key.substring("book:".length());
                Selection old = books.get(bookKey);
                if (value == null) {
                    books.remove(bookKey);
                    if (old != null) obsolete.add(old);
                    if (bookKey.equals(lastKey)) edit.remove("last").putBoolean("reading", false);
                } else {
                    Selection selection = Selection.fromJson(new JSONObject(value));
                    if (!selection.key().equals(bookKey) || !LibrarySync.bookFile(selection.file())) {
                        throw new JSONException("Некорректная запись книги");
                    }
                    books.put(bookKey, selection);
                    if (old != null && !old.file().equals(selection.file())) obsolete.add(old);
                    if (bookKey.equals(lastKey)) edit.putString("last", value);
                }
            } else if (key.startsWith("position:") || key.startsWith("marks:") || key.startsWith("details:")) {
                writeValue(edit, key, value);
            } else continue;
            changed = true;
            sync.accept(edit, remote, key);
        }
        sync.advanceClock(edit, remote);
        boolean confirmationChanged = sync.confirmBooks(edit, remote);
        if (!changed) {
            edit.apply();
            return confirmationChanged;
        }
        JSONArray library = new JSONArray();
        Set<String> retainedFiles = new HashSet<>();
        for (Selection selection : books.values()) {
            library.put(selection.toJson());
            retainedFiles.add(selection.file());
        }
        if (!edit.putString("library", library.toString()).commit()) {
            throw new IllegalStateException("Не удалось сохранить библиотеку");
        }
        for (Selection selection : obsolete) {
            if (!retainedFiles.contains(selection.file())) localCopy(selection).delete();
        }
        return true;
    }

    private void syncStatus(boolean manual, Exception error) {
        String status = error == null ? "Последний обмен: " + java.text.DateFormat.getDateTimeInstance()
                .format(new java.util.Date()) : "Ошибка: " + error.getLocalizedMessage();
        store.edit().putString("dav.status", status).apply();
        if (manual) showDialog(new AlertDialog.Builder(this)
                .setTitle(error == null ? "Синхронизация завершена" : "Не удалось синхронизировать")
                .setMessage(status).setPositiveButton("ОК", null).create());
    }

    private void showSettingsBackup() {
        showDialog(new AlertDialog.Builder(this).setTitle("Копия настроек")
                .setMessage("В файл сохраняются адреса, логины и пароли каталогов и WebDAV, "
                        + "сохранённые разделы и настройки чтения. Для восстановления нужен пароль копии.")
                .setPositiveButton("Экспорт", (dialog, button) -> pickBackup(true))
                .setNeutralButton("Импорт", (dialog, button) -> pickBackup(false))
                .setNegativeButton("Закрыть", null).create());
    }

    private void pickBackup(boolean export) {
        Intent intent = new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(export ? "application/octet-stream" : "*/*");
        if (export) intent.putExtra(Intent.EXTRA_TITLE, "Chitalka.settings");
        startActivityForResult(intent, export ? EXPORT_SETTINGS : IMPORT_SETTINGS);
    }

    private void backupPassword(Uri uri, boolean export) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), 0, dp(24), 0);
        EditText password = passwordField("Пароль копии");
        form.addView(password);
        EditText repeated = export ? passwordField("Повторите пароль") : null;
        if (repeated != null) form.addView(repeated);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(export ? "Пароль для новой копии" : "Восстановить настройки")
                .setView(form).setPositiveButton(export ? "Сохранить" : "Восстановить", null)
                .setNegativeButton("Отмена", null).create();
        showDialog(dialog);
        Button submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setOnClickListener(view -> {
            if (password.length() == 0) {
                password.setError("Введите пароль");
                return;
            }
            if (repeated != null && !TextUtils.equals(password.getText(), repeated.getText())) {
                repeated.setError("Пароли не совпадают");
                return;
            }
            char[] chars = new char[password.length()];
            TextUtils.getChars(password.getText(), 0, chars.length, chars, 0);
            submit.setEnabled(false);
            worker.execute(() -> processBackup(uri, export, chars, dialog, password, submit));
        });
    }

    private EditText passwordField(String hint) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return field;
    }

    private void processBackup(Uri uri, boolean export, char[] password, AlertDialog dialog,
                               EditText field, Button submit) {
        try {
            JSONObject restored = null;
            if (export) {
                byte[] data = SettingsBackup.encode(store, password);
                try (OutputStream output = getContentResolver().openOutputStream(uri, "wt")) {
                    if (output == null) throw new IOException("Не удалось открыть файл для записи");
                    output.write(data);
                }
            } else {
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    restored = SettingsBackup.decode(input, password);
                }
            }
            JSONObject settings = restored;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) return;
                try {
                    if (settings != null) applySettingsBackup(settings);
                    dialog.dismiss();
                    Toast.makeText(this, export ? "Копия настроек сохранена" : "Настройки восстановлены",
                            Toast.LENGTH_SHORT).show();
                } catch (IOException | JSONException exception) {
                    field.setError(exception.getLocalizedMessage());
                    submit.setEnabled(true);
                }
            });
        } catch (IOException | GeneralSecurityException | JSONException | RuntimeException exception) {
            String error = exception instanceof GeneralSecurityException ? "Неверный пароль или файл повреждён"
                    : exception.getLocalizedMessage();
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing() || !dialog.isShowing()) return;
                field.setError(error);
                submit.setEnabled(true);
            });
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private void applySettingsBackup(JSONObject settings) throws JSONException, IOException {
        SettingsBackup.restore(store, settings);
        pagedReading = store.getBoolean("readingPaged", DEFAULT_READING_STYLE.paged());
        pendingLibrarySync = null;
        applyPalette(readingStyle());
        catalogs.close();
        renderLibrary();
        scheduleLibrarySync();
        if (davServer() != null) synchronize(false);
    }

    private void pickBook() {
        pickBook(null);
    }

    private void pickBook(Relink relink) {
        pendingRelink = relink;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        intent.setType("*/*");
        startActivityForResult(intent, OPEN_BOOK);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == EXPORT_SETTINGS || requestCode == IMPORT_SETTINGS) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                backupPassword(data.getData(), requestCode == EXPORT_SETTINGS);
            }
            return;
        }
        if (requestCode != OPEN_BOOK) return;
        Relink relink = pendingRelink;
        pendingRelink = null;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if ((data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // A provider can grant access for this import only.
            }
        }
        importBook(uri, relink);
    }

    private void copySource(Uri uri, File file) throws IOException {
        if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) {
            ReaderHttp.download(catalogs.downloadServer(uri.toString()), URI.create(uri.toString()), file);
            return;
        }
        try (InputStream input = getContentResolver().openInputStream(uri);
             OutputStream output = new FileOutputStream(file)) {
            if (input == null) throw new IOException("Файл недоступен");
            Book.copy(input, output, MAX_IMPORT_BYTES);
        }
    }

    private void importBook(Uri uri, Relink relink) {
        open.setEnabled(false);
        requestedMark = relink == null ? null : relink.bookmark();
        worker.execute(() -> {
            File file = new File(getFilesDir(), UUID.randomUUID().toString());
            try {
                String name = fileName(uri);
                boolean zip = name.toLowerCase(Locale.ROOT).endsWith(".zip");
                if (!zip && !Book.supported(name)) throw new IOException("Откройте EPUB, FB2, HTML, TXT или ZIP");
                copySource(uri, file);
                String key = relink == null ? "" : relink.selection().key();
                Selection selection = new Selection(uri.toString(), file.getName(), name, null, key);
                if (zip) {
                    List<String> entries = Book.entries(file);
                    if (entries.isEmpty()) throw new IOException("В архиве нет поддерживаемых книг");
                    String oldEntry = relink == null ? null : relink.selection().entry();
                    if (oldEntry != null && entries.contains(oldEntry)) {
                        runOnUiThread(() -> load(selection.withEntry(oldEntry), true));
                    } else {
                        runOnUiThread(() -> selectEntry(selection, entries, book -> finishImport(book, relink),
                                () -> {
                                    requestedMark = null;
                                    open.setEnabled(true);
                                }));
                    }
                } else {
                    runOnUiThread(() -> finishImport(selection, relink));
                }
            } catch (IOException | RuntimeException exception) {
                file.delete();
                runOnUiThread(() -> {
                    if (relink == null) failed(exception);
                    else unavailable(relink.selection(), relink.bookmark());
                });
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

    private void selectEntry(Selection selection, List<String> entries, Consumer<Selection> selected,
                             Runnable cancelled) {
        if (isDestroyed() || isFinishing()) {
            localCopy(selection).delete();
            return;
        }
        if (entries.size() == 1) {
            selected.accept(selection.withEntry(entries.get(0)));
            return;
        }
        AlertDialog dialog = listDialog("Книги в ZIP", entries.toArray(new String[0]), index ->
                selected.accept(selection.withEntry(entries.get(index))));
        dialog.setOnCancelListener(window -> {
            localCopy(selection).delete();
            cancelled.run();
        });
        showDialog(dialog);
    }

    private void finishImport(Selection selection, Relink relink) {
        if (relink != null) {
            load(selection, true);
            return;
        }
        if (isDestroyed() || isFinishing()) {
            localCopy(selection).delete();
            return;
        }
        worker.execute(() -> {
            try {
                Book book = Book.read(localCopy(selection), selection.name(), selection.entry());
                JSONObject metadata = new JSONObject(bookDetailsJson(book.details));
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) {
                        localCopy(selection).delete();
                        return;
                    }
                    try {
                        Selection saved = saveLibraryCopy(selection, metadata);
                        open.setEnabled(true);
                        renderLibrary();
                        boolean opened = store.getStringSet(OPENED_BOOKS, Set.of()).contains(saved.key());
                        if (!opened) showUnopenedFromHistory();
                        Toast.makeText(this, opened ? "Книга в «Истории»" : "Книга добавлена в «Скачанные»",
                                Toast.LENGTH_SHORT).show();
                    } catch (IOException | JSONException exception) {
                        localCopy(selection).delete();
                        failed(exception);
                    }
                });
            } catch (IOException | JSONException | RuntimeException exception) {
                localCopy(selection).delete();
                runOnUiThread(() -> failed(exception));
            }
        });
    }

    private void cancelImport(Selection selection) {
        requestedMark = null;
        localCopy(selection).delete();
        open.setEnabled(true);
    }

    private void load(Selection selection, boolean imported) {
        if (isDestroyed() || isFinishing()) {
            if (imported) cancelImport(selection);
            return;
        }
        open.setEnabled(false);
        JSONObject bookmark = requestedMark;
        ReaderHttp.Server server = bookmark == null ? davServer() : null;
        String positionKey = "position:" + selection.key();
        worker.execute(() -> {
            File file = localCopy(selection);
            try {
                Book parsed;
                if (imported) {
                    parsed = Book.read(file, selection.name(), selection.entry());
                } else {
                    parsed = readOrRestore(selection);
                }
                JSONObject remotePosition = readRemotePosition(server, positionKey);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) {
                        if (imported) file.delete();
                        return;
                    }
                    capture(false, () -> {
                        if (remotePosition != null && server.equals(davServer())) {
                            try {
                                applyRemotePosition(positionKey, remotePosition);
                            } catch (JSONException ignored) {
                                // Keep the locally saved position if the remote entry is invalid.
                            }
                        }
                        showBook(selection, parsed, imported);
                    });
                });
            } catch (IOException | RuntimeException exception) {
                if (imported) file.delete();
                runOnUiThread(() -> {
                    if (imported && (selection.libraryKey().isEmpty() || selection.libraryKey().startsWith("opds:"))) {
                        failed(exception);
                    } else unavailable(selection, bookmark);
                });
            }
        });
    }

    private JSONObject readRemotePosition(ReaderHttp.Server server, String key) {
        if (server == null) return null;
        try {
            return LibrarySync.readPosition(server, key);
        } catch (IOException | JSONException | RuntimeException exception) {
            return null;
        }
    }

    private Book readOrRestore(Selection selection) throws IOException {
        File file = localCopy(selection);
        try {
            return Book.read(file, selection.name(), selection.entry());
        } catch (IOException unreadableCopy) {
            File replacement = File.createTempFile("restore-", ".book", getFilesDir());
            try {
                ReaderHttp.Server dav = davServer();
                boolean downloaded = false;
                if (dav != null) {
                    try {
                        LibrarySync.restore(dav, selection.file(), replacement);
                        downloaded = true;
                    } catch (IOException exception) {
                        unreadableCopy.addSuppressed(exception);
                    }
                }
                if (!downloaded) copySource(Uri.parse(selection.source()), replacement);
                Book parsed = Book.read(replacement, selection.name(), selection.entry());
                Files.move(replacement.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return parsed;
            } catch (IOException | SecurityException inaccessibleSource) {
                unreadableCopy.addSuppressed(inaccessibleSource);
                throw unreadableCopy;
            } finally {
                replacement.delete();
            }
        }
    }

    private void unavailable(Selection selection, JSONObject bookmark) {
        if (isDestroyed() || isFinishing()) return;
        requestedMark = null;
        open.setEnabled(true);
        if (current == null) store.edit().putBoolean("reading", false).apply();
        showDialog(new AlertDialog.Builder(this).setTitle("Книга недоступна")
                .setMessage(bookRow(selection).title()
                        + "\nПовторите загрузку или выберите файл, чтобы сохранить позицию и закладки.")
                .setNeutralButton("Повторить", (dialog, index) -> openFromLibrary(selection, bookmark))
                .setPositiveButton("Выбрать файл", (dialog, index) -> pickBook(new Relink(selection, bookmark)))
                .setNegativeButton("Отмена", null).create());
    }

    private void failed(Exception exception) {
        if (isDestroyed() || isFinishing()) return;
        requestedMark = null;
        open.setEnabled(true);
        error(exception.getLocalizedMessage());
    }

    private void error(String message) {
        showDialog(new AlertDialog.Builder(this).setTitle("Не удалось открыть книгу")
                .setMessage(message).setPositiveButton("ОК", null).create());
    }

    private void showBook(Selection selection, Book parsed, boolean imported) {
        hideScrollUndo();
        current = selection;
        readingChromeHidden = true;
        lastViewportPosition = null;
        searchOrigin = null;
        lastPositionSync = SystemClock.elapsedRealtime();
        copyLossShown = false;
        book = parsed;
        ready = false;
        handler.removeCallbacks(saveLater);
        setControls();
        bookmarkPreview = requestedMark != null;
        displayedSavedPosition = store.getString("position:" + selection.key(), null);
        JSONObject saved = bookmarkPreview ? requestedMark : position(selection);
        requestedMark = null;
        ReadingStyle style = readingStyle();
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="ru" class="opening"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'">
                <style>
                html { color-scheme: light; overflow-anchor: none; }
                body { margin: 0; background: var(--paper); color: var(--ink, #262420); font-family: sans-serif; line-height: var(--line-height); }
                main { max-width: 39em; margin: auto; padding: 8px calc(var(--margin) + 6px) 18px var(--margin); box-sizing: border-box; }
                p, h2 { margin: 0 0 .76em; overflow-wrap: anywhere; }
                p { margin-bottom: var(--paragraph-gap, .76em); text-indent: var(--paragraph-indent, 0); }
                h2 { font-size: 1.25em; font-weight: 650; }
                .bookmark-mark { position: absolute; left: 0; width: 2px; background: var(--mark, #c04a47); pointer-events: none; }
                .paged { overflow: hidden; overscroll-behavior: none; touch-action: none; }
                .reading-content { position: relative; }
                .opening .reading-content { visibility: hidden; }
                .paged .reading-window { position: absolute; inset: 8px 0 auto; overflow: clip; }
                .paged main { padding-bottom: 36px; }
                </style></head>
                """);
        html.append("<body style=\"font-size:").append(style.size()).append("px;").append(readingCss(style))
                .append("\" data-paged=\"").append(style.paged())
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
            String selectionJson = selection.toJson().toString();
            SharedPreferences.Editor edit = store.edit().putString("last", selectionJson)
                    .putString("library", ordered.toString()).putBoolean("reading", true);
            if (replaced == null || !replaced.equals(selection)) sync.change(edit, "book:" + selection.key(), selectionJson);
            String details = bookDetailsJson(parsed.details);
            JSONObject metadata = new JSONObject(details);
            JSONObject cached = new JSONObject(store.getString("details:" + selection.key(), "{}"));
            for (String field : List.of("title", "author")) {
                if (metadata.optString(field).isBlank()) metadata.put(field, cached.optString(field));
            }
            setSynced(edit, "details:" + selection.key(), metadata.toString());
            if (imported) {
                Set<String> hidden = hiddenBooks();
                hidden.remove(selection.key());
                edit.putStringSet("hiddenBooks", hidden);
            }
            Set<String> opened = new HashSet<>(store.getStringSet(OPENED_BOOKS, Set.of()));
            opened.add(selection.key());
            edit.putStringSet(OPENED_BOOKS, opened);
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
        if (pageJump == null && !handler.hasCallbacks(saveLater)) handler.postDelayed(saveLater, 120);
    }

    private void saveReadingPosition() {
        bookThumb.update();
        capture(false, null);
    }

    private void capture(boolean bookmark, Runnable whenDone) {
        if (!ready || current == null || pageJump != null) {
            if (whenDone != null) whenDone.run();
            return;
        }
        Selection selection = current;
        boolean pageBookmark = bookmark && pagedReading;
        reader.evaluateJavascript("snapshot(" + bookmark + ")", result -> {
            if (isDestroyed() || selection != current || pageJump != null) return;
            try {
                JSONObject position = new JSONObject(result);
                updatePageCounter(position.optInt("page"), position.optInt("pages"));
                position.remove("page");
                position.remove("pages");
                SharedPreferences.Editor edit = store.edit();
                if (bookmark) {
                    JSONArray saved = marks(selection);
                    boolean removed = false;
                    int block = position.getInt("block");
                    int offset = position.getInt("offset");
                    for (int i = saved.length() - 1; i >= 0; i--) {
                        JSONObject mark = saved.optJSONObject(i);
                        if (mark != null && mark.optInt("block", -1) == block
                                && (!pageBookmark || mark.optInt("offset", -1) == offset)) {
                            saved.remove(i);
                            removed = true;
                        }
                    }
                    if (!removed) saved.put(position.put("time", System.currentTimeMillis()));
                    setSynced(edit, "marks:" + selection.key(), saved.toString());
                    reader.evaluateJavascript("setBookmarkMarkers(" + markerPositions(saved) + ")", null);
                    Toast.makeText(this, removed ? "Закладка удалена" : "Закладка добавлена",
                            Toast.LENGTH_SHORT).show();
                } else {
                    savePosition(selection, position, edit);
                }
                edit.apply();
            } catch (JSONException ignored) {
                // A page may be replaced before its script is ready.
            }
            if (whenDone != null) whenDone.run();
        });
    }

    private SharedPreferences.Editor savePosition(Selection selection, JSONObject position,
                                                   SharedPreferences.Editor edit) throws JSONException {
        if (!bookmarkPreview) {
            String saved = viewportPosition(position);
            // The displayed location may lag behind the last position received from another device.
            if (lastViewportPosition != null && !lastViewportPosition.equals(saved)) {
                setSynced(edit, "position:" + selection.key(), saved);
                displayedSavedPosition = saved;
            }
            lastViewportPosition = saved;
        }
        return edit;
    }

    private String viewportPosition(JSONObject position) throws JSONException {
        return new JSONObject().put("block", position.getInt("block"))
                .put("offset", position.getInt("offset")).toString();
    }

    private JSONArray markerPositions(Selection selection) {
        return markerPositions(marks(selection));
    }

    private JSONArray markerPositions(JSONArray saved) {
        JSONArray points = new JSONArray();
        for (int i = 0; i < saved.length(); i++) {
            JSONObject mark = saved.optJSONObject(i);
            if (mark != null) points.put(new JSONArray().put(mark.optInt("block")).put(mark.optInt("offset")));
        }
        return points;
    }

    private record CatalogInfo(BookDetails details, int calibreId, boolean complete) {}

    private CatalogInfo catalogInfo(Selection selection) {
        BookDetails details = new BookDetails();
        try {
            JSONObject saved = new JSONObject(store.getString("catalog.info:" + selection.key(), "{}"));
            details.title = saved.optString("title");
            JSONObject fields = saved.optJSONObject("fields");
            if (fields != null) {
                for (Iterator<String> labels = fields.keys(); labels.hasNext();) {
                    String label = labels.next();
                    JSONArray values = fields.getJSONArray(label);
                    for (int i = 0; i < values.length(); i++) details.add(label, values.getString(i));
                }
            }
            return new CatalogInfo(details, saved.optInt("calibreId"), saved.optBoolean("complete"));
        } catch (JSONException exception) {
            return new CatalogInfo(details, 0, false);
        }
    }

    private void rememberCatalogInfo(Selection selection, BookDetails details, int calibreId) {
        saveCatalogInfo(selection, details, calibreId, false);
    }

    private void saveCatalogInfo(Selection selection, BookDetails details, int calibreId, boolean complete) {
        CatalogInfo previous = catalogInfo(selection);
        BookDetails combined = new BookDetails();
        combined.include(details);
        combined.include(previous.details());
        try {
            JSONObject fields = new JSONObject();
            for (var entry : combined.fields.entrySet()) fields.put(entry.getKey(), new JSONArray(entry.getValue()));
            JSONObject saved = new JSONObject().put("title", combined.title).put("fields", fields)
                    .put("calibreId", calibreId > 0 ? calibreId : previous.calibreId())
                    .put("complete", complete || previous.complete());
            store.edit().putString("catalog.info:" + selection.key(), saved.toString()).apply();
        } catch (JSONException ignored) {
            // The book file and its embedded metadata are still available.
        }
    }

    void rememberDownloadedCatalogInfo(ReaderHttp.Server server, OpdsCatalog.Entry entry, BookDetails details) {
        for (OpdsCatalog.Link link : entry.downloads()) {
            for (Selection selection : downloadedCatalogBooks(server, entry, link)) {
                rememberCatalogInfo(selection, details, entry.calibreId());
            }
        }
    }

    private void showBookInfo() {
        Selection selection = current;
        BookDetails embedded = book.details;
        String bookTitle = currentBookTitle();
        CatalogInfo cached = catalogInfo(selection);
        ScrollView scroll = new ScrollView(this);
        renderBookInfo(scroll, selection, bookTitle, embedded, cached.details());
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("О книге").setView(scroll)
                .setPositiveButton("Закрыть", null).create();
        showDialog(dialog);
        if (!selection.libraryKey().startsWith("opds:") || cached.complete()) return;
        worker.execute(() -> {
            try {
                BookDetails remote = catalogs.downloadedMetadata(selection.source(), cached.calibreId());
                if (remote == null) return;
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    saveCatalogInfo(selection, remote, cached.calibreId(), true);
                    if (current == selection && dialog.isShowing()) {
                        renderBookInfo(scroll, selection, bookTitle, embedded, catalogInfo(selection).details());
                    }
                });
            } catch (IOException | JSONException | RuntimeException ignored) {
                // Use the copy's metadata when the catalog is unavailable.
            }
        });
    }

    private void renderBookInfo(ScrollView scroll, Selection selection, String title,
                                BookDetails embedded, BookDetails catalog) {
        BookDetails combined = new BookDetails();
        combined.include(embedded);
        combined.include(catalog);
        LinearLayout rows = bookInfoContent(title, combined);
        addInfoRow(rows, "Файл", selection.name());
        if (selection.entry() != null) addInfoRow(rows, "Файл в архиве", selection.entry());
        int offset = scroll.getScrollY();
        scroll.removeAllViews();
        scroll.addView(rows);
        if (offset > 0) scroll.post(() -> scroll.scrollTo(0, offset));
    }

    LinearLayout bookInfoContent(String title, BookDetails details) {
        LinearLayout rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(24), dp(12), dp(24), dp(16));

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
        if (!title.isBlank()) addInfoRow(rows, "Название", title);
        details.fields.forEach((label, values) -> addInfoRow(rows, label, String.join("\n", values)));
        return rows;
    }

    BookDetails downloadedCatalogDetails(ReaderHttp.Server server, OpdsCatalog.Entry entry) {
        for (OpdsCatalog.Link link : entry.downloads()) {
            for (Selection book : downloadedCatalogBooks(server, entry, link)) {
                try {
                    BookDetails details = Book.read(localCopy(book), book.name(), book.entry()).details;
                    details.add("Файл", book.name());
                    if (book.entry() != null) details.add("Файл в архиве", book.entry());
                    return details;
                } catch (IOException | RuntimeException ignored) {
                    // Another downloaded format may still be readable.
                }
            }
        }
        return new BookDetails();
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
        hideScrollUndo();
        reader.evaluateJavascript("goTo(" + block + "," + offset + ",true)", value -> scheduleSave());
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
        showDialog(dialog);
    }

    private void showList(String heading, String emptyMessage, String[] labels, Consumer<Integer> select) {
        if (labels.length == 0) {
            showDialog(new AlertDialog.Builder(this).setTitle(heading).setMessage(emptyMessage)
                    .setPositiveButton("ОК", null).create());
        } else {
            showDialog(listDialog(heading, labels, select));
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

    FrameLayout scrollingRows(List<ListRow> entries, Consumer<Integer> select,
                                      Consumer<Integer> longPress, int padding, int subtitleLines) {
        return scrollingRowsWithMenu(entries, select,
                longPress == null ? null : (row, index) -> longPress.accept(index), padding, subtitleLines);
    }

    FrameLayout scrollingRowsWithMenu(List<ListRow> entries, Consumer<Integer> select,
                                      BiConsumer<View, Integer> longPress, int padding, int subtitleLines) {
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
            LinearLayout text = row;
            if (entry.icon() != null) {
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.TOP);
                View icon;
                if (entry.icon() == ReaderIcon.Kind.LOADING_OFFLINE) {
                    ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
                    progress.setIndeterminateTintList(ColorStateList.valueOf(0xff413526));
                    icon = progress;
                } else {
                    ImageView image = new ImageView(this);
                    if (entry.icon() != ReaderIcon.Kind.OFFLINE_SLOT) image.setImageDrawable(new ReaderIcon(entry.icon()));
                    icon = image;
                }
                icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams iconLayout = new LinearLayout.LayoutParams(dp(18), dp(18));
                iconLayout.topMargin = dp(6);
                iconLayout.setMarginEnd(dp(6));
                row.addView(icon, iconLayout);
                text = new LinearLayout(this);
                text.setOrientation(LinearLayout.VERTICAL);
                row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
                String source = switch (entry.icon()) {
                    case NETWORK -> "Из сетевой библиотеки";
                    case SAVED_OFFLINE -> "Скачано на это устройство";
                    case LOADING_OFFLINE -> "Скачивается";
                    case OFFLINE_SLOT -> "";
                    default -> "Из файла";
                };
                if (!source.isEmpty()) primary.setContentDescription(entry.title() + ". " + source);
            }
            if (entry.subtitle() != null) {
                primary.setMaxLines(3);
                primary.setEllipsize(TextUtils.TruncateAt.END);
            }
            text.addView(primary, new LinearLayout.LayoutParams(-1, -2));
            if (entry.subtitle() != null) {
                TextView subtitle = new TextView(this);
                subtitle.setText(entry.subtitle());
                subtitle.setTextSize(12);
                subtitle.setTextColor(Color.rgb(117, 110, 97));
                subtitle.setPadding(0, dp(3), 0, 0);
                subtitle.setMaxLines(subtitleLines);
                subtitle.setEllipsize(TextUtils.TruncateAt.END);
                text.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));
            }
            if (select != null) {
                row.setBackgroundResource(selectable.resourceId);
                row.setFocusable(true);
                row.setOnClickListener(view -> select.accept(index));
            }
            if (longPress != null) row.setOnLongClickListener(view -> {
                longPress.accept(view, index);
                return true;
            });
            rows.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        return panel;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        checkCurrentCopy();
        refreshResumedPosition();
        scheduleLibrarySync();
        schedulePositionSync();
    }

    @Override protected void onPause() {
        resumed = false;
        resumeGeneration++;
        handler.removeCallbacks(syncLater);
        handler.removeCallbacks(positionSyncLater);
        handler.removeCallbacks(saveLater);
        Selection selection = current;
        if (selection != null && ready) {
            capture(false, () -> synchronizePosition(selection));
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (copyObserver != null) copyObserver.stopWatching();
        if (pageJump != null) pageJump.overlay.removeCallbacks(pageJump.previewFrame);
        if (backRegistered) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(navigateBack);
        handler.removeCallbacks(saveLater);
        handler.removeCallbacks(hideScrollUndo);
        handler.removeCallbacks(syncLater);
        handler.removeCallbacks(positionSyncLater);
        worker.shutdown();
        catalogDownloadWorker.shutdown();
        reader.destroy();
        super.onDestroy();
    }
}

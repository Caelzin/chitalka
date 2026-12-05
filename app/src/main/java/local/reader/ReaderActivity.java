package local.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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
import java.nio.file.Files;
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
import java.util.function.IntConsumer;
import org.json.*;

public final class ReaderActivity extends Activity {
    private static final int OPEN_BOOK = 1;
    private static final int DEFAULT_TEXT_SIZE = 20;
    private static final ReadingStyle DEFAULT_READING_STYLE = new ReadingStyle(1, 0, 1);
    private static final int[] READING_MARGINS = {12, 22, 36};
    private static final int[] READING_PALETTES = {
            R.style.ReaderPalette_Cream, R.style.ReaderPalette_White,
            R.style.ReaderPalette_Sepia, R.style.ReaderPalette_Green
    };
    private static final String[] READING_LINE_HEIGHTS = {"1.35", "1.55", "1.8"};
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable saveLater = this::saveReadingPosition;
    private SharedPreferences store;
    private ReaderView reader;
    private ScrollThumb bookThumb;
    private TextView title;
    private Button open;
    private Button back;
    private LinearLayout library;
    private LibraryPager libraryPages;
    private Button booksTab;
    private Button marksTab;
    private int libraryTab;
    private final OnBackInvokedCallback closeBook = this::returnToLibrary;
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
    private static final long MAX_IMPORT_BYTES = 100 * 1024 * 1024L;
    private FileObserver copyObserver;
    private boolean copyLossShown;
    private Relink pendingRelink;

    private record Relink(Selection selection, JSONObject bookmark) {}
    private JSONObject requestedMark;

    private record LibraryMark(Selection selection, JSONObject position, int index) {}
    private record ListRow(String title, String subtitle) {}

    private record ReadingStyle(int margin, int background, int spacing) {}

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
            return new Selection(source, file, name, selectedEntry, libraryKey);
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
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int top = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout()).top;
            view.setPadding(bars.left, 0, bars.right, bars.bottom);
            chrome.setPadding(0, top, 0, 0);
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
        LinearLayout tabs = new LinearLayout(this);
        tabs.setBaselineAligned(false);
        library.addView(tabs, new LinearLayout.LayoutParams(-1, dp(44)));
        booksTab = libraryTab(tabs, "Книги", 0);
        marksTab = libraryTab(tabs, "Закладки", 1);
        libraryPages = new LibraryPager(this, this::selectLibraryTab);
        library.addView(libraryPages, new LinearLayout.LayoutParams(-1, 0, 1));
        libraryTab = state == null ? 0 : state.getInt("libraryTab");
        FrameLayout page = readerPage = new FrameLayout(this);
        root.addView(page, 0, new FrameLayout.LayoutParams(-1, -1));
        reader = new ReaderView(this);
        reader.setVerticalScrollBarEnabled(false);
        applyPalette(readingStyle());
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
        GestureDetector readingTaps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) {
                return true;
            }

            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                float y = event.getY();
                float middleHeight = reader.getHeight() / 4f;
                if (!ready || y < middleHeight || y > reader.getHeight() - middleHeight
                        || event.getX() < dp(28) || event.getX() > reader.getWidth() - dp(28)) return false;
                readingChromeHidden = !readingChromeHidden;
                updateReadingChrome();
                return true;
            }
        });
        reader.setOnTouchListener((view, event) -> {
            readingTaps.onTouchEvent(event);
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
        showDialog(new AlertDialog.Builder(this).setItems(new String[]{"Удалить из списка"}, (dialog, index) ->
                deleteLibraryBook(selection)).create());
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
                    .putStringSet("hiddenBooks", hidden).remove("marks:" + selection.key())
                    .remove("details:" + selection.key());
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
            store.edit().putString("marks:" + selection.key(), saved.toString()).apply();
            if (current != null && current.key().equals(selection.key())) {
                reader.evaluateJavascript("setBookmarkMarkers(" + markerPositions(selection) + ")", null);
            }
            update.run();
        }).create());
    }

    private Button libraryTab(LinearLayout tabs, String title, int index) {
        Button tab = button(title, () -> selectLibraryTab(index));
        tab.setTextSize(15);
        tab.setBackground(null);
        tabs.addView(tab, new LinearLayout.LayoutParams(0, -1, 1));
        return tab;
    }

    private void selectLibraryTab(int index) {
        if (index < 0 || index >= libraryPages.getChildCount()) return;
        boolean changed = libraryTab != index;
        libraryTab = index;
        libraryPages.setDisplayedChild(index);
        styleLibraryTab(booksTab, index == 0, changed);
        styleLibraryTab(marksTab, index == 1, changed);
        updateImportButton();
    }

    private void styleLibraryTab(Button tab, boolean active, boolean animate) {
        tab.setSelected(active);
        tab.setTypeface(android.graphics.Typeface.DEFAULT, active
                ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        tab.setTextColor(active ? Color.rgb(45, 37, 27) : Color.rgb(110, 101, 87));
        float scale = active ? 1.14f : 1f;
        tab.animate().cancel();
        if (animate) {
            tab.animate().scaleX(scale).scaleY(scale).setDuration(180)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        } else {
            tab.setScaleX(scale);
            tab.setScaleY(scale);
        }
    }

    private void updateImportButton() {
        open.setVisibility(current == null && libraryTab == 0 ? View.VISIBLE : View.GONE);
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
            readingChromeHidden = false;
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
        if (pendingRelink != null) {
            try {
                state.putString("relink", pendingRelink.selection().toJson().toString());
                if (pendingRelink.bookmark() != null) state.putString("relinkMark", pendingRelink.bookmark().toString());
            } catch (JSONException ignored) {
                // The user can choose the file again if the activity is recreated.
            }
        }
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
        ImageButton button = iconButton(kind, description, click);
        bookTools.addView(button, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }

    private ImageButton iconButton(ReaderIcon.Kind kind, String description, Runnable click) {
        ImageButton button = new ImageButton(this, null, android.R.attr.borderlessButtonStyle);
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
        title.setText(reading ? currentBookTitle() : "Библиотека");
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
        String title = book.details.title;
        return title.isBlank() ? current.label() : title;
    }

    private void updateReadingChrome() {
        boolean reading = current != null;
        boolean hidden = reading && readingChromeHidden;
        chrome.setVisibility(hidden ? View.GONE : View.VISIBLE);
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
        reader.evaluateJavascript("setReadingInset(" + inset + "," + readingChromeHidden + ")", null);
    }

    private void showMenu(View anchor) {
        PopupMenu menu = new PopupMenu(paletteContext(readingStyle()), anchor, Gravity.END);
        if (anchor == bookMenu) {
            menu.getMenu().add("Закладки").setOnMenuItemClickListener(item -> {
                showBookmarks();
                return true;
            });
        }
        menu.getMenu().add("Настройки").setOnMenuItemClickListener(item -> {
            showReadingSettings();
            return true;
        });
        menu.show();
    }

    private ReadingStyle readingStyle() {
        return new ReadingStyle(
                savedStyleOption("readingMargin", DEFAULT_READING_STYLE.margin(), READING_MARGINS.length),
                savedStyleOption("readingBackground", DEFAULT_READING_STYLE.background(), READING_PALETTES.length),
                savedStyleOption("readingSpacing", DEFAULT_READING_STYLE.spacing(), READING_LINE_HEIGHTS.length));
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
                + ";--line-height:" + READING_LINE_HEIGHTS[style.spacing()];
    }

    private void applyPalette(ReadingStyle style) {
        int color = paletteColor(style);
        screen.setBackgroundColor(color);
        chrome.setBackgroundColor(color);
        reader.setBackgroundColor(color);
    }

    private void showDialog(AlertDialog dialog) {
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

        SeekBar margins = styleOption(form, "Боковые поля", style.margin(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(value, currentStyle.background(), currentStyle.spacing()), dialog, false);
        }, "Узкие", "Обычные", "Широкие");
        SeekBar background = styleOption(form, "Фон приложения", style.background(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(currentStyle.margin(), value, currentStyle.spacing()), dialog, false);
        }, "Кремовый", "Белый", "Сепия", "Светло-зелёный");
        SeekBar spacing = styleOption(form, "Межстрочный интервал", style.spacing(), value -> {
            ReadingStyle currentStyle = readingStyle();
            applyReadingStyle(new ReadingStyle(currentStyle.margin(), currentStyle.background(), value), dialog, false);
        }, "Компактный", "Обычный", "Увеличенный");

        Button reset = button("Сбросить настройки", () -> {
            margins.setProgress(DEFAULT_READING_STYLE.margin());
            background.setProgress(DEFAULT_READING_STYLE.background());
            spacing.setProgress(DEFAULT_READING_STYLE.spacing());
            applyReadingStyle(DEFAULT_READING_STYLE, dialog, true);
        });
        reset.setTextSize(14);
        form.addView(reset, new LinearLayout.LayoutParams(-1, dp(48)));
        showDialog(dialog);
    }

    private void applyReadingStyle(ReadingStyle style, AlertDialog dialog, boolean resetSize) {
        ReadingStyle previous = readingStyle();
        SharedPreferences.Editor edit = store.edit().putInt("readingMargin", style.margin())
                .putInt("readingBackground", style.background()).putInt("readingSpacing", style.spacing());
        if (resetSize) edit.putInt("size", DEFAULT_TEXT_SIZE);
        edit.apply();
        if (previous.background() != style.background()) {
            applyPalette(style);
            tintDialog(dialog, style);
        }
        if (ready && current != null) {
            String size = resetSize ? "," + DEFAULT_TEXT_SIZE : "";
            reader.evaluateJavascript("setReadingStyle(" + JSONObject.quote(readingCss(style)) + size + ")",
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
        if (hasFocus && header != null) updateReadingChrome();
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
                        runOnUiThread(() -> selectEntry(selection, entries));
                    }
                } else {
                    runOnUiThread(() -> load(selection, true));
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

    private void selectEntry(Selection selection, List<String> entries) {
        if (isDestroyed() || isFinishing()) {
            localCopy(selection).delete();
            return;
        }
        if (entries.size() == 1) {
            load(selection.withEntry(entries.get(0)), true);
            return;
        }
        AlertDialog dialog = listDialog("Книги в ZIP", entries.toArray(new String[0]), index ->
                load(selection.withEntry(entries.get(index)), true));
        dialog.setOnCancelListener(window -> cancelImport(selection));
        showDialog(dialog);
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
        worker.execute(() -> {
            File file = localCopy(selection);
            try {
                Book parsed;
                if (imported) {
                    parsed = Book.read(file, selection.name(), selection.entry());
                } else {
                    parsed = readOrRestore(selection);
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) {
                        if (imported) file.delete();
                        return;
                    }
                    capture(false, () -> showBook(selection, parsed, imported));
                });
            } catch (IOException | RuntimeException exception) {
                if (imported) file.delete();
                runOnUiThread(() -> {
                    if (imported && selection.libraryKey().isEmpty()) failed(exception);
                    else unavailable(selection, bookmark);
                });
            }
        });
    }

    private Book readOrRestore(Selection selection) throws IOException {
        File file = localCopy(selection);
        try {
            return Book.read(file, selection.name(), selection.entry());
        } catch (IOException unreadableCopy) {
            File replacement = File.createTempFile("restore-", ".book", getFilesDir());
            try {
                copySource(Uri.parse(selection.source()), replacement);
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
                .setMessage(selection.label() + "\nВыберите файл заново, чтобы открыть книгу с сохранённой позицией и закладками.")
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
        current = selection;
        copyLossShown = false;
        book = parsed;
        ready = false;
        handler.removeCallbacks(saveLater);
        setControls();
        bookmarkPreview = requestedMark != null;
        JSONObject saved = bookmarkPreview ? requestedMark : position(selection);
        requestedMark = null;
        int size = store.getInt("size", DEFAULT_TEXT_SIZE);
        ReadingStyle style = readingStyle();
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="ru"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'">
                <style>
                html { color-scheme: light; overflow-anchor: none; }
                body { margin: 0; background: var(--paper); color: #262420; font-family: sans-serif; line-height: var(--line-height); }
                main { max-width: 39em; margin: auto; padding: 18px calc(var(--margin) + 6px) 18px var(--margin); box-sizing: border-box; }
                p, h2 { margin: 0 0 .76em; overflow-wrap: anywhere; }
                h2 { font-size: 1.25em; font-weight: 650; }
                .bookmark-mark { position: absolute; left: 0; width: 2px; background: #c04a47; pointer-events: none; }
                </style></head>
                """);
        html.append("<body style=\"font-size:").append(size).append("px;").append(readingCss(style)).append("\" data-size=\"").append(size)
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
        reader.evaluateJavascript("snapshot(" + bookmark + ")", result -> {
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
                    boolean removed = false;
                    int block = position.getInt("block");
                    for (int i = saved.length() - 1; i >= 0; i--) {
                        JSONObject mark = saved.optJSONObject(i);
                        if (mark != null && mark.optInt("block", -1) == block) {
                            saved.remove(i);
                            removed = true;
                        }
                    }
                    if (!removed) saved.put(position.put("time", System.currentTimeMillis()));
                    edit.putString("marks:" + selection.key(), saved.toString());
                    reader.evaluateJavascript("setBookmarkMarkers(" + markerPositions(saved) + ")", null);
                    Toast.makeText(this, removed ? "Закладка удалена" : "Закладка добавлена",
                            Toast.LENGTH_SHORT).show();
                }
                edit.apply();
            } catch (JSONException ignored) {
                // A page may be replaced before its script is ready.
            }
            if (whenDone != null) whenDone.run();
        });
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
        addInfoRow(rows, "Название", currentBookTitle());
        details.fields.forEach((label, values) -> addInfoRow(rows, label, String.join(", ", values)));
        if (!details.title.isBlank() && !current.label().equals(details.title)) {
            addInfoRow(rows, "Файл", current.label());
        }
        showDialog(new AlertDialog.Builder(this).setTitle("О книге").setView(scroll)
                .setPositiveButton("Закрыть", null).create());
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

    @Override protected void onResume() {
        super.onResume();
        checkCurrentCopy();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(saveLater);
        capture(false, null);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (copyObserver != null) copyObserver.stopWatching();
        if (backRegistered) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(closeBook);
        handler.removeCallbacks(saveLater);
        worker.shutdown();
        reader.destroy();
        super.onDestroy();
    }
}

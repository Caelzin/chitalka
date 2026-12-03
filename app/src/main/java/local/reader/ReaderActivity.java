package local.reader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.*;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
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
    private final Runnable saveLater = () -> capture(false, null);
    private SharedPreferences store;
    private WebView reader;
    private TextView title;
    private TextView empty;
    private Button open;
    private Button contents;
    private Button bookmarks;
    private Button addBookmark;
    private Selection current;
    private Book book;
    private String script;
    private boolean ready;

    private record Selection(String source, String file, String name, String entry) {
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

        title = new TextView(this);
        title.setText("Читалка");
        title.setTextSize(20);
        title.setTextColor(Color.rgb(38, 36, 32));
        title.setPadding(dp(18), dp(12), dp(18), dp(2));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(title);

        LinearLayout toolbar = new LinearLayout(this);
        root.addView(toolbar);
        open = button(toolbar, "Открыть", this::pickBook);
        contents = button(toolbar, "Главы", this::showContents);
        bookmarks = button(toolbar, "Закладки", this::showBookmarks);
        addBookmark = button(toolbar, "+", () -> capture(true, null));
        addBookmark.setContentDescription("Добавить закладку");

        FrameLayout page = new FrameLayout(this);
        root.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
        reader = new WebView(this);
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
                }
            }
        });
        reader.setOnScrollChangeListener((view, x, y, oldX, oldY) -> scheduleSave());
        reader.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP
                    || event.getActionMasked() == MotionEvent.ACTION_POINTER_UP
                    || event.getActionMasked() == MotionEvent.ACTION_CANCEL) scheduleSave();
            return false;
        });
        page.addView(reader, new FrameLayout.LayoutParams(-1, -1));
        empty = new TextView(this);
        empty.setGravity(Gravity.CENTER);
        empty.setText("Откройте книгу");
        empty.setTextSize(18);
        empty.setTextColor(Color.DKGRAY);
        page.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        setControls();

        try {
            JSONObject saved = new JSONObject(store.getString("last", "{}"));
            if (saved.has("file")) load(new Selection(saved.getString("source"), saved.getString("file"),
                    saved.getString("name"), saved.isNull("entry") ? null : saved.getString("entry")), false);
        } catch (JSONException exception) {
            error("Не удалось восстановить книгу");
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private Button button(LinearLayout toolbar, String text, Runnable click) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextSize(12);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(2), 0, dp(2), 0);
        toolbar.addView(button, new LinearLayout.LayoutParams(0, dp(48), text.equals("+") ? 0.55f : 1f));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private void setControls() {
        contents.setEnabled(ready);
        bookmarks.setEnabled(ready);
        addBookmark.setEnabled(ready);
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
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Книги в ZIP")
                .setItems(entries.toArray(new String[0]), (window, index) ->
                        load(new Selection(selection.source(), selection.file(), selection.name(), entries.get(index)), true))
                .setNegativeButton("Отмена", (window, which) -> cancelImport(selection))
                .create();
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
                    capture(false, () -> showBook(selection, parsed));
                });
            } catch (IOException | RuntimeException exception) {
                if (imported) file.delete();
                runOnUiThread(() -> failed(exception));
            }
        });
    }

    private void failed(Exception exception) {
        if (isDestroyed() || isFinishing()) return;
        open.setEnabled(true);
        error(exception.getLocalizedMessage());
    }

    private void error(String message) {
        new AlertDialog.Builder(this).setTitle("Не удалось открыть книгу")
                .setMessage(message).setPositiveButton("ОК", null).show();
    }

    private void showBook(Selection selection, Book parsed) {
        Selection previous = current;
        current = selection;
        book = parsed;
        ready = false;
        handler.removeCallbacks(saveLater);
        title.setText(selection.label());
        empty.setVisibility(View.GONE);
        setControls();
        JSONObject saved = position(selection);
        int size = store.getInt("size", 20);
        StringBuilder html = new StringBuilder("""
                <!doctype html><html lang="ru"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'">
                <style>
                html { color-scheme: light; overflow-anchor: none; }
                body { margin: 0; background: #fffdf8; color: #262420; font-family: sans-serif; line-height: 1.55; }
                main { max-width: 39em; margin: auto; padding: 18px 22px 100vh; box-sizing: border-box; }
                p, h2 { margin: 0 0 .76em; overflow-wrap: anywhere; }
                h2 { font-size: 1.25em; font-weight: 650; }
                </style></head>
                """);
        html.append("<body style=\"font-size:").append(size).append("px\" data-size=\"").append(size)
                .append("\" data-block=\"").append(saved.optInt("block")).append("\" data-offset=\"")
                .append(saved.optInt("offset")).append("\"><main>");
        for (int i = 0; i < parsed.paragraphs.size(); i++) {
            String tag = parsed.headings.contains(i) ? "h2" : "p";
            html.append('<').append(tag).append('>').append(TextUtils.htmlEncode(parsed.paragraphs.get(i)))
                    .append("</").append(tag).append('>');
        }
        html.append("</main><script>").append(script).append("</script></body></html>");
        reader.loadDataWithBaseURL(null, html.toString(), "text/html", "UTF-8", null);
        try {
            JSONObject last = new JSONObject().put("source", selection.source()).put("file", selection.file())
                    .put("name", selection.name()).put("entry", selection.entry() == null ? JSONObject.NULL : selection.entry());
            boolean savedLast = store.edit().putString("last", last.toString()).commit();
            if (savedLast && previous != null && !previous.file().equals(selection.file())) {
                new File(getFilesDir(), previous.file()).delete();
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
        handler.removeCallbacks(saveLater);
        handler.postDelayed(saveLater, 250);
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
                        .putInt("size", position.getInt("size"))
                        .putString("position:" + selection.key(), position.toString());
                if (bookmark) {
                    JSONArray saved = marks(selection);
                    saved.put(position);
                    edit.putString("marks:" + selection.key(), saved.toString());
                    Toast.makeText(this, "Закладка добавлена", Toast.LENGTH_SHORT).show();
                }
                edit.apply();
            } catch (JSONException ignored) {
                // A page may be replaced before its script is ready.
            }
            if (whenDone != null) whenDone.run();
        });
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
        JSONArray saved = marks(current);
        String[] labels = new String[saved.length()];
        for (int i = 0; i < labels.length; i++) labels[i] = saved.optJSONObject(i).optString("excerpt", "Закладка");
        showList("Закладки", "Закладок пока нет", labels, index -> {
            JSONObject mark = saved.optJSONObject(index);
            jump(mark.optInt("block"), mark.optInt("offset"));
        });
    }

    private void showList(String heading, String emptyMessage, String[] labels, Consumer<Integer> select) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(heading);
        if (labels.length == 0) dialog.setMessage(emptyMessage).setPositiveButton("ОК", null);
        else dialog.setItems(labels, (window, index) -> select.accept(index));
        dialog.show();
    }

    @Override protected void onPause() {
        handler.removeCallbacks(saveLater);
        capture(false, null);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(saveLater);
        worker.shutdown();
        reader.destroy();
        super.onDestroy();
    }
}

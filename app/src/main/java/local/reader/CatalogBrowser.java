package local.reader;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.ExecutorService;
import org.json.*;

final class CatalogBrowser {
    private static final String CATALOGS = "opds.catalogs";
    private static final String SAVED_PAGES = "opds.pages:";
    private final ReaderActivity activity;
    private final SharedPreferences store;
    private final ExecutorService worker;
    private FrameLayout libraryPage;
    private Runnable backAction;
    private Catalog openedCatalog;
    private CalibreCatalog calibre;
    private int pageVersion;
    private Runnable downloadIndicator;

    private record SavedPage(String title, String href) {}
    private record Catalog(String name, ReaderHttp.Server server) {}
    private record Trail(OpdsCatalog.Page page, String title, OpdsCatalog.Link search, Runnable back) {}
    private record BookFilters(Set<OpdsCatalog.ReadStatus> statuses, boolean downloaded, boolean notDownloaded,
                               Set<Integer> shelves, boolean noShelf) {
        static final BookFilters NONE = new BookFilters(Set.of(), false, false, Set.of(), false);

        boolean needsShelves() {
            return noShelf || !shelves.isEmpty();
        }

        boolean active() {
            return !statuses.isEmpty() || downloaded != notDownloaded || needsShelves();
        }

        boolean matches(OpdsCatalog.Entry entry, boolean localCopy, Map<Integer, Set<Integer>> membership) {
            if (entry.navigation() != null) return true;
            if (!statuses.isEmpty() && (entry.readStatus() == null || !statuses.contains(entry.readStatus()))) return false;
            if (downloaded != notDownloaded && downloaded != localCopy) return false;
            if (!needsShelves()) return true;
            Set<Integer> assigned = membership.get(entry.calibreId());
            return assigned != null && (noShelf && assigned.isEmpty() || assigned.stream().anyMatch(shelves::contains));
        }
    }

    private record HeaderAction(ReaderIcon.Kind icon, String label, Runnable run) {}
    private record Action(String label, Runnable run) {}
    interface SaveServer {
        void save(String name, ReaderHttp.Server server) throws IOException;
    }
    interface FetchPage {
        URI address() throws IOException;
    }

    CatalogBrowser(ReaderActivity activity, SharedPreferences store, ExecutorService worker) {
        this.activity = activity;
        this.store = store;
        this.worker = worker;
    }

    private List<Catalog> catalogs() {
        List<Catalog> catalogs = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(store.getString(CATALOGS, "[]"));
            for (int i = 0; i < saved.length(); i++) {
                JSONObject item = saved.getJSONObject(i);
                catalogs.add(new Catalog(item.getString("name"), server(item)));
            }
        } catch (JSONException ignored) {
            // Keep the entries decoded so far.
        }
        return catalogs;
    }

    ReaderHttp.Server downloadServer(String address) throws IOException {
        URI target = ReaderHttp.address(address);
        ReaderHttp.Server best = new ReaderHttp.Server(address, "", "");
        for (Catalog catalog : catalogs()) {
            ReaderHttp.Server candidate = catalog.server();
            URI uri = candidate.uri();
            if (ReaderHttp.sameOrigin(uri, target)) {
                if (best.user().isEmpty() || candidate.url().length() > best.url().length()) best = candidate;
            }
        }
        return best;
    }

    BookDetails downloadedMetadata(String source, int knownId) throws IOException, JSONException {
        ReaderHttp.Server server = downloadServer(source);
        if (server.url().equals(source)) return null;
        int id = knownId;
        if (id <= 0) {
            String[] path = ReaderHttp.address(source).getPath().split("/");
            for (int i = 0; i + 2 < path.length; i++) {
                if (!path[i].equals("opds") || !path[i + 1].equals("download")) continue;
                try {
                    id = Integer.parseInt(path[i + 2]);
                } catch (NumberFormatException ignored) {
                    return null;
                }
                break;
            }
        }
        return id > 0 ? new CalibreCatalog(server).details(id) : null;
    }

    static ReaderHttp.Server server(JSONObject item) {
        return new ReaderHttp.Server(item.optString("url"), item.optString("user"), item.optString("password"));
    }

    static JSONObject settings(ReaderHttp.Server server) throws JSONException {
        return new JSONObject().put("url", server.url()).put("user", server.user()).put("password", server.password());
    }

    private void saveCatalogs(List<Catalog> catalogs) {
        JSONArray array = new JSONArray();
        try {
            for (Catalog catalog : catalogs) array.put(settings(catalog.server()).put("name", catalog.name()));
            store.edit().putString(CATALOGS, array.toString()).apply();
        } catch (JSONException exception) {
            throw new IllegalStateException(exception);
        }
    }

    FrameLayout libraryPage() {
        if (libraryPage == null) {
            libraryPage = new FrameLayout(activity);
            renderLibraryPage();
        }
        return libraryPage;
    }

    boolean isOpen() {
        return openedCatalog != null;
    }

    void close() {
        renderLibraryPage();
    }

    void updateDownloadIndicator() {
        if (downloadIndicator != null) downloadIndicator.run();
    }

    boolean canGoBack() {
        return backAction != null;
    }

    void goBack() {
        if (backAction != null) backAction.run();
    }

    private void replacePage(View content, Runnable back) {
        backAction = back;
        downloadIndicator = null;
        pageVersion++;
        libraryPage.removeAllViews();
        libraryPage.addView(content, new FrameLayout.LayoutParams(-1, -1));
        activity.updateBackNavigation();
        activity.updateCatalogChrome();
    }

    private void showPage(String title, View content, Runnable back, Action... actions) {
        showPage(title, content, back, List.of(), actions);
    }

    private void showPage(String title, View content, Runnable back, List<HeaderAction> icons, Action... actions) {
        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        addHeading(header, openedCatalog.name(), 20, activity.dp(16), 1);
        for (HeaderAction action : icons) addHeaderIcon(header, action);
        addHeaderIcon(header, new HeaderAction(ReaderIcon.Kind.CLOSE, "Закрыть каталог", this::renderLibraryPage));
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        if (!title.isBlank()) {
            LinearLayout section = new LinearLayout(activity);
            section.setGravity(Gravity.CENTER_VERTICAL);
            var backButton = activity.button("‹", back);
            backButton.setTextSize(24);
            backButton.setContentDescription("Назад");
            section.addView(backButton, new LinearLayout.LayoutParams(activity.dp(48), activity.dp(40)));
            addHeading(section, title, 16, 0, 2);
            page.addView(section, new LinearLayout.LayoutParams(-1, -2));
        }
        if (actions.length > 0) {
            LinearLayout tools = new LinearLayout(activity);
            for (Action action : actions) {
                var button = activity.button(action.label(), action.run());
                button.setTextSize(14);
                tools.addView(button, new LinearLayout.LayoutParams(0, activity.dp(48), 1));
            }
            page.addView(tools, new LinearLayout.LayoutParams(-1, -2));
        }
        page.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        replacePage(page, back);
    }

    private void addHeading(LinearLayout row, String title, int size, int startPadding, int lines) {
        TextView heading = new TextView(activity);
        heading.setText(title);
        heading.setTextSize(size);
        heading.setAccessibilityHeading(true);
        heading.setMaxLines(lines);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heading.setPaddingRelative(startPadding, activity.dp(6), activity.dp(8), activity.dp(6));
        row.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
    }

    private void addHeaderIcon(LinearLayout row, HeaderAction action) {
        row.addView(activity.iconButton(action.icon(), action.label(), action.run()),
                new LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)));
    }

    private View message(String text) {
        TextView message = new TextView(activity);
        message.setText(text);
        message.setTextSize(16);
        message.setPadding(activity.dp(16), activity.dp(12), activity.dp(16), 0);
        return message;
    }

    private void renderLibraryPage() {
        openedCatalog = null;
        calibre = null;
        List<Catalog> catalogs = catalogs();
        List<ReaderActivity.ListRow> rows = new ArrayList<>();
        rows.add(new ReaderActivity.ListRow("Добавить каталог", catalogs.isEmpty() ? "Укажите адрес каталога OPDS" : null));
        for (Catalog catalog : catalogs) rows.add(new ReaderActivity.ListRow(catalog.name(), catalog.server().url()));
        replacePage(activity.scrollingRows(rows, index -> {
            if (index == 0) {
                edit(catalogs, -1);
            } else {
                Catalog catalog = catalogs.get(index - 1);
                fetch(catalog, catalog.server()::uri, "", null, BookFilters.NONE, this::renderLibraryPage);
            }
        }, index -> {
            if (index == 0) {
                edit(catalogs, -1);
            } else {
                int catalogIndex = index - 1;
                Catalog catalog = catalogs.get(catalogIndex);
                activity.showDialog(new AlertDialog.Builder(activity).setTitle(catalog.name())
                        .setItems(new String[]{"Сохранённые разделы", "Изменить", "Удалить"}, (window, action) -> {
                            if (action == 0) showSavedPages(catalog);
                            else if (action == 1) edit(catalogs, catalogIndex);
                            else {
                                catalogs.remove(catalogIndex);
                                store.edit().remove(SAVED_PAGES + catalog.server().url()).apply();
                                saveCatalogs(catalogs);
                                renderLibraryPage();
                            }
                        }).setNegativeButton("Назад", null).create());
            }
        }, 14, 2), null);
    }

    private void edit(List<Catalog> catalogs, int index) {
        Catalog current = index < 0 ? new Catalog("", new ReaderHttp.Server("", "", "")) : catalogs.get(index);
        serverDialog("Каталог OPDS", current.name(), current.server(), (name, server) -> {
            if (index < 0) catalogs.add(new Catalog(name, server));
            else catalogs.set(index, new Catalog(name, server));
            saveCatalogs(catalogs);
            renderLibraryPage();
        });
    }

    void serverDialog(String heading, String name, ReaderHttp.Server server, SaveServer save) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(activity.dp(24), 0, activity.dp(24), 0);
        EditText label = name == null ? null : field("Название (необязательно)", name, InputType.TYPE_CLASS_TEXT);
        EditText address = field("Адрес", server.url(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText user = field("Логин", server.user(), InputType.TYPE_CLASS_TEXT);
        EditText password = field("Пароль", server.password(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (label != null) form.addView(label);
        form.addView(address);
        form.addView(user);
        form.addView(password);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(heading).setView(form)
                .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).create();
        activity.showDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                ReaderHttp.Server updated = new ReaderHttp.Server(address.getText().toString().strip(),
                        user.getText().toString().strip(), password.getText().toString());
                URI uri = updated.uri();
                String title = label == null ? "" : label.getText().toString().strip();
                if (label != null && title.isBlank()) {
                    loadCatalogName(dialog, address, updated, uri, save);
                } else {
                    save.save(title, updated);
                    dialog.dismiss();
                }
            } catch (IOException exception) {
                address.setError(exception.getMessage());
            }
        });
    }

    private void loadCatalogName(AlertDialog dialog, EditText address, ReaderHttp.Server server, URI uri,
                                 SaveServer save) {
        var submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setEnabled(false);
        submit.setText("Подключение…");
        worker.execute(() -> {
            try {
                String title = OpdsCatalog.load(server, uri).title();
                activity.runOnUiThread(() -> {
                    if (!dialog.isShowing() || activity.isDestroyed() || activity.isFinishing()) return;
                    try {
                        save.save(title.isBlank() ? uri.getHost() : title, server);
                        dialog.dismiss();
                    } catch (IOException exception) {
                        address.setError(exception.getMessage());
                        submit.setText("Сохранить");
                        submit.setEnabled(true);
                    }
                });
            } catch (IOException | JSONException | RuntimeException exception) {
                activity.runOnUiThread(() -> {
                    if (!dialog.isShowing() || activity.isDestroyed() || activity.isFinishing()) return;
                    address.setError(exception.getLocalizedMessage());
                    submit.setText("Сохранить");
                    submit.setEnabled(true);
                });
            }
        });
    }

    private EditText field(String hint, String value, int type) {
        EditText field = new EditText(activity);
        field.setHint(hint);
        field.setInputType(type);
        field.setSingleLine(true);
        field.setText(value);
        return field;
    }

    private void fetch(Catalog catalog, FetchPage address, String title, OpdsCatalog.Link inheritedSearch,
                       BookFilters filter, Runnable back) {
        openCatalog(catalog);
        showPage(title, message("Загрузка каталога…"), back);
        int requestVersion = pageVersion;
        worker.execute(() -> {
            try {
                OpdsCatalog.Page page = OpdsCatalog.load(catalog.server(), address.address());
                OpdsCatalog.Link search = page.search() == null ? inheritedSearch : page.search();
                activity.runOnUiThread(() -> {
                    if (!pageIsCurrent(requestVersion)) return;
                    applyFilters(catalog, new Trail(page, title, search, back), filter);
                });
            } catch (IOException | JSONException | RuntimeException exception) {
                activity.runOnUiThread(() -> {
                    if (!pageIsCurrent(requestVersion)) return;
                    showPage(title, message("Не удалось открыть каталог.\n" + exception.getLocalizedMessage()), back,
                            new Action("Повторить", () -> fetch(catalog, address, title, inheritedSearch, filter, back)));
                });
            }
        });
    }

    private void openCatalog(Catalog catalog) {
        if (!catalog.equals(openedCatalog)) calibre = new CalibreCatalog(catalog.server());
        openedCatalog = catalog;
    }

    private void view(Catalog catalog, Trail trail, BookFilters filter, Map<Integer, Set<Integer>> memberships) {
        view(catalog, trail, filter, memberships, 0);
    }

    private void view(Catalog catalog, Trail trail, BookFilters filter, Map<Integer, Set<Integer>> memberships,
                      int scrollY) {
        OpdsCatalog.Page page = trail.page();
        Runnable backToPage = () -> view(catalog, trail, filter, memberships);
        List<HeaderAction> icons = new ArrayList<>();
        if (trail.search() != null) {
            icons.add(new HeaderAction(ReaderIcon.Kind.SEARCH, "Поиск в каталоге",
                    () -> search(catalog, trail, backToPage)));
        }
        if (page.entries().stream().anyMatch(entry -> entry.navigation() == null) || !page.facets().isEmpty()
                || filter.active()) {
            icons.add(new HeaderAction(ReaderIcon.Kind.FILTER, filter.active() ? "Фильтры включены" : "Фильтры",
                    () -> filters(catalog, trail, filter)));
        }
        Set<String> downloadedKeys = activity.downloadedCatalogKeys();
        List<OpdsCatalog.Entry> entries = page.entries().stream().filter(entry ->
                filter.matches(entry, filter.downloaded() != filter.notDownloaded()
                        && hasLocalCopy(catalog, entry, downloadedKeys), memberships)).toList();
        List<ReaderActivity.ListRow> rows = new ArrayList<>();
        for (OpdsCatalog.Entry entry : entries) {
            String title = entry.title().isBlank() ? "Без названия" : entry.title();
            String detail = entry.author().isBlank() ? entry.summary() : entry.author();
            if (entry.navigation() != null && entry.itemCount() >= 0) {
                String count = sectionCount(entry.itemCount());
                detail = detail.isBlank() ? count : count + " · " + detail;
            }
            ReaderIcon.Kind icon = null;
            if (entry.navigation() == null) {
                if (activity.catalogBookLoading(catalog.server(), entry)) {
                    icon = ReaderIcon.Kind.LOADING_OFFLINE;
                    detail = "Скачивается…";
                } else icon = hasLocalCopy(catalog, entry, downloadedKeys) ? ReaderIcon.Kind.SAVED_OFFLINE : ReaderIcon.Kind.OFFLINE_SLOT;
            }
            rows.add(new ReaderActivity.ListRow(title, detail.isBlank() ? null : detail, icon));
        }
        if (page.next() != null) rows.add(new ReaderActivity.ListRow("Дальше", null));
        View content = rows.isEmpty()
                ? message(filter.active() ? "На этой странице нет совпадений." : "Здесь пока нет книг.")
                : activity.scrollingRowsWithMenu(rows, index -> {
                    if (index == entries.size()) {
                        fetch(catalog, () -> ReaderHttp.address(page.next().href()), trail.title(), trail.search(),
                                filter, backToPage);
                        return;
                    }
                    OpdsCatalog.Entry entry = entries.get(index);
                    if (entry.navigation() != null) {
                        String title = entry.title().isBlank() ? "Раздел" : entry.title();
                        fetch(catalog, () -> ReaderHttp.address(entry.navigation().href()), title,
                                trail.search(), BookFilters.NONE, backToPage);
                    } else details(catalog, backToPage, entry);
                }, (anchor, index) -> {
                    if (index == entries.size()) return;
                    OpdsCatalog.Entry entry = entries.get(index);
                    if (entry.navigation() != null) savePage(catalog, entry.title(), entry.navigation().href());
                    else bookActions(anchor, catalog, entries, entry, backToPage);
                }, 14, 3);
        showPage(trail.title(), content, trail.back(), icons);
        ScrollView scroll = content instanceof FrameLayout list && list.getChildAt(0) instanceof ScrollView scroller
                ? scroller : null;
        if (scroll != null && scrollY > 0) scroll.post(() -> scroll.scrollTo(0, scrollY));
        downloadIndicator = () -> view(catalog, trail, filter, memberships, scroll == null ? 0 : scroll.getScrollY());
    }

    private String sectionCount(long count) {
        long tens = count % 100;
        long digit = count % 10;
        String unit = tens >= 11 && tens <= 14 ? "книг"
                : digit == 1 ? "книга" : digit >= 2 && digit <= 4 ? "книги" : "книг";
        return java.text.NumberFormat.getIntegerInstance().format(count) + " " + unit;
    }

    private boolean hasLocalCopy(Catalog catalog, OpdsCatalog.Entry entry, Set<String> downloadedKeys) {
        return entry.downloads().stream().anyMatch(link ->
                activity.catalogBookDownloaded(catalog.server(), entry, link, downloadedKeys));
    }

    private void applyFilters(Catalog catalog, Trail trail, BookFilters filter) {
        if (!filter.needsShelves()) {
            view(catalog, trail, filter, Map.of());
            return;
        }
        Set<Integer> ids = trail.page().entries().stream().map(OpdsCatalog.Entry::calibreId)
                .filter(id -> id > 0).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            view(catalog, trail, filter, Map.of());
            return;
        }
        showPage(trail.title(), message("Проверка полок…"), trail.back());
        int requestVersion = pageVersion;
        CalibreCatalog source = calibre;
        worker.execute(() -> {
            try {
                Map<Integer, Set<Integer>> membership = source.shelvesFor(ids);
                activity.runOnUiThread(() -> {
                    if (pageIsCurrent(requestVersion)) view(catalog, trail, filter, membership);
                });
            } catch (IOException | JSONException | RuntimeException exception) {
                activity.runOnUiThread(() -> {
                    if (!pageIsCurrent(requestVersion)) return;
                    showPage(trail.title(), message("Не удалось получить полки.\n" + exception.getLocalizedMessage()),
                            trail.back(), new Action("Повторить", () -> applyFilters(catalog, trail, filter)),
                            new Action("Фильтры", () -> filters(catalog, trail, filter)));
                });
            }
        });
    }

    private boolean pageIsCurrent(int version) {
        return !activity.isDestroyed() && !activity.isFinishing() && pageVersion == version;
    }

    private void filters(Catalog catalog, Trail trail, BookFilters filter) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(activity.dp(24), 0, activity.dp(24), activity.dp(12));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form);
        Set<OpdsCatalog.ReadStatus> statuses = new HashSet<>(filter.statuses());
        boolean showStatus = !statuses.isEmpty() || trail.page().entries().stream().anyMatch(entry -> entry.readStatus() != null);
        if (showStatus) {
            addFilterHeading(form, "Статус чтения");
            for (OpdsCatalog.ReadStatus status : OpdsCatalog.ReadStatus.values()) {
                CheckBox box = addFilterOption(form, status.label, statuses.contains(status));
                box.setOnCheckedChangeListener((button, checked) -> {
                    if (checked) statuses.add(status);
                    else statuses.remove(status);
                });
            }
        }
        addFilterHeading(form, "Файл на устройстве");
        CheckBox downloaded = addFilterOption(form, "Скачано", filter.downloaded());
        CheckBox notDownloaded = addFilterOption(form, "Не скачано", filter.notDownloaded());
        Set<Integer> shelves = new HashSet<>(filter.shelves());
        boolean showShelves = filter.needsShelves() || trail.page().entries().stream().anyMatch(entry -> entry.calibreId() > 0);
        CheckBox noShelf;
        if (showShelves) {
            addFilterHeading(form, "Полки каталога");
            noShelf = addFilterOption(form, "Не в списках", filter.noShelf());
        } else noShelf = null;
        LinearLayout shelfOptions = new LinearLayout(activity);
        shelfOptions.setOrientation(LinearLayout.VERTICAL);
        if (showShelves) form.addView(shelfOptions);
        List<OpdsCatalog.Facet> facets = trail.page().facets();
        if (!facets.isEmpty()) addBookAction(form, "Настройки каталога", () -> showFacets(catalog, trail, filter, facets));
        Runnable back = () -> applyFilters(catalog, trail, filter);
        Button reset = footerButton("Сбросить", () -> applyFilters(catalog, trail, BookFilters.NONE));
        Button apply = footerButton("Применить", () -> applyFilters(catalog, trail,
                new BookFilters(Set.copyOf(statuses), downloaded.isChecked(), notDownloaded.isChecked(),
                        Set.copyOf(shelves), noShelf != null && noShelf.isChecked())));
        LinearLayout page = pageWithFooter(scroll, reset, apply);
        showPage("Фильтры", page, back);
        if (showShelves) loadShelfOptions(shelfOptions, shelves);
    }

    private LinearLayout pageWithFooter(View content, Button... actions) {
        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout footer = new LinearLayout(activity);
        footer.setPadding(activity.dp(8), 0, activity.dp(8), 0);
        for (Button action : actions) {
            footer.addView(action, new LinearLayout.LayoutParams(0, activity.dp(52), 1));
        }
        page.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        return page;
    }

    private Button footerButton(String label, Runnable action) {
        var button = activity.button(label, action);
        button.setTextSize(15);
        return button;
    }

    private void addFilterHeading(LinearLayout form, String title) {
        TextView heading = new TextView(activity);
        heading.setText(title);
        heading.setTextSize(15);
        heading.setAccessibilityHeading(true);
        heading.setPadding(0, activity.dp(12), 0, 0);
        form.addView(heading);
    }

    private CheckBox addFilterOption(LinearLayout form, String label, boolean checked) {
        CheckBox option = new CheckBox(activity);
        option.setText(label);
        option.setButtonTintList(ColorStateList.valueOf(0xff413526));
        option.setChecked(checked);
        option.setMinimumHeight(activity.dp(48));
        form.addView(option, new LinearLayout.LayoutParams(-1, -2));
        return option;
    }

    private void loadShelfOptions(LinearLayout options, Set<Integer> selected) {
        CalibreCatalog source = calibre;
        int requestVersion = pageVersion;
        worker.execute(() -> {
            try {
                List<CalibreCatalog.Shelf> shelves = source.shelves();
                activity.runOnUiThread(() -> {
                    if (!pageIsCurrent(requestVersion)) return;
                    for (CalibreCatalog.Shelf shelf : shelves) {
                        CheckBox option = addFilterOption(options, shelf.name(), selected.contains(shelf.id()));
                        option.setOnCheckedChangeListener((button, checked) -> {
                            if (checked) selected.add(shelf.id());
                            else selected.remove(shelf.id());
                        });
                    }
                });
            } catch (IOException | JSONException | RuntimeException exception) {
                activity.runOnUiThread(() -> {
                    if (pageIsCurrent(requestVersion)) {
                        options.addView(message("Имена полок недоступны."));
                    }
                });
            }
        });
    }

    private void showFacets(Catalog catalog, Trail trail, BookFilters filter, List<OpdsCatalog.Facet> facets) {
        String[] options = facets.stream().map(facet -> {
            String name = facet.link().title().isBlank() ? "Фильтр каталога" : facet.link().title();
            return facet.group().isBlank() ? name : facet.group() + " · " + name;
        }).toArray(String[]::new);
        activity.showDialog(new AlertDialog.Builder(activity).setTitle("Настройки каталога")
                .setItems(options, (dialog, index) ->
                        fetch(catalog, () -> ReaderHttp.address(facets.get(index).link().href()),
                                trail.title(), trail.search(), filter, () -> applyFilters(catalog, trail, filter)))
                .setNegativeButton("Закрыть", null).create());
    }

    private List<SavedPage> savedPages(Catalog catalog) {
        List<SavedPage> pages = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(store.getString(SAVED_PAGES + catalog.server().url(), "[]"));
            for (int i = 0; i < saved.length(); i++) {
                JSONObject page = saved.getJSONObject(i);
                pages.add(new SavedPage(page.getString("title"), page.getString("href")));
            }
        } catch (JSONException ignored) {
            // Keep the entries decoded so far.
        }
        return pages;
    }

    private void savePages(Catalog catalog, List<SavedPage> pages) {
        JSONArray array = new JSONArray();
        try {
            for (SavedPage page : pages) array.put(new JSONObject().put("title", page.title()).put("href", page.href()));
            store.edit().putString(SAVED_PAGES + catalog.server().url(), array.toString()).apply();
        } catch (JSONException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private void savePage(Catalog catalog, String title, String href) {
        List<SavedPage> pages = savedPages(catalog);
        pages.removeIf(page -> page.href().equals(href));
        pages.add(new SavedPage(title.isBlank() ? href : title, href));
        savePages(catalog, pages);
        android.widget.Toast.makeText(activity, "Раздел сохранён", android.widget.Toast.LENGTH_SHORT).show();
    }

    private void showSavedPages(Catalog catalog) {
        openCatalog(catalog);
        List<SavedPage> pages = savedPages(catalog);
        View content = pages.isEmpty()
                ? message("Удерживайте название раздела в каталоге, чтобы сохранить его.")
                : activity.scrollingRows(pages.stream()
                        .map(page -> new ReaderActivity.ListRow(page.title(), page.href())).toList(), index ->
                        fetch(catalog, () -> ReaderHttp.address(pages.get(index).href()), pages.get(index).title(),
                                null, BookFilters.NONE, () -> showSavedPages(catalog)), index ->
                        activity.showDialog(new AlertDialog.Builder(activity).setTitle("Убрать сохранённый раздел?")
                                .setPositiveButton("Убрать", (d, w) -> {
                                    pages.remove((int) index);
                                    savePages(catalog, pages);
                                    showSavedPages(catalog);
                                }).setNegativeButton("Назад", null).create()), 14, 2);
        showPage("Сохранённые разделы", content, this::renderLibraryPage);
    }

    private void search(Catalog catalog, Trail trail, Runnable back) {
        EditText query = field("Название или автор", "", InputType.TYPE_CLASS_TEXT);
        activity.showDialog(new AlertDialog.Builder(activity).setTitle("Поиск в каталоге").setView(query)
                .setPositiveButton("Найти", (d, w) -> {
                    String text = query.getText().toString().strip();
                    if (!text.isEmpty()) fetch(catalog, () -> OpdsCatalog.search(catalog.server(), trail.search(), text),
                            "Результаты поиска", trail.search(), BookFilters.NONE, back);
                }).setNegativeButton("Назад", null).create());
    }

    private void bookActions(View anchor, Catalog catalog, List<OpdsCatalog.Entry> entries,
                             OpdsCatalog.Entry entry, Runnable refresh) {
        List<Action> actions = new ArrayList<>();
        Set<String> downloadedKeys = activity.downloadedCatalogKeys();
        List<OpdsCatalog.Link> choices = entry.downloads().stream()
                .filter(link -> ".zip".equals(OpdsCatalog.extension(link))
                        || !activity.catalogBookDownloaded(catalog.server(), entry, link, downloadedKeys)).toList();
        if (!choices.isEmpty()) actions.add(new Action("Скачать",
                () -> download(catalog, entry, preferredFormat(choices), null)));
        if (entry.downloads().isEmpty() && entry.complete() != null) {
            actions.add(new Action("Скачать", () -> loadDownloadChoices(catalog, entry, refresh)));
        }
        List<ReaderActivity.CatalogDownload> available = new ArrayList<>();
        for (OpdsCatalog.Entry item : entries) {
            if (item.downloads().isEmpty() || hasLocalCopy(catalog, item, downloadedKeys)) continue;
            available.add(new ReaderActivity.CatalogDownload(item, preferredFormat(item.downloads())));
        }
        if (available.size() > 1) {
            actions.add(new Action("Выбрать несколько", () -> chooseDownloads(catalog, available, entry, refresh)));
        }
        if (actions.isEmpty()) return;
        PopupMenu menu = new PopupMenu(activity, anchor, Gravity.START);
        for (Action action : actions) {
            menu.getMenu().add(action.label()).setOnMenuItemClickListener(item -> {
                activity.getWindow().getDecorView().post(action.run());
                return true;
            });
        }
        menu.show();
    }

    private void loadDownloadChoices(Catalog catalog, OpdsCatalog.Entry entry, Runnable refresh) {
        AlertDialog loading = new AlertDialog.Builder(activity).setTitle(bookTitle(entry))
                .setMessage("Загрузка доступных форматов…").setNegativeButton("Отмена", null).create();
        activity.showDialog(loading);
        worker.execute(() -> {
            OpdsCatalog.Entry full = completeEntry(catalog, entry);
            activity.runOnUiThread(() -> {
                if (!loading.isShowing() || activity.isDestroyed() || activity.isFinishing()) return;
                loading.dismiss();
                if (full.downloads().isEmpty()) {
                    activity.showDialog(new AlertDialog.Builder(activity)
                            .setMessage("Не удалось получить ссылку на файл в поддерживаемом формате.")
                            .setPositiveButton("Закрыть", null).create());
                } else download(catalog, full, preferredFormat(full.downloads()), refresh);
            });
        });
    }

    private OpdsCatalog.Link preferredFormat(List<OpdsCatalog.Link> links) {
        return links.stream().filter(link -> ".epub".equals(OpdsCatalog.extension(link)))
                .findFirst().orElse(links.get(0));
    }

    private void download(Catalog catalog, OpdsCatalog.Entry entry, OpdsCatalog.Link link, Runnable refresh) {
        activity.downloadCatalogBooks(catalog.server(), List.of(new ReaderActivity.CatalogDownload(entry, link)), refresh);
    }

    private void chooseDownloads(Catalog catalog, List<ReaderActivity.CatalogDownload> available,
                                 OpdsCatalog.Entry first, Runnable refresh) {
        LinearLayout choices = new LinearLayout(activity);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.setPadding(activity.dp(16), 0, activity.dp(16), 0);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(choices);
        List<CheckBox> boxes = new ArrayList<>();
        for (ReaderActivity.CatalogDownload book : available) {
            boxes.add(addFilterOption(choices, bookTitle(book.entry()) + " · " + format(book.link()),
                    book.entry() == first));
        }
        var download = footerButton("", () -> {
            List<ReaderActivity.CatalogDownload> queue = new ArrayList<>();
            for (int i = 0; i < boxes.size(); i++) {
                if (boxes.get(i).isChecked()) queue.add(available.get(i));
            }
            activity.downloadCatalogBooks(catalog.server(), queue, refresh);
        });
        var selectAll = footerButton("", () -> {});
        Runnable update = () -> {
            long count = boxes.stream().filter(CheckBox::isChecked).count();
            selectAll.setText(count == available.size() ? "Снять выбор" : "Выбрать все");
            download.setText(count == 0 ? "Скачать" : "Скачать (" + count + ")");
            download.setEnabled(count > 0);
        };
        selectAll.setOnClickListener(view -> {
            boolean checked = boxes.stream().anyMatch(box -> !box.isChecked());
            for (CheckBox box : boxes) box.setChecked(checked);
        });
        for (CheckBox box : boxes) box.setOnCheckedChangeListener((button, checked) -> update.run());
        update.run();
        showPage("Выбрать книги", pageWithFooter(scroll, selectAll, download), refresh);
    }

    private String format(OpdsCatalog.Link link) {
        return OpdsCatalog.extension(link).substring(1).toUpperCase(Locale.ROOT);
    }

    private String bookTitle(OpdsCatalog.Entry entry) {
        return entry.title().isBlank() ? "Без названия" : entry.title();
    }

    private OpdsCatalog.Entry completeEntry(Catalog catalog, OpdsCatalog.Entry entry) {
        if (entry.complete() == null) return entry;
        try {
            OpdsCatalog.Page page = OpdsCatalog.load(catalog.server(), ReaderHttp.address(entry.complete().href()));
            OpdsCatalog.Entry full = page.entries().stream().filter(item -> item.navigation() == null
                    && !entry.id().isBlank() && item.id().equals(entry.id())).findFirst().orElse(null);
            if (full == null && page.entries().size() == 1 && page.entries().get(0).navigation() == null) {
                full = page.entries().get(0);
            }
            if (full == null) return entry;
            BookDetails details = new BookDetails();
            details.include(full.details());
            details.include(entry.details());
            List<OpdsCatalog.Link> downloads = new ArrayList<>(entry.downloads());
            for (OpdsCatalog.Link link : full.downloads()) {
                if (downloads.stream().noneMatch(previous -> previous.href().equals(link.href())
                        && format(previous).equals(format(link)))) downloads.add(link);
            }
            OpdsCatalog.Link cover = full.cover() == null ? entry.cover() : full.cover();
            return new OpdsCatalog.Entry(entry.id(), details.title, details, null, downloads, null, cover,
                    full.calibreId() > 0 ? full.calibreId() : entry.calibreId(),
                    full.readStatus() == null ? entry.readStatus() : full.readStatus(), -1);
        } catch (IOException | JSONException | RuntimeException ignored) {
            return entry;
        }
    }

    private void loadCover(Catalog catalog, OpdsCatalog.Link link, BookDetails details) throws IOException {
        HttpURLConnection connection = ReaderHttp.get(catalog.server(), ReaderHttp.address(link.href()), "image/*");
        try {
            ReaderHttp.requireSuccess(connection);
            try (InputStream input = connection.getInputStream()) {
                details.readCover(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    private void details(Catalog catalog, Runnable back, OpdsCatalog.Entry entry) {
        ScrollView scroll = new ScrollView(activity);
        showPage("О книге", scroll, back);
        renderDetails(catalog, entry, entry.details(), entry.complete() != null, scroll);
        int requestVersion = pageVersion;
        CalibreCatalog source = calibre;
        worker.execute(() -> {
            OpdsCatalog.Entry full = completeEntry(catalog, entry);
            BookDetails info = new BookDetails();
            if (source != null && full.calibreId() > 0) {
                try {
                    info.include(source.details(full.calibreId()));
                } catch (IOException | JSONException | RuntimeException ignored) {
                    // OPDS metadata remains available to accounts with narrower API access.
                }
            }
            full.details().fields.forEach((label, values) -> {
                if (!info.fields.containsKey(label)) values.forEach(value -> info.add(label, value));
            });
            if (info.title.isBlank()) info.title = full.title();
            info.include(activity.downloadedCatalogDetails(catalog.server(), full));
            if (info.cover == null && full.cover() != null) {
                try {
                    loadCover(catalog, full.cover(), info);
                } catch (IOException | RuntimeException ignored) {
                    // Optional cover art must not hide the rest of the metadata.
                }
            }
            activity.runOnUiThread(() -> {
                if (!pageIsCurrent(requestVersion)) return;
                activity.rememberDownloadedCatalogInfo(catalog.server(), full, info);
                renderDetails(catalog, full, info, false, scroll);
            });
        });
    }

    private void renderDetails(Catalog catalog, OpdsCatalog.Entry entry, BookDetails info,
                               boolean loading, ScrollView scroll) {
        int offset = scroll.getScrollY();
        String title = info.title.isBlank() ? bookTitle(entry) : info.title;
        LinearLayout rows = activity.bookInfoContent(title, info);
        Set<String> downloadedKeys = activity.downloadedCatalogKeys();
        if (activity.catalogBookLoading(catalog.server(), entry)) rows.addView(message("Скачивается…"));
        else for (OpdsCatalog.Link link : entry.downloads()) {
            if (activity.catalogBookDownloaded(catalog.server(), entry, link, downloadedKeys)) {
                addBookAction(rows, "Открыть " + format(link),
                        () -> activity.openDownloadedCatalogBook(catalog.server(), entry, link));
                if (!".zip".equals(OpdsCatalog.extension(link))) continue;
            }
            addBookAction(rows, "Скачать " + format(link),
                    () -> download(catalog, entry, link, null));
        }
        if (entry.downloads().isEmpty() && !loading) rows.addView(message("Нет файла в поддерживаемом формате."));
        scroll.removeAllViews();
        scroll.addView(rows);
        if (offset > 0) scroll.post(() -> scroll.scrollTo(0, offset));
        downloadIndicator = () -> renderDetails(catalog, entry, info, loading, scroll);
    }

    private void addBookAction(LinearLayout rows, String label, Runnable action) {
        var button = activity.button(label, action);
        button.setTextSize(15);
        rows.addView(button, new LinearLayout.LayoutParams(-1, activity.dp(48)));
    }
}

package com.animus.romshelf;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.ClipData;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.content.ActivityNotFoundException;
import android.text.InputType;
import java.text.SimpleDateFormat;
import java.util.Comparator;
import java.util.Date;
import java.util.TimeZone;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.content.Context;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.documentfile.provider.DocumentFile;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity {
    private static final int BACKGROUND = 0xff072b66;
    private static final int CARD = 0xff04439b;
    private static final int TEXT = Color.WHITE;
    private static final int GOLD = 0xfff9c34f;
    private static final int PICK_ROMS = 210, PICK_SHARED = 211, PICK_COVER = 213, EXPORT_SAVE = 214, IMPORT_SAVE = 215;
    private static final int PICK_COMPANION_STATUS = 220;
    private static final int PICK_PATCH_FILES = 221;
    private static final int PICK_ART_FOLDER = 216, PICK_ROM_FILES = 217, PICK_ART_FILES = 218;
    private static final int ART_ACTION_NONE = 0, ART_ACTION_IMPORT = 1, ART_ACTION_CHANGE_COVER = 2;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    private final List<Game> games = new ArrayList<>();
    private FileStore store;
    private CoverLoader covers;
    private SharedPreferences appPrefs;
    private GameLog gameLog;
    private List<org.json.JSONObject> gameLogRows = java.util.Collections.emptyList();
    private boolean gameLogUnavailable;
    private enum Sort {
        LAST_PLAYED("Last played"), MOST_PLAYED("Most played"), FAVORITES("Highest rated"),
        AZ("A–Z"), ZA("Z–A"), RELEASE("Latest release"),
        COMMUNITY("Community rating · Best to worst");
        final String label;
        Sort(String label) { this.label = label; }
    }
    private Sort sort = Sort.LAST_PLAYED;
    private Map<String, CommunityRatings.Review> communityRatings = Map.of();
    private RomUpdates updates;
    private long observedReleaseRevision;
    private final SharedPreferences.OnSharedPreferenceChangeListener releaseListener = (prefs, key) -> {
        if ("revision".equals(key) && !scanning.get()) refresh();
    };
    private Game chosenCoverGame;
    private int artActionAfterFolder = ART_ACTION_NONE;
    private boolean addRomsAfterFolderGrant;
    private boolean addPatchAfterFolderGrant;
    private boolean rescanAfterKirinSetup;
    private Game pendingSaveGame;
    private String pendingSaveSourceKey = FileStore.SHARED;
    private String pendingSaveDestinationKey = FileStore.SHARED;
    private LinearLayout grid;
    private TextView summary, folderStatus;
    private EditText search;

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        clearUnusedAiCredentials();
        clearLegacyLauncherChoices();
        store = new FileStore(this);
        covers = new CoverLoader(this);
        covers.clearRetiredFeatureState();
        appPrefs = getSharedPreferences("rom_shelf_launcher", MODE_PRIVATE);
        gameLog = new GameLog(this);
        updates = new RomUpdates(this);
        updates.prefs.registerOnSharedPreferenceChangeListener(releaseListener);
        try { sort = Sort.valueOf(appPrefs.getString("library_sort", Sort.LAST_PLAYED.name())); }
        catch (IllegalArgumentException ignored) { sort = Sort.LAST_PLAYED; }
        updates.schedule(false);
        migratePendingPizzaSession();
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        buildUi();
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        recordPendingPizzaSession();
        if (store != null && grid != null) {
            if (rescanAfterKirinSetup || games.isEmpty() || releaseChanged()) {
                rescanAfterKirinSetup = false;
                refresh();
            } else refreshSaveState();
        }
    }

    @Override protected void onDestroy() {
        updates.prefs.unregisterOnSharedPreferenceChangeListener(releaseListener);
        io.shutdown();
        super.onDestroy();
    }

    private boolean releaseChanged() {
        return observedReleaseRevision != updates.prefs.getLong("revision", 0);
    }

    private void migratePendingPizzaSession() {
        String oldGame = appPrefs.getString("pending_screenshot_game", "");
        long oldLaunchTime = appPrefs.getLong("pending_screenshot_after", 0);
        if (!oldGame.isEmpty() && oldLaunchTime > 0 && !appPrefs.contains("pending_pizza_game")) {
            appPrefs.edit().putString("pending_pizza_game", oldGame)
                .putLong("pending_pizza_launched_at", oldLaunchTime)
                .remove("pending_screenshot_game").remove("pending_screenshot_after")
                .remove("pending_pizza_session_recorded").apply();
        } else {
            appPrefs.edit().remove("pending_screenshot_game").remove("pending_screenshot_after")
                .remove("pending_pizza_session_recorded").apply();
        }
    }

    private void recordPendingPizzaSession() {
        if (appPrefs == null) return;
        String gameKey = appPrefs.getString("pending_pizza_game", "");
        long launchedAt = appPrefs.getLong("pending_pizza_launched_at", 0);
        if (gameKey.isEmpty() || launchedAt <= 0) return;
        long returnedAt = Math.max(System.currentTimeMillis(), launchedAt);
        appPrefs.edit().putLong(pizzaSessionKey(gameKey), returnedAt)
            .putLong(pizzaQuickStateKey(gameKey), returnedAt)
            .remove("pending_pizza_game").remove("pending_pizza_launched_at").apply();
        for (Game candidate : games) {
            if (candidate.key.equals(gameKey)) {
                candidate.pizzaSessionStamp = returnedAt;
                candidate.pizzaQuickStateStamp = returnedAt;
            }
        }
    }

    private void buildUi() {
        LinearLayout base = new LinearLayout(this);
        base.setOrientation(LinearLayout.VERTICAL);
        base.setPadding(dp(16), dp(14), dp(16), 0);
        base.setBackgroundColor(BACKGROUND);
        // Android 15+ enforces edge-to-edge for targetSdk 35. Keep the app's
        // controls out of the system bars so Settings and the bottom grid remain
        // reachable on current Pixel builds.
        base.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(dp(16), dp(14) + insets.getSystemWindowInsetTop(), dp(16),
                insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(base);
        base.requestApplyInsets();

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        base.addView(top, new LinearLayout.LayoutParams(-1, dp(48)));

        TextView brand = text("BLOCK Shelf", 25, GOLD, true);
        Typeface condensed = Typeface.create("sans-serif-condensed", Typeface.BOLD);
        brand.setTypeface(android.os.Build.VERSION.SDK_INT >= 28
            ? Typeface.create(condensed, 900, false) : condensed);
        brand.setLetterSpacing(0.025f);
        brand.setSingleLine(true);
        brand.setEllipsize(android.text.TextUtils.TruncateAt.END);
        top.addView(brand, new LinearLayout.LayoutParams(0, -2, 1));
        TextView sorter = pill(sortButtonLabel(), CARD, TEXT);
        sorter.setPadding(dp(10), dp(10), dp(10), dp(10));
        String[] labels = new String[Sort.values().length];
        for (Sort option : Sort.values()) labels[option.ordinal()] = option.label;
        sorter.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Sort library")
            .setSingleChoiceItems(labels, sort.ordinal(), (dialog, which) -> {
                Sort selection = Sort.values()[which];
                if (!appPrefs.edit().putString("library_sort", selection.name()).commit()) {
                    toast("Could not save the sort order");
                    return;
                }
                sort = selection;
                sorter.setText(sortButtonLabel());
                dialog.dismiss();
                render();
            }).show());
        top.addView(sorter);
        TextView settings = pill("⚙", CARD, TEXT);
        settings.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(-2, -2);
        settingsLp.leftMargin = dp(8);
        settings.setOnClickListener(v -> openSettings());
        TextView add = pill("+", GOLD, BACKGROUND);
        add.setContentDescription("Add ROMs or box art");
        add.setPadding(dp(13), dp(10), dp(13), dp(10));
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(-2, -2);
        addLp.leftMargin = dp(8);
        add.setOnClickListener(v -> showAddMenu(add));
        top.addView(add, addLp);
        top.addView(settings, settingsLp);

        summary = text("Choose your ROM folder to start", 13, TEXT, false);
        LinearLayout.LayoutParams summaryLp = new LinearLayout.LayoutParams(-1, -2);
        summaryLp.setMargins(0, dp(2), 0, dp(16));
        base.addView(summary, summaryLp);

        search = new EditText(this);
        search.setSingleLine(true);
        search.setTextColor(TEXT);
        search.setHintTextColor(TEXT);
        search.setHint("Search games");
        search.setTextSize(15);
        search.setPadding(dp(16), dp(10), dp(16), dp(10));
        search.setBackground(shape(CARD, dp(15)));
        base.addView(search, new LinearLayout.LayoutParams(-1, dp(48)));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) { render(); }
            public void afterTextChanged(Editable e) { }
        });

        folderStatus = text("ROMs · Shared saves", 12, TEXT, false);
        LinearLayout.LayoutParams folderLp = new LinearLayout.LayoutParams(-1, -2);
        folderLp.setMargins(0, dp(14), 0, dp(10));
        base.addView(folderStatus, folderLp);
        folderStatus.setOnClickListener(v -> openSettings());

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        base.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(0, 0, 0, dp(24));
        scroll.addView(grid, new ScrollView.LayoutParams(-1, -2));
    }

    private String sortButtonLabel() {
        return (sort == Sort.COMMUNITY ? "Community rating" : sort.label) + " ▾";
    }

    private void refresh() {
        if (!scanning.compareAndSet(false, true)) return;
        long releaseRevision = updates.prefs.getLong("revision", 0);
        if (summary != null) summary.setText("Preparing games, saves and covers…");
        io.execute(() -> {
            List<Game> found = null;
            String err = null;
            try {
                found = store.scan();
                for (Game game : found) migrateGamePreferences(game);
                refreshGameLog(found);
                covers.prepare(found);
            } catch (Exception e) {
                err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                failGameLog(e);
            }
            final List<Game> done = found;
            final String error = err;
            final var reviews = CommunityRatings.read();
            main.post(() -> {
                scanning.set(false);
                if (error != null) {
                    summary.setText("Could not scan: " + error);
                    toast("Check folder permissions in Folders");
                } else {
                    games.clear();
                    games.addAll(done);
                    communityRatings = reviews;
                    observedReleaseRevision = releaseRevision;
                    if (releaseChanged()) refresh();
                    else render();
                }
            });
        });
    }

    private void refreshSaveState() {
        if (!scanning.compareAndSet(false, true)) return;
        io.execute(() -> {
            String error = null;
            final boolean installsChanged = store.installReceiptsChanged();
            List<Game> rescanned = new ArrayList<>();
            try {
                if (!installsChanged) {
                    rescanned = store.refreshSaveState();
                    for (Game game : rescanned) migrateGamePreferences(game);
                    refreshGameLog(rescanned);
                }
            }
            catch (Exception e) {
                error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                failGameLog(e);
            }
            final String failure = error;
            final List<Game> updated = rescanned;
            final var reviews = CommunityRatings.read();
            main.post(() -> {
                scanning.set(false);
                if (failure != null) { summary.setText("Could not refresh saves: " + failure); return; }
                games.clear(); games.addAll(updated);
                communityRatings = reviews;
                if (installsChanged || releaseChanged()) refresh();
                else render();
            });
        });
    }

    private void migrateGamePreferences(Game game) {
        covers.migrateIdentity(game);
        game.pizzaSessionStamp = appPrefs.getLong(pizzaSessionKey(game.key), 0);
        game.pizzaQuickStateStamp = appPrefs.getLong(pizzaQuickStateKey(game.key), 0);
    }

    private String pizzaSessionKey(String gameKey) { return "pizza_session_" + gameKey; }
    private String pizzaQuickStateKey(String gameKey) { return "pizza_quickstate_estimate_" + gameKey; }

    private void clearLegacyLauncherChoices() {
        SharedPreferences preferences = getSharedPreferences("rom_shelf_launcher", MODE_PRIVATE);
        SharedPreferences.Editor edit = preferences.edit();
        for (String key : preferences.getAll().keySet()) {
            if (key.startsWith("game_launcher_")) edit.remove(key);
        }
        String selected = preferences.getString("default_launcher", "");
        boolean supported = false;
        for (String packageId : PACKAGES) if (packageId.equals(selected)) supported = true;
        if (!supported) edit.remove("default_launcher");
        edit.apply();
    }

    private void clearUnusedAiCredentials() {
        getSharedPreferences("chatgpt_connection", MODE_PRIVATE).edit().clear().apply();
        getSharedPreferences("rom_shelf_ai", MODE_PRIVATE).edit().clear().apply();
        try {
            java.security.KeyStore keys = java.security.KeyStore.getInstance("AndroidKeyStore");
            keys.load(null);
            if (keys.containsAlias("rom_shelf_chatgpt_oauth_v03")) keys.deleteEntry("rom_shelf_chatgpt_oauth_v03");
        } catch (Exception ignored) { }
    }

    private void render() {
        if (grid == null || store == null) return;
        if (scanning.get() && games.isEmpty() && store.getUri(FileStore.ROMS) != null) return;
        grid.removeAllViews();
        int cols = Math.max(2, Math.min(6, (int) (getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density / 168f)));
        int widthDp = (int) (getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density);
        int cardWidth = (widthDp - 48 - (cols - 1) * 12) / cols;
        String query = search == null ? "" : search.getText().toString().trim().toLowerCase(Locale.ROOT);
        int shown = 0, saved = 0;
        boolean savesLinked = store.sharedSaveScanAvailable();
        List<Game> ordered = new ArrayList<>(games);
        Comparator<Game> titleOrder = Comparator.comparing(g -> g.title, String.CASE_INSENSITIVE_ORDER);
        Comparator<Game> order = switch (sort) {
            case LAST_PLAYED -> Comparator.comparingLong(Game::lastPlayedEstimate).reversed();
            case MOST_PLAYED -> Comparator.comparingLong(this::playCount).reversed();
            case FAVORITES -> Comparator.comparingInt(this::rating).reversed()
                .thenComparing(Comparator.comparingLong(Game::lastPlayedEstimate).reversed());
            case AZ -> titleOrder;
            case ZA -> titleOrder.reversed();
            case RELEASE -> Comparator.comparingLong(updates::releaseDate).reversed();
            case COMMUNITY -> Comparator.comparingInt(this::communityStars).reversed();
        };
        ordered.sort(order.thenComparing(titleOrder).thenComparing(g -> g.uriKey));
        LinearLayout row = null;
        for (Game g : ordered) {
            if ("SAVED".equals(g.saveStatus())) saved++;
            if (!g.title.toLowerCase(Locale.ROOT).contains(query) && !g.stem.toLowerCase(Locale.ROOT).contains(query)) continue;
            if (shown % cols == 0) row = addShelf();
            addGameCard(row, g, cardWidth, shown % cols, savesLinked);
            shown++;
        }
        if (row != null && shown % cols != 0) {
            for (int column = shown % cols; column < cols; column++) {
                View gap = new View(this);
                gap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.addView(gap, shelfSlot(column));
            }
        }
        folderStatus.setText((store.getUri(FileStore.ROMS) != null && !savesLinked
            ? "Link your shared save folder · " : "") + "Tap to play · Hold to edit");
        if (games.isEmpty() && store.getUri(FileStore.ROMS) == null) {
            summary.setText("Choose a ROM folder to build your library");
            TextView select = pill("Choose ROM folder", GOLD, BACKGROUND);
            select.setOnClickListener(v -> pickFolder(PICK_ROMS));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.topMargin = dp(20);
            grid.addView(select, lp);
        } else {
            summary.setText(games.size() + " games · " + saved + " with saves" +
                (store.duplicateCount() > 0 ? " · " + store.duplicateCount() + " duplicate" + (store.duplicateCount() == 1 ? "" : "s") + " hidden" : ""));
            if (shown == 0) {
                TextView empty = text(games.isEmpty() ? "No .gba or .zip games found" : "No games match your search", 15, TEXT, false);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(20);
                grid.addView(empty, lp);
            }
        }
    }

    private String mark(String key) { return store.getUri(key) == null ? "○" : "●"; }

    private LinearLayout addShelf() {
        LinearLayout shelf = new LinearLayout(this);
        shelf.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams shelfLp = new LinearLayout.LayoutParams(-1, -2);
        shelfLp.bottomMargin = dp(19);
        grid.addView(shelf, shelfLp);

        LinearLayout boxes = new LinearLayout(this);
        boxes.setOrientation(LinearLayout.HORIZONTAL);
        boxes.setGravity(Gravity.BOTTOM);
        boxes.setPadding(dp(8), dp(10), dp(8), 0);
        GradientDrawable recess = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {CARD, BACKGROUND});
        recess.setCornerRadii(new float[] {dp(9), dp(9), dp(9), dp(9), 0, 0, 0, 0});
        boxes.setBackground(recess);
        shelf.addView(boxes, new LinearLayout.LayoutParams(-1, -2));

        View ledge = new View(this);
        GradientDrawable whiteLedge = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {Color.WHITE, 0xfff7f9fd, 0xffdce5f3});
        whiteLedge.setCornerRadii(new float[] {0, 0, 0, 0, dp(4), dp(4), dp(4), dp(4)});
        whiteLedge.setStroke(dp(1), 0xffe2e9f5);
        ledge.setBackground(whiteLedge);
        ledge.setElevation(dp(3));
        shelf.addView(ledge, new LinearLayout.LayoutParams(-1, dp(13)));
        return boxes;
    }

    private LinearLayout.LayoutParams shelfSlot(int column) {
        LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(0, -2, 1);
        slot.setMarginStart(column == 0 ? 0 : dp(12));
        return slot;
    }

    private void addGameCard(LinearLayout shelf, Game game, int widthDp, int column, boolean savesLinked) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable caseJacket = shape(CARD, dp(6));
        caseJacket.setStroke(dp(1), GOLD);
        tile.setBackground(caseJacket);
        tile.setPadding(dp(8), dp(3), dp(3), dp(3));
        tile.setClipToOutline(true);
        tile.setElevation(dp(2));
        tile.setOnClickListener(v -> launchGame(game));
        tile.setOnLongClickListener(v -> { openGame(game); return true; });
        int width = dp(widthDp);
        int coverHeight = Math.max(dp(104), (int) ((width - dp(11)) * 1.22f));
        FrameLayout art = new FrameLayout(this);
        GradientDrawable coverInsert = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
            new int[] {CARD, BACKGROUND});
        coverInsert.setCornerRadius(dp(3));
        art.setBackground(coverInsert);
        art.setClipToOutline(true);
        tile.addView(art, new LinearLayout.LayoutParams(-1, coverHeight));

        TextView placeholder = text(game.title, 16, TEXT, true);
        placeholder.setGravity(Gravity.CENTER);
        placeholder.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        placeholder.setPadding(dp(10), dp(18), dp(10), dp(18));
        placeholder.setMaxLines(3);
        placeholder.setEllipsize(android.text.TextUtils.TruncateAt.END);
        placeholder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        art.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));

        ImageView image = new ImageView(this);
        image.setScaleType(game.kirin == null ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        image.setContentDescription("Cover art for " + game.title);
        art.addView(image, new FrameLayout.LayoutParams(-1, -1));
        covers.show(game, image);
        if (image.getDrawable() != null) placeholder.setVisibility(View.GONE);

        String saveLabel = game.saveStatus();
        if (game.kirin == null && !"SAVED".equals(saveLabel) && !savesLinked) saveLabel = "";
        TextView badge = text(saveLabel, 9, ("SAVED".equals(saveLabel)) ? BACKGROUND : TEXT, true);
        badge.setPadding(dp(7), dp(4), dp(7), dp(4));
        badge.setBackground(shape(("SAVED".equals(saveLabel)) ? GOLD : BACKGROUND, dp(7)));
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
        badgeLp.setMargins(dp(7), dp(8), dp(7), 0);
        if (!saveLabel.isEmpty()) art.addView(badge, badgeLp);
        int rating = rating(game);
        if (rating > 0) addCoverBadge(art, RATING_ICONS[rating], RATING_LABELS[rating], Gravity.TOP | Gravity.START);
        if (game.newVersion) addCoverBadge(art, "🆕", "New version",
            Gravity.BOTTOM | Gravity.START);

        LinearLayout textBox = new LinearLayout(this);
        textBox.setOrientation(LinearLayout.VERTICAL);
        textBox.setBackgroundColor(TEXT);
        textBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        tile.addView(textBox, new LinearLayout.LayoutParams(-1, dp(126)));
        int community = communityStars(game);
        TextView stars = text(community == 0 ? "Unranked" :
            "★".repeat(community) + "☆".repeat(5 - community), 13,
            CARD, true);
        stars.setContentDescription(community == 0 ? "Community rating, unranked" :
            "Community rating, " + community + " out of 5");
        stars.setPadding(0, 0, 0, dp(5));
        stars.setOnClickListener(v -> showCommunityRating(game));
        textBox.addView(stars);
        TextView title = text(game.title, 13, BACKGROUND, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        textBox.addView(title);
        String installedVersion = updates.displayInstalled(game).optString("version", game.version);
        if (game.kirin != null && !installedVersion.equals("Kirin")) installedVersion = "Kirin · " + installedVersion;
        TextView version = text(installedVersion, 11, CARD, false);
        version.setMaxLines(1);
        version.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(-1, -2);
        vLp.setMargins(0, dp(4), 0, 0);
        textBox.addView(version, vLp);
        TextView recent = text(game.lastPlayedEstimate() > 0 ? activityDate(game) :
            (("SAVED".equals(game.saveStatus())) ? "Save date unknown" : "No activity found"), 10, CARD, false);
        recent.setMaxLines(2);
        recent.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams recentLp = new LinearLayout.LayoutParams(-1, -2);
        recentLp.topMargin = dp(5);
        textBox.addView(recent, recentLp);
        shelf.addView(tile, shelfSlot(column));
    }

    private int communityStars(Game game) {
        CommunityRatings.Review review = communityRatings.get(CommunityRatings.key(game));
        return review == null ? 0 : review.stars();
    }

    private void showCommunityRating(Game game) {
        CommunityRatings.Review review = communityRatings.get(CommunityRatings.key(game));
        String details = review == null ? "No community review for this release yet." :
            (review.stars() == 0 ? "Unranked" : review.stars() + " of 5 stars") +
            (review.version().isEmpty() ? "" : " · v" + review.version()) +
            "\n\n" + review.summary() + "\n\nChecked " + review.checked() + review.sources();
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(game.title + " · Community review")
            .setMessage(details).setPositiveButton("Done", null).show();
        TextView message = dialog.findViewById(android.R.id.message);
        if (message != null && android.text.util.Linkify.addLinks(message, android.text.util.Linkify.WEB_URLS)) {
            message.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        }
    }

    private void addCoverBadge(FrameLayout art, String label, String description, int gravity) {
        TextView badge = text(label, 17, Color.WHITE, false);
        badge.setContentDescription(description);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(-2, -2, gravity);
        params.setMargins(dp(7), dp(8), dp(7), dp(8));
        art.addView(badge, params);
    }

    private static final String[] RATING_ICONS = {"", "😡", "👎", "👌", "👍", "❤️"};
    private static final String[] RATING_LABELS = {"Unrated", "Worst", "Dislike", "OK", "Like", "Love"};

    private int rating(Game game) {
        int stored = appPrefs.getInt("rating_" + game.familyKey(), -1);
        if (stored >= 0 && stored < RATING_ICONS.length) return stored;
        if (appPrefs.getBoolean("favorite_" + game.key, false)) return 5;
        for (String legacy : game.legacyKeys) if (appPrefs.getBoolean("favorite_" + legacy, false)) return 5;
        return 0;
    }

    private void chooseRating(Game game) {
        String[] choices = new String[RATING_ICONS.length];
        for (int i = 0; i < choices.length - 1; i++) {
            int rank = choices.length - 1 - i;
            choices[i] = RATING_ICONS[rank] + "  " + RATING_LABELS[rank];
        }
        choices[choices.length - 1] = "Clear rating";
        new AlertDialog.Builder(this).setTitle("Rating")
            .setSingleChoiceItems(choices, choices.length - 1 - rating(game), (dialog, selection) -> {
                appPrefs.edit().putInt("rating_" + game.familyKey(), choices.length - 1 - selection).apply();
                dialog.dismiss();
                render();
                List<Game> current = new ArrayList<>(games);
                io.execute(() -> refreshGameLog(current));
            }).setNegativeButton("Cancel", null).show();
    }
    private long playCount(Game game) { return appPrefs.getLong("launch_count_" + game.key, 0); }

    private String activityDate(Game game) {
        long millis = game.lastPlayedEstimate();
        String source = game.activitySource();
        return easternDateFormat("'" + source + "' MMM d, yyyy · h:mm a z").format(new Date(millis));
    }
    private String fullDate(long millis) {
        return millis <= 0 ? "Unknown (folder did not provide timestamp)" :
            easternDateFormat("MMM d, yyyy h:mm a z").format(new Date(millis));
    }
    private SimpleDateFormat easternDateFormat(String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("America/New_York"));
        return format;
    }

    private static final String[] EMULATORS = {"Pizza Boy GBA Pro", "Pizza Boy GBA", "Pizza Boy GBA Free"};
    private static final String[] PACKAGES = {"it.dbtecno.pizzaboygbapro", "it.dbtecno.pizzaboygba", "it.dbtecno.pizzaboygbafree"};

    private String launcherFor(Game game) {
        return resolvedDefaultLauncher();
    }
    private String resolvedDefaultLauncher() {
        String current = appPrefs.getString("default_launcher", "");
        if (isEmulatorInstalled(current)) return current;
        // Old installs can retain a package choice that is no longer installed.
        // Pick the first installed supported emulator (Pizza Boy Pro has priority)
        // and persist it so the next launch uses the same working route.
        for (String candidate : PACKAGES) {
            if (isEmulatorInstalled(candidate)) {
                appPrefs.edit().putString("default_launcher", candidate).apply();
                return candidate;
            }
        }
        return "";
    }
    private boolean isEmulatorInstalled(String packageId) {
        if (packageId == null || packageId.isEmpty()) return false;
        boolean supported = false;
        for (String candidate : PACKAGES) if (candidate.equals(packageId)) { supported = true; break; }
        if (!supported) return false;
        try {
            getPackageManager().getApplicationInfo(packageId, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { return false; }
    }
    private List<Integer> installedEmulatorIndexes() {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < PACKAGES.length; i++) if (isEmulatorInstalled(PACKAGES[i])) indexes.add(i);
        return indexes;
    }
    private String launcherLabel(String packageId) {
        for (int i=0;i<PACKAGES.length;i++) if (PACKAGES[i].equals(packageId)) return EMULATORS[i];
        return "Pizza Boy";
    }
    private void chooseEmulator(Game game, boolean launchAfterSelection) {
        String current = game == null ? resolvedDefaultLauncher() : launcherFor(game);
        List<Integer> installed = installedEmulatorIndexes();
        if (installed.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("No supported emulator found")
                .setMessage("Install Pizza Boy GBA, then choose the installed Pizza Boy version here.")
                .setPositiveButton("OK", null).show();
            return;
        }
        String[] labels = new String[installed.size()];
        int selected = -1;
        for (int row = 0; row < installed.size(); row++) {
            int index = installed.get(row);
            labels[row] = EMULATORS[index];
            if (PACKAGES[index].equals(current)) selected = row;
        }
        new AlertDialog.Builder(this)
            .setTitle("Pizza Boy version")
            .setSingleChoiceItems(labels, selected, (dialog, row) -> {
                String pkg = PACKAGES[installed.get(row)];
                appPrefs.edit().putString("default_launcher",pkg).apply();
                dialog.dismiss();
                if (launchAfterSelection && game != null) launchGame(game);
                else toast("Pizza Boy version: " + launcherLabel(pkg));
            }).setNegativeButton("Cancel", null).show();
    }
    private void launchGame(Game game) {
        if (game.kirin != null) {
            try {
                KirinUpdate.recover(game.kirin);
                if (!game.kirin.executable.isFile()) throw new java.io.IOException("Game folder unavailable");
                startActivity(game.kirin.launchIntent(getPackageManager()));
                appPrefs.edit().putLong("launch_count_" + game.key, playCount(game) + 1).apply();
            } catch (ActivityNotFoundException | SecurityException | java.io.IOException error) {
                toast("Could not open this game in Kirin");
            }
            return;
        }
        String pkg = launcherFor(game);
        if (pkg.isEmpty()) { chooseEmulator(game, true); return; }
        launchRomIntent(game, pkg);
    }
    private void launchRomIntent(Game game, String pkg) {
        Uri rom = game.rom.getUri();
        try {
            // Pizza Boy Pro's exported MainActivity does not declare a data/MIME
            // filter, so address its ROM-loading entry point explicitly.
            String[] mimeTypes = {"application/octet-stream", "application/x-gba-rom", "application/zip", "*/*"};
            Exception lastFailure = null;
            for (String mime : mimeTypes) {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(rom, mime);
                intent.setPackage(pkg);
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                intent.setClipData(ClipData.newRawUri("GBA ROM", rom));
                if ("it.dbtecno.pizzaboygbapro".equals(pkg)) {
                    intent.setClassName(pkg, pkg + ".MainActivity");
                }
                try {
                    appPrefs.edit().putString("pending_pizza_game", game.key)
                        .putLong("pending_pizza_launched_at", System.currentTimeMillis()).apply();
                    startActivity(intent);
                    appPrefs.edit().putLong("launch_count_" + game.key, playCount(game) + 1).apply();
                    return;
                } catch (ActivityNotFoundException e) {
                    clearPendingPizzaSession();
                    lastFailure = e;
                }
            }
            if (lastFailure != null) throw lastFailure;
        } catch (Exception e) {
            clearPendingPizzaSession();
            // Android emulators do not all expose compatible external-ROM VIEW activities.
            new AlertDialog.Builder(this).setTitle("Could not launch ROM")
                .setMessage(launcherLabel(pkg) + " did not accept the external ROM intent. Install/check that emulator or choose a different one. If it opens but doesn't load, import the game through the emulator first. Your ROM and save are unchanged.")
                .setNegativeButton("Cancel",null)
                .setPositiveButton("Change emulator",(d,w)->chooseEmulator(game,true)).show();
        }
    }
    private void clearPendingPizzaSession() {
        if (appPrefs != null) appPrefs.edit().remove("pending_pizza_game").remove("pending_pizza_launched_at")
            .remove("pending_screenshot_game").remove("pending_screenshot_after")
            .remove("pending_pizza_session_recorded").apply();
    }
    private void openGame(Game game) {
        List<String> choices = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        addAction(choices, actions, "Play with " + (game.kirin != null ? "Kirin" : launcherLabel(launcherFor(game))), () -> launchGame(game));
        addAction(choices, actions, "Rating" + (rating(game) == 0 ? "" : " · " + RATING_ICONS[rating(game)]),
            () -> chooseRating(game));
        addAction(choices, actions, "Personal notes", () -> editNotes(game));
        addAction(choices, actions, "Read Review", () -> showCommunityRating(game));
        addAction(choices, actions, "Game Log", this::openGameLog);
        addAction(choices, actions, game.newVersion ? "Release notes · New release" : "Release notes",
            () -> showReleaseNotes(game));
        addAction(choices, actions, "Release source", () -> editReleaseSource(game));
        if (game.kirin == null && game.sharedSave != null)
            addAction(choices, actions, "Export shared battery save (.sav)", () -> exportSave(game, FileStore.SHARED));
        if (game.kirin == null && store.getUri(FileStore.SHARED) != null)
            addAction(choices, actions, "Import .sav into shared folder", () -> confirmImport(game, FileStore.SHARED));
        if (game.kirin == null && store.newestBackup(game, FileStore.SHARED) != null)
            addAction(choices, actions, "Restore shared save backup", () -> confirmRestore(game, FileStore.SHARED));
        addAction(choices, actions, "Edit game name", () -> editDisplayTitle(game));
        addAction(choices, actions, "Change box art", () -> chooseCover(game));
        addAction(choices, actions, "Remove custom cover", () -> { covers.removeCustom(game); render(); });
        if (game.kirin != null) addAction(choices, actions, "Game details", () -> new AlertDialog.Builder(this)
            .setTitle(game.title)
            .setMessage("Kirin game folder\n" + game.kirin.folder +
                "\n\nLatest Kirin save\n" + (game.sharedSave == null ? "None found" : fullDate(game.sharedStamp)))
            .setPositiveButton("Close", null).show());
        else addAction(choices, actions, "Save and ROM details", () -> new AlertDialog.Builder(this)
            .setTitle(game.title)
            .setMessage("ROM: " + game.fileName + "\nVersion: " + updates.displayInstalled(game).optString("version", game.version) +
                "\nSave: " + (game.sharedSave == null ? "No .sav found" : game.sharedSave.getName() + " (" + game.sharedSave.length() + " bytes)") +
                "\nMost recent activity (" + game.activitySource() + "): " + fullDate(game.lastPlayedEstimate()) +
                "\nShared battery save: " + (game.sharedSave == null ? "Not found" : fullDate(game.sharedStamp)) +
                "\nPizza quickstate activity estimate: " + (game.pizzaQuickStateStamp > 0 ? fullDate(game.pizzaQuickStateStamp) : "No BLOCK Shelf session recorded") +
                "\nPizza session returned: " + (game.pizzaSessionStamp > 0 ? fullDate(game.pizzaSessionStamp) : "No BLOCK Shelf session recorded") +
                "\nSelected emulator: " + launcherLabel(launcherFor(game)) +
                "\n\nRecent uses the newest known marker: the shared battery .sav time or the Pizza quickstate activity estimate recorded when you return to BLOCK Shelf. Keep Auto Load Stat and Auto Save Stat enabled with slot 1 selected in Pizza Boy. Android blocks BLOCK Shelf from reading Pizza's private .stat timestamp, so the quickstate time is the session-return time, not a direct state-file timestamp. Pizza manages the actual state file; duplicate ROMs are hidden, not deleted.")
            .setPositiveButton("Close", null).show());
        new AlertDialog.Builder(this).setTitle(game.title)
            .setItems(choices.toArray(new String[0]), (d, i) -> actions.get(i).run()).show();
    }
    private void editNotes(Game game) {
        String key = "personal_notes_" + game.key;
        String existing = appPrefs.getString(key, "");
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE |
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setGravity(Gravity.TOP);
        input.setMinLines(4);
        input.setMaxLines(10);
        input.setText(existing);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle(game.title + " · Personal notes")
            .setView(input).setNegativeButton("Cancel", null).setPositiveButton("Save", (d, w) -> {
                String notes = input.getText().toString();
                if (notes.trim().isEmpty()) appPrefs.edit().remove(key).apply();
                else appPrefs.edit().putString(key, notes).apply();
            });
        if (!existing.isEmpty()) dialog.setNeutralButton("Delete", (d, w) -> new AlertDialog.Builder(this)
            .setTitle("Delete personal notes?").setNegativeButton("Cancel", null)
            .setPositiveButton("Delete", (confirm, button) -> appPrefs.edit().remove(key).apply()).show());
        dialog.show();
        input.requestFocus();
    }

    private void showReleaseNotes(Game game) {
        org.json.JSONObject release = updates.displayInstalled(game);
        String version = release.optString("version", game.version);
        long date = release.optLong("date");
        String notes = release.optString("notes", "No verified notes for this installed version.");
        String message = (date > 0 ? fullDate(date) + "\n\n" : "") + notes;
        if (game.newVersion) message += "\n\n🆕 Stays marked until this version records a new in-game save.";
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
            .setTitle(game.title + " · Installed " + version)
            .setMessage(message).setPositiveButton("Close", null);
        Uri source = Uri.parse(release.optString("sourceUrl", updates.publisher(game)));
        if ("https".equals(source.getScheme()) && source.getHost() != null) {
            dialog.setNeutralButton("Source", (d, w) -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, source)); }
                catch (ActivityNotFoundException error) { toast("No browser available"); }
            });
        }
        dialog.show();
    }

    private void editReleaseSource(Game game) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setHint("HTTPS release manifest");
        input.setText(updates.source(game));
        String publisher = updates.publisher(game);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(game.title + " · Release source")
            .setMessage("Use a trusted publisher or curated release manifest for this exact game. " +
                "Clear the URL to disable installation for this game.\n\n" + updates.publisherStatus(game) +
                (publisher.isEmpty() ? "" : "\n\nPublisher page\n" + publisher) + (game.kirin != null ? "" : "\n\nCurrent ROM SHA-256\n" +
                (game.fingerprint == null ? "Unavailable" : game.fingerprint)))
            .setView(input).setNegativeButton("Cancel", null).setPositiveButton("Save", null);
        if (!publisher.isEmpty()) builder.setNeutralButton("Open publisher", (d, w) -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(publisher))); }
            catch (ActivityNotFoundException error) { toast("No browser available"); }
        });
        AlertDialog dialog = builder.create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                updates.setSource(game, input.getText().toString().trim());
                dialog.dismiss();
                if (!updates.source(game).isEmpty()) openUpdateSettings();
            } catch (java.io.IOException error) {
                input.setError("Enter a valid HTTPS URL");
            }
        }));
        dialog.show();
        input.requestFocus();
    }

    private void openUpdateSettings() {
        long linked = games.stream().filter(game -> !updates.source(game).isEmpty()).count();
        long monitored = games.stream().filter(updates::monitorsPublisher).count();
        String permissions = RomUpdates.canInstall() ? "ROM installation enabled" : "Storage access required to install";
        String retry = updates.publisherRetryStatus();
        new AlertDialog.Builder(this).setTitle("ROM updates")
            .setMessage(monitored + " games with publisher monitoring · " + linked + " installation feeds\n" + permissions + "\nWeekly on unmetered networks\n\n" +
                updates.prefs.getString("status", "No check has run yet") + (retry.isEmpty() ? "" : "\n" + retry))
            .setNegativeButton("Close", null)
            .setNeutralButton("Permissions", (d, w) -> updatePermissions())
            .setPositiveButton("Check now", (d, w) -> {
                toast(updates.schedule(true) ? "ROM check queued" : "Could not queue ROM check");
            }).show();
    }

    private void updatePermissions() {
        if (!RomUpdates.canInstall() && android.os.Build.VERSION.SDK_INT >= 30) {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName())));
        } else if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 219);
        } else {
            startActivity(new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName()));
        }
    }

    private void addAction(List<String> labels, List<Runnable> actions, String title, Runnable action) {
        labels.add(title); actions.add(action);
    }
    private void exportSave(Game game) {
        exportSave(game, FileStore.SHARED);
    }
    private void exportSave(Game game, String sourceKey) {
        pendingSaveGame = game;
        pendingSaveSourceKey = sourceKey;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.setType("application/octet-stream");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_TITLE, game.nameForSave());
        startActivityForResult(intent, EXPORT_SAVE);
    }
    private void confirmImport(Game game, String destinationKey) {
        io.execute(() -> {
            boolean existing;
            try { existing = store.findExactSave(game, destinationKey) != null; }
            catch (Exception e) { main.post(() -> toast(e.getMessage())); return; }
            main.post(() -> new AlertDialog.Builder(this)
                .setTitle(existing ? "Replace existing save?" : "Import .sav file?")
                .setMessage("Choose a compatible .sav file for " + game.title + "." +
                    (existing ? " Close the emulator before replacing the save. The existing save will be backed up first." : "") +
                    " Destination: " + folderLabel(destinationKey) + "." +
                    "\n\nSave states are emulator-specific and cannot be transferred this way.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose .sav", (d,w) -> {
                    pendingSaveGame = game;
                    pendingSaveDestinationKey = destinationKey;
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.setType("*/*"); intent.addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(intent, IMPORT_SAVE);
                }).show());
        });
    }
    private void confirmRestore(Game game, String destinationKey) {
        new AlertDialog.Builder(this).setTitle("Restore previous save?")
            .setMessage("Restore the latest backup for " + game.title + " to " + folderLabel(destinationKey) + "? Close the emulator before restoring. The current save will be backed up first.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore", (d,w) -> work(() -> store.restore(game, destinationKey))).show();
    }
    private interface Work { String execute() throws Exception; }
    private void work(Work op) {
        io.execute(() -> {
            String result;
            try { result = op.execute(); }
            catch (Exception e) { result = "Save operation failed: " + e.getMessage(); }
            final String msg=result;
            main.post(() -> { toast(msg); refreshSaveState(); });
        });
    }

    private String folderLabel(String key) {
        return "John GBA / Pizza Boy shared saves";
    }

    private void editDisplayTitle(Game g) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setText(g.title);
        new AlertDialog.Builder(this).setTitle("Display title (ROM stays unchanged)")
            .setView(edit).setNegativeButton("Cancel", null)
            .setPositiveButton("Save", (d,w) -> {
                String name = edit.getText().toString().trim();
                if (name.length() < 2 || name.length() > 90) { toast("Enter a title (2–90 characters)"); return; }
                store.setMetadata(g, name, g.version);
                covers.invalidate(g);
                refresh();
            }).show();
    }

    private void refreshGameLog(List<Game> current) {
        try {
            List<org.json.JSONObject> rows = gameLog.update(current, store.gameLogCandidates(), appPrefs, this::rating);
            main.post(() -> {
                gameLogRows = rows;
                gameLogUnavailable = false;
            });
        } catch (java.io.IOException | org.json.JSONException | SecurityException failure) {
            failGameLog(failure);
        }
    }

    private void failGameLog(Exception failure) {
        try { gameLog.invalidateExport(); }
        catch (java.io.IOException | SecurityException exportFailure) {
            failure.addSuppressed(exportFailure);
        }
        android.util.Log.w("RomShelf", "Could not refresh Game Log", failure);
        main.post(() -> gameLogUnavailable = true);
    }

    private void openGameLog() {
        List<org.json.JSONObject> rows = gameLogRows;
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("Game Log");
        if (gameLogUnavailable) {
            dialog.setMessage("The Game Log is unavailable. Rescan the collection to try again.");
        } else if (rows.isEmpty()) {
            dialog.setMessage(scanning.get() ? "The library is still being scanned." : "No games have been logged yet.");
        } else {
            String[] labels = new String[rows.size()];
            for (int i = 0; i < rows.size(); i++) {
                org.json.JSONObject row = rows.get(i);
                labels[i] = row.optString("title", row.optString("name")) + "\n" +
                    gameLogRating(row) + " · " + gameLogStatus(row);
            }
            dialog.setItems(labels, (d, which) -> showGameLogEntry(rows.get(which)));
        }
        dialog.setNegativeButton("Close", null).show();
    }

    private String gameLogRating(org.json.JSONObject row) {
        int rating = row.optInt("rating", -1);
        if (rating < 0) return "Rating unavailable";
        return rating > 0 && rating < RATING_LABELS.length
            ? RATING_ICONS[rating] + " " + RATING_LABELS[rating] : RATING_LABELS[0];
    }

    private String gameLogStatus(org.json.JSONObject row) {
        return switch (row.optString("status")) {
            case "active" -> row.optBoolean("visible") ? "On shelf" : "Hidden duplicate";
            case "removed" -> "Removed · Avoid re-download";
            default -> "Historical";
        };
    }

    private void showGameLogEntry(org.json.JSONObject row) {
        String title = row.optString("title", row.optString("name"));
        String name = row.optString("name");
        String platform = row.optString("platform").equals("kirin") ? "Kirin" : "GBA";
        StringBuilder details = new StringBuilder(gameLogRating(row)).append(" · ").append(gameLogStatus(row))
            .append("\n").append(platform).append(" · ").append(name);
        org.json.JSONArray sources = row.optJSONArray("sources");
        if (sources != null && sources.length() > 0) {
            details.append("\n\nRecorded in");
            for (int i = 0; i < sources.length(); i++) details.append("\n").append(sources.optString(i));
        }
        new AlertDialog.Builder(this).setTitle(title).setMessage(details)
            .setNeutralButton("Back to Game Log", (dialog, which) -> openGameLog())
            .setPositiveButton("Close", null).show();
    }

    private void openSettings() {
        String[] options = {
            "ROM folder " + mark(FileStore.ROMS),
            "John GBA / Pizza Boy shared saves " + mark(FileStore.SHARED),
            "Box art folder · " + covers.artworkFolderName(),
            "Add box art images",
            "Pizza Boy version: " + launcherLabel(resolvedDefaultLauncher()),
            "Rescan collection",
            "ROM updates",
            "Game Log",
            "Configuration",
            "BLOCK Shelf help"
        };
        new AlertDialog.Builder(this).setTitle("BLOCK Shelf settings")
            .setItems(options, (d,which) -> {
                if (which == 0) pickFolder(PICK_ROMS);
                else if (which == 1) pickFolder(PICK_SHARED);
                else if (which == 2) requestArtworkFolder(ART_ACTION_NONE);
                else if (which == 3) addArtworkFiles();
                else if (which == 4) chooseEmulator(null,false);
                else if (which == 5) refresh();
                else if (which == 6) openUpdateSettings();
                else if (which == 7) openGameLog();
                else if (which == 8) openConfiguration();
                else showHelp();
            }).setNegativeButton("Close",null).show();
    }

    private void openConfiguration() {
        SharedPreferences config = getSharedPreferences("companion_status", MODE_PRIVATE);
        String status = config.getString("last_status", "No companion report imported.");
        new AlertDialog.Builder(this).setTitle("Configuration")
            .setMessage("The desktop companion is optional. Set up CLI sign-in or an API key on your computer, then import its status report.\n\nLast imported status: " + status)
            .setPositiveButton("Import status", (dialog, which) -> {
                Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
                try { startActivityForResult(picker, PICK_COMPANION_STATUS); }
                catch (ActivityNotFoundException e) { toast("Document picker unavailable"); }
            })
            .setNeutralButton("Clear status", (dialog, which) -> {
                config.edit().remove("last_status").apply();
                openConfiguration();
            })
            .setNegativeButton("Close", null).show();
    }

    private void importCompanionStatus(Uri uri) {
        if (uri == null) return;
        io.execute(() -> {
            try (java.io.InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new java.io.IOException("Unreadable report");
                String status = CompanionStatus.read(input);
                main.post(() -> {
                    getSharedPreferences("companion_status", MODE_PRIVATE).edit()
                        .putString("last_status", status).apply();
                    openConfiguration();
                });
            } catch (java.io.IOException | org.json.JSONException | SecurityException error) {
                main.post(() -> toast("Could not read companion status"));
            }
        });
    }

    private void showAddMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, "Add ROMs and optional .sav files");
        menu.getMenu().add(0, 2, 1, "Add box art images");
        menu.getMenu().add(0, 3, 4, "Rescan Shelf");
        menu.getMenu().add(0, 4, 2, "Add a Kirin game");
        menu.getMenu().add(0, 5, 3, "Patch a game (.bps)");
        menu.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) { startAddRoms(); return true; }
            if (item.getItemId() == 2) { addArtworkFiles(); return true; }
            if (item.getItemId() == 3) { refresh(); return true; }
            if (item.getItemId() == 4) { openKirinIntake(); return true; }
            if (item.getItemId() == 5) { startPatchIntake(); return true; }
            return false;
        });
        menu.show();
    }

    private void openKirinIntake() {
        Intent kirin = getPackageManager().getLaunchIntentForPackage(KirinLibrary.PACKAGE);
        AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("Add a Kirin game")
            .setMessage("Extract the game to your own folder in shared storage. In Kirin, add the game by selecting its executable and cover. Return to BLOCK Shelf to scan for the new entry.")
            .setNegativeButton("Close", null);
        if (kirin == null) {
            dialog.setMessage("Install Kirin to register an extracted RPG Maker game. Your GBA library is available without Kirin.");
        } else if (!RomUpdates.canInstall()) {
            dialog.setMessage("Grant shared storage access so BLOCK Shelf can read Kirin’s registered games after setup.")
                .setPositiveButton("Storage access", (ignored, which) -> updatePermissions());
        } else {
            dialog.setPositiveButton("Open Kirin", (ignored, which) -> {
                try {
                    rescanAfterKirinSetup = true;
                    startActivity(kirin);
                } catch (ActivityNotFoundException | SecurityException error) {
                    rescanAfterKirinSetup = false;
                    toast("Kirin could not open");
                }
            });
        }
        dialog.show();
    }

    private void startAddRoms() {
        if (scanning.get()) { toast("Wait for the current Shelf scan to finish"); return; }
        if (store.getUri(FileStore.ROMS) == null) {
            addRomsAfterFolderGrant = true;
            new AlertDialog.Builder(this).setTitle("Choose your Shelf folder")
                .setMessage("BLOCK Shelf copies selected .gba/.zip files into this folder. Original files stay where they are.")
                .setNegativeButton("Cancel", (d,w) -> addRomsAfterFolderGrant = false)
                .setPositiveButton("Choose folder", (d,w) -> pickFolder(PICK_ROMS)).show();
            return;
        }
        if (resolvedDefaultLauncher().isEmpty()) {
            new AlertDialog.Builder(this).setTitle("Pizza Boy is not installed")
                .setMessage("Install Pizza Boy GBA to launch games from the Shelf. You can still add ROM files now.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", (d,w) -> maybeChooseSaveFolderBeforeAdd()).show();
            return;
        }
        maybeChooseSaveFolderBeforeAdd();
    }

    private void maybeChooseSaveFolderBeforeAdd() {
        if (store.getUri(FileStore.SHARED) != null) { startRomFilePicker(); return; }
        new AlertDialog.Builder(this).setTitle("Link shared saves")
            .setMessage("Select the John GBA / Pizza Boy shared .sav folder once so new games can pick up a matching battery save while keeping any save already in that folder.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Add without saves", (d,w) -> startRomFilePicker())
            .setPositiveButton("Choose save folder", (d,w) -> {
                addRomsAfterFolderGrant = true;
                pickFolder(PICK_SHARED);
            }).show();
    }

    private void startPatchIntake() {
        if (scanning.get()) { toast("Wait for the current Shelf scan to finish"); return; }
        if (store.getUri(FileStore.ROMS) == null) {
            new AlertDialog.Builder(this).setTitle("Choose your Shelf folder")
                .setMessage("Choose where to add the verified patched game.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose folder", (dialog, which) -> {
                    addPatchAfterFolderGrant = true;
                    pickFolder(PICK_ROMS);
                }).show();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Patch a game")
            .setMessage("Select the matching uncompressed .gba and its .bps patch together. Their combined size limit is 64 MiB.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Choose files", (dialog, which) -> chooseGameFiles(PICK_PATCH_FILES)).show();
    }

    private void startRomFilePicker() {
        chooseGameFiles(PICK_ROM_FILES);
    }

    private void chooseGameFiles(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.putExtra(Intent.EXTRA_TITLE, request == PICK_PATCH_FILES
            ? "Choose one base .gba and one .bps patch"
            : "Choose .gba/.zip games and optional matching .sav files");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(intent, request); }
        catch (Exception e) { toast("File picker unavailable"); }
    }

    private void addArtworkFiles() {
        if (covers.artworkFolderUri() == null) {
            requestArtworkFolder(ART_ACTION_IMPORT);
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        putInitialArtFolder(intent);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(intent, PICK_ART_FILES); }
        catch (Exception e) { toast("Image picker unavailable"); }
    }

    private void requestArtworkFolder(int followUpAction) {
        artActionAfterFolder = followUpAction;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        Uri current = covers.artworkFolderUri();
        if (current != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialDocumentUri(current));
        try { startActivityForResult(intent, PICK_ART_FOLDER); }
        catch (Exception e) {
            artActionAfterFolder = ART_ACTION_NONE;
            toast("Folder picker unavailable");
        }
    }

    private void chooseCover(Game game) {
        chosenCoverGame = game;
        if (covers.artworkFolderUri() == null) {
            requestArtworkFolder(ART_ACTION_CHANGE_COVER);
            return;
        }
        startCoverPicker();
    }

    private void startCoverPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        putInitialArtFolder(intent);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(intent, PICK_COVER); }
        catch (Exception e) { toast("Image picker unavailable"); }
    }

    private void putInitialArtFolder(Intent intent) {
        Uri folder = covers.artworkFolderUri();
        if (folder != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialDocumentUri(folder));
    }

    private Uri initialDocumentUri(Uri uri) {
        if (!DocumentsContract.isTreeUri(uri)) return uri;
        try {
            return DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        } catch (Exception ignored) { return uri; }
    }

    private List<Uri> selectedUris(Intent data) {
        List<Uri> selected = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri item = clip.getItemAt(i).getUri();
                if (item != null && !selected.contains(item)) selected.add(item);
            }
        }
        Uri single = data.getData();
        if (single != null && !selected.contains(single)) selected.add(single);
        return selected;
    }

    private void reviewPatchFiles(List<Uri> selected) {
        if (summary != null) summary.setText("Checking patch and base ROM…");
        io.execute(() -> {
            try {
                FileStore.PatchReview review = store.inspectPatch(selected);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this).setTitle("Review patched game")
                        .setMessage(review.description)
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Import", (dialog, which) -> importPatchedGame(review))
                        .show();
                    render();
                });
            } catch (Exception failure) {
                main.post(() -> showPatchResult("Patch could not be verified", failure.getMessage()));
            }
        });
    }

    private void importPatchedGame(FileStore.PatchReview review) {
        if (summary != null) summary.setText("Adding the verified patched game…");
        io.execute(() -> {
            String title = "Game intake result";
            String result;
            try { result = store.importPatchedRom(review); }
            catch (Exception failure) {
                result = failure.getMessage();
                title = "Could not add the patched game";
            }
            String resultTitle = title;
            String detail = result;
            main.post(() -> {
                showPatchResult(resultTitle, detail);
                if (!isFinishing() && !isDestroyed()) refresh();
            });
        });
    }

    private void showPatchResult(String title, String detail) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this).setTitle(title)
            .setMessage(detail == null ? "Check the selected files and folder permissions." : detail)
            .setNegativeButton("Close", null)
            .setPositiveButton("Choose patch files", (dialog, which) -> chooseGameFiles(PICK_PATCH_FILES))
            .show();
        render();
    }

    private void reviewSelectedFiles(List<Uri> selected) {
        if (selected.isEmpty()) return;
        if (summary != null) summary.setText("Checking selected files…");
        io.execute(() -> {
            try {
                FileStore.IntakeReview review = store.inspectIntake(selected);
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this).setTitle("Review game intake")
                        .setMessage(review.description)
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Import", (dialog, which) -> importSelectedFiles(selected, review))
                        .show();
                    render();
                });
            } catch (Exception failure) {
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    new AlertDialog.Builder(this).setTitle("Cannot review these files")
                        .setMessage(failure.getMessage() == null ? "Check the selected files and folder permissions."
                            : failure.getMessage())
                        .setNegativeButton("Close", null)
                        .setPositiveButton("Choose files again", (dialog, which) -> startRomFilePicker())
                        .show();
                    render();
                });
            }
        });
    }

    private void importSelectedFiles(List<Uri> selected, FileStore.IntakeReview review) {
        if (selected.isEmpty()) return;
        List<Game> knownGames = new ArrayList<>(games);
        if (summary != null) summary.setText("Adding games and matching saves…");
        io.execute(() -> {
            String message;
            try { message = store.importSelectedFiles(selected, knownGames, review); }
            catch (Exception e) { message = "Could not add files: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
            final String result = message;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                new AlertDialog.Builder(this).setTitle("Game intake result")
                    .setMessage(result)
                    .setNegativeButton("Close", null)
                    .setPositiveButton("Choose more files", (dialog, which) -> startRomFilePicker())
                    .show();
                refresh();
            });
        });
    }

    private void importArtworkFiles(List<Uri> selected) {
        if (selected.isEmpty()) return;
        io.execute(() -> {
            String message;
            try { message = covers.importArtworkFiles(selected); }
            catch (Exception e) { message = "Could not add box art: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); }
            final String result = message;
            main.post(() -> { toast(result); refresh(); });
        });
    }

    private void showHelp() {
        new AlertDialog.Builder(this).setTitle("How BLOCK Shelf works")
            .setMessage("Tap + to add .gba/.zip games and optional matching .sav files. BLOCK Shelf copies selected games into the ROM folder, skips exact ROM duplicates, and keeps existing shared battery saves. Tap a game to launch it through the selected Pizza Boy version. Hold a game to edit its display name or change its box art.\n\nIn Settings, choose the box art folder once and use Add box art images to place more images there. Set Pizza Boy's Save folder in Pizza Boy to the same shared folder selected here. Recent sorting uses the newest known battery-save time or Pizza session-return quickstate estimate in Eastern Time. Pizza's private state files are inaccessible to BLOCK Shelf, so it cannot change Pizza's save-folder or Auto Load/Auto Save Stat settings or compare private state timestamps; keep automatic slot 1 enabled in Pizza Boy. Exact ROM duplicates are hidden, and source ROMs are never deleted.")
            .setPositiveButton("OK",null).show();
    }
    private void pickFolder(int request) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(intent,request); } catch (Exception e) { toast("Folder picker unavailable"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) {
            if (request == PICK_ART_FOLDER) artActionAfterFolder = ART_ACTION_NONE;
            if (request == PICK_ROMS || request == PICK_SHARED) addRomsAfterFolderGrant = false;
            if (request == PICK_ROMS) addPatchAfterFolderGrant = false;
            return;
        }
        if (request == PICK_COMPANION_STATUS) {
            importCompanionStatus(data.getData());
            return;
        }
        if (request == PICK_PATCH_FILES) {
            reviewPatchFiles(selectedUris(data));
            return;
        }
        if (request == PICK_ROM_FILES) {
            reviewSelectedFiles(selectedUris(data));
            return;
        }
        if (request == PICK_ART_FILES) {
            importArtworkFiles(selectedUris(data));
            return;
        }
        Uri uri = data.getData();
        if (request == PICK_ART_FOLDER) {
            if (uri == null) { artActionAfterFolder = ART_ACTION_NONE; return; }
            try {
                int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                int required = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                if ((flags & required) != required) {
                    throw new SecurityException("Choose a folder that allows reading and adding images");
                }
                getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                covers.setArtworkFolderUri(uri);
                int followUp = artActionAfterFolder;
                artActionAfterFolder = ART_ACTION_NONE;
                toast("Box art folder set: " + covers.artworkFolderName());
                if (followUp == ART_ACTION_IMPORT) addArtworkFiles();
                else if (followUp == ART_ACTION_CHANGE_COVER && chosenCoverGame != null) startCoverPicker();
                else refresh();
            } catch (Exception e) {
                artActionAfterFolder = ART_ACTION_NONE;
                toast("Could not keep box art folder permission: " + e.getMessage());
            }
            return;
        }
        if (uri == null) return;
        if (request == EXPORT_SAVE || request == IMPORT_SAVE) {
            final Game game = pendingSaveGame;
            final String saveFolder = request == EXPORT_SAVE ? pendingSaveSourceKey : pendingSaveDestinationKey;
            pendingSaveGame = null;
            if (game == null) return;
            if (request == EXPORT_SAVE) work(() -> store.exportSave(game, saveFolder, uri));
            else work(() -> store.importSave(game, saveFolder, uri));
            return;
        }
        if (request == PICK_COVER) {
            Game game = chosenCoverGame;
            if (game == null) return;
            io.execute(() -> {
                String message;
                try {
                    covers.importCover(game, uri);
                    message = "Box art updated";
                    List<Uri> collectionCopy = new ArrayList<>();
                    collectionCopy.add(uri);
                    try {
                        String added = covers.importArtworkFiles(collectionCopy);
                        if (added.startsWith("Added 1")) message = "Box art updated and added to your folder";
                    } catch (Exception ignored) { }
                }
                catch (Exception e) { message = e.getMessage(); }
                final String resultText = message;
                main.post(() -> { toast(resultText); render(); });
            });
            return;
        }
        String key = request == PICK_ROMS ? FileStore.ROMS : request == PICK_SHARED ? FileStore.SHARED : null;
        if (key == null) return;
        try {
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            int required = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            if (flags != required) throw new SecurityException("Choose a writable folder");
            getContentResolver().takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            store.saveUri(key, uri);
            if (FileStore.ROMS.equals(key)) {
                if (addPatchAfterFolderGrant) { addPatchAfterFolderGrant = false; startPatchIntake(); }
                else if (addRomsAfterFolderGrant) { addRomsAfterFolderGrant = false; maybeChooseSaveFolderBeforeAdd(); }
                else refresh();
            } else {
                if (addRomsAfterFolderGrant) { addRomsAfterFolderGrant = false; startRomFilePicker(); }
                else refreshSaveState();
            }
        } catch (Exception e) { toast("Could not keep folder permission: " + e.getMessage()); }
    }

    private TextView text(String value, float size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(color);
        v.setTextSize(size);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return v;
    }

    private TextView pill(String value, int bg, int fg) {
        TextView v = text(value, 13, fg, true);
        v.setPadding(dp(14), dp(11), dp(14), dp(11));
        v.setGravity(Gravity.CENTER);
        v.setBackground(shape(bg, dp(13)));
        return v;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}

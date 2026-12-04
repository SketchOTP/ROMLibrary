package com.animus.romshelf;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.PersistableBundle;
import android.provider.DocumentsContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipFile;
import javax.net.ssl.HttpsURLConnection;

final class RomUpdates {
    static final int WEEKLY = 461, MANUAL = 462, PUBLISHER_RETRY = 463;
    private static final String RETRY_PREFIX = "publisher_retry_";
    private static final String RETRY_COUNT_PREFIX = "publisher_backoff_";
    private static final int MAX_PUBLISHER_RETRIES = 5;
    private static final String RETRY_AT = "retryAt";
    private static final long WEEKLY_INTERVAL_MS = TimeUnit.DAYS.toMillis(7);
    private static final long WEEKLY_FLEX_MS = TimeUnit.HOURS.toMillis(12);
    static final String CHANNEL = "rom_releases";
    private static final long MAX_DOWNLOAD = 128L * 1024 * 1024;
    private static final Object UPDATE_LOCK = new Object();
    private final Context context;
    final SharedPreferences prefs;
    private JSONObject publishers;
    private JSONObject catalog;
    private JSONObject kirinCatalog;

    RomUpdates(Context context) {
        this.context = context.getApplicationContext();
        prefs = this.context.getSharedPreferences("rom_updates", Context.MODE_PRIVATE);
    }

    static boolean canInstall() {
        return Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
    }

    boolean schedule(boolean manual) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (!manual) {
            if (scheduler.getPendingJob(PUBLISHER_RETRY) == null) schedulePublisherRetry(false);
            JobInfo pending = scheduler.getPendingJob(WEEKLY);
            if (pending != null && pending.isPeriodic()
                    && pending.getIntervalMillis() == WEEKLY_INTERVAL_MS
                    && pending.getFlexMillis() == WEEKLY_FLEX_MS) return true;
        }
        JobInfo.Builder job = new JobInfo.Builder(manual ? MANUAL : WEEKLY,
            new ComponentName(context, RomUpdateJob.class))
            .setRequiredNetworkType(manual ? JobInfo.NETWORK_TYPE_ANY : JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresStorageNotLow(true);
        if (!manual) job.setPeriodic(WEEKLY_INTERVAL_MS, WEEKLY_FLEX_MS).setPersisted(true);
        return scheduler.schedule(job.build()) == JobScheduler.RESULT_SUCCESS;
    }

    private long nextPublisherRetry() {
        long next = Long.MAX_VALUE;
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (entry.getKey().startsWith(RETRY_PREFIX) && entry.getValue() instanceof Long due) {
                next = Math.min(next, due);
            }
        }
        return next;
    }

    void schedulePublisherRetry(boolean completedRetry) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        long next = nextPublisherRetry();
        if (next == Long.MAX_VALUE) {
            if (!completedRetry) scheduler.cancel(PUBLISHER_RETRY);
            return;
        }
        JobInfo pending = scheduler.getPendingJob(PUBLISHER_RETRY);
        if (!completedRetry && pending != null && pending.getExtras().getLong(RETRY_AT) == next) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putLong(RETRY_AT, next);
        JobInfo job = new JobInfo.Builder(PUBLISHER_RETRY, new ComponentName(context, RomUpdateJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresStorageNotLow(true)
            .setPersisted(true)
            .setMinimumLatency(Math.max(0, next - System.currentTimeMillis()))
            .setExtras(extras)
            .build();
        if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
            android.util.Log.w("RomUpdateJob", "Could not schedule publisher retry");
        }
    }

    String publisherRetryStatus() {
        long next = nextPublisherRetry();
        if (next == Long.MAX_VALUE) return prefs.getString("quota_retry_status", "");
        if (next <= System.currentTimeMillis()) return "GitHub recheck pending on an unmetered network";
        String time = android.text.format.DateUtils.formatDateTime(context, next,
            android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_SHOW_TIME);
        return "GitHub recheck after " + time + " on an unmetered network";
    }

    String source(Game game) { return prefs.getString("source_" + game.uriKey, ""); }

    String publisher(Game game) {
        if (game.kirin != null) {
            JSONObject publisher = entry(game);
            return publisher.optString("page", publisher.optString("url"));
        }
        if (publishers == null) publishers = loadCatalog("publisher-sources.json");
        for (String stem : game.saveStems) {
            String page = publishers.optString(stem + ".gba");
            if (!page.isEmpty()) return page;
        }
        return publishers.optString(game.fileName);
    }

    private JSONObject loadCatalog(String name) {
        try (InputStream input = context.getAssets().open(name)) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            transfer(input, output, 64 * 1024, () -> false);
            return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception error) { return new JSONObject(); }
    }

    private JSONObject entry(Game game) {
        if (game.kirin != null) {
            if (kirinCatalog == null) kirinCatalog = loadCatalog("kirin-release-catalog.json");
            JSONObject entry = kirinCatalog.optJSONObject(game.fileName);
            return entry == null ? new JSONObject() : entry;
        }
        if (catalog == null) catalog = loadCatalog("release-feed-catalog.json");
        JSONObject entry = catalog.optJSONObject(game.fileName);
        if (entry != null && "release-feed".equals(entry.optString("state"))) return entry;
        for (String stem : game.saveStems) {
            JSONObject alias = catalog.optJSONObject(stem + ".gba");
            if (alias != null && "release-feed".equals(alias.optString("state"))) return alias;
        }
        return entry == null ? new JSONObject() : entry;
    }

    boolean monitorsPublisher(Game game) { return "release-feed".equals(entry(game).optString("state")); }

    private static String publisherKey(JSONObject entry) {
        return entry.optString("repository", entry.optString("site", entry.optString("url") + entry.optString("versionPattern")));
    }

    JSONObject publisherRelease(Game game) {
        String repository = publisherKey(entry(game));
        return repository.isEmpty() ? new JSONObject() : record("publisher_release_" + repository);
    }

    String publisherStatus(Game game) {
        switch (entry(game).optString("state")) {
            case "release-feed":
                String repository = publisherKey(entry(game));
                JSONObject latest = publisherRelease(game);
                String tag = latest.optString("version");
                String failure = prefs.getString("publisher_error_" + repository, "");
                String status = "Publisher feed configured";
                if (!tag.isEmpty()) status = entry(game).optString("versionLabel", "Latest publisher release") + ": " + tag;
                else if (latest.has("publisherRevision")) status = latest.optBoolean("revisionChanged")
                    ? "Publisher source changed. An installable release needs review."
                    : "Publisher source checked";
                else if (latest.has("downloadSignature")) status = latest.optBoolean("downloadChanged") ?
                    "Publisher download link changed. Version needs review." : "Publisher download link checked";
                return status + (failure.isEmpty() ? "" : "\nLast check failed: " + failure);
            case "publisher-page": return "Publisher page available. A release feed has yet to be verified.";
            case "retail": return "Retail cartridge release. No authorized ROM update feed identified.";
            case "unidentified-patch": return "Patched cartridge file. Patch source has yet to be identified.";
            case "private-build": return "Local project build. A private release feed has yet to be configured.";
            default: return "A verified publisher release source has yet to be identified.";
        }
    }

    private void checkPublisher(String repository, BooleanSupplier stopped) throws Exception {
        if (!repository.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))
            throw new IOException("Invalid publisher repository");
        String url = "https://api.github.com/repos/" + repository + "/releases/latest";
        JSONObject response = new JSONObject(new String(downloadManifest(url, 512 * 1024, stopped),
            StandardCharsets.UTF_8));
        if (response.getBoolean("draft") || response.getBoolean("prerelease"))
            throw new IOException("Publisher has no stable release");
        String version = requiredText(response, "tag_name", 120);
        long date = Instant.parse(response.getString("published_at")).toEpochMilli();
        String notes = response.isNull("body") ? "" : response.optString("body");
        if (notes.length() > 4000) notes = notes.substring(0, 4000) + "…";
        JSONObject latest = new JSONObject().put("version", version).put("date", date).put("notes", notes);
        prefs.edit().putString("publisher_release_" + repository, latest.toString())
            .remove("publisher_error_" + repository).remove(RETRY_PREFIX + repository)
            .remove(RETRY_COUNT_PREFIX + repository).apply();
    }

    private boolean recordPublisherFailure(String repository, Exception error) {
        SharedPreferences.Editor edit = prefs.edit();
        String countKey = RETRY_COUNT_PREFIX + repository;
        String dueKey = RETRY_PREFIX + repository;
        String errorKey = "publisher_error_" + repository;
        if (error instanceof GitHubRateLimit limit) {
            int attempts = prefs.getInt(countKey, 0);
            if (attempts < MAX_PUBLISHER_RETRIES) {
                long due = limit.retryAt;
                if (attempts > 0) {
                    due = Math.max(due, System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(1L << attempts));
                }
                edit.putString(errorKey, "GitHub rate limit reached. Recheck pending.")
                    .putInt(countKey, attempts + 1).putLong(dueKey, due).apply();
                return true;
            }
        }
        String message = error instanceof GitHubRateLimit
            ? "GitHub still rate-limited the feed after automatic retries." : errorSummary(error);
        edit.putString(errorKey, message).remove(dueKey).remove(countKey).apply();
        return false;
    }

    String retryPublishers(BooleanSupplier stopped) {
        synchronized (UPDATE_LOCK) {
            int checked = 0, failed = 0, deferred = 0;
            long now = System.currentTimeMillis();
            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                if (stopped.getAsBoolean()) return "GitHub recheck interrupted";
                if (!entry.getKey().startsWith(RETRY_PREFIX) || !(entry.getValue() instanceof Long due)
                        || due > now) continue;
                String repository = entry.getKey().substring(RETRY_PREFIX.length());
                try {
                    checkPublisher(repository, stopped);
                    checked++;
                } catch (Exception error) {
                    if (stopped.getAsBoolean()) return "GitHub recheck interrupted";
                    if (recordPublisherFailure(repository, error)) deferred++;
                    else failed++;
                }
            }
            return "GitHub recheck · " + checked + " checked · " + failed + " failed · " + deferred + " deferred";
        }
    }

    private void checkPublisherSite(String site, BooleanSupplier stopped) throws Exception {
        String url;
        Pattern pattern;
        DateTimeFormatter format;
        switch (site) {
            case "monomyth":
                url = "https://monomyth.jp/download";
                pattern = Pattern.compile("patchFile: \"https://cdn\\.monomyth\\.jp/patches/monomyth_v([0-9_]+)\\.bps\"[\\s\\S]{0,150}?description: \"Released ([A-Za-z]+ [0-9]{1,2} [0-9]{4})\"");
                format = DateTimeFormatter.ofPattern("MMMM d uuuu", Locale.US);
                break;
            case "clover":
                url = "https://poclo.net/changelog";
                pattern = Pattern.compile("<h1[^>]*>v([0-9.]+) - ([^<]+?) \\(([0-9]{4}-[0-9]{1,2}-[0-9]{1,2})\\)</h1>");
                format = DateTimeFormatter.ofPattern("uuuu-M-d", Locale.US);
                break;
            default: throw new IOException("Unknown publisher website");
        }
        String page = new String(downloadManifest(url, 1024 * 1024, stopped), StandardCharsets.UTF_8);
        Matcher release = pattern.matcher(page);
        if (!release.find()) throw new IOException("Publisher release format changed");
        String version = "v" + release.group(1).replace('_', '.');
        boolean clover = "clover".equals(site);
        long date = LocalDate.parse(release.group(clover ? 3 : 2), format)
            .atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        String notes = clover ? release.group(2).replace("&amp;", "&") : "Patch listed on the publisher’s download page.";
        JSONObject latest = new JSONObject().put("version", version).put("date", date).put("notes", notes);
        prefs.edit().putString("publisher_release_" + site, latest.toString())
            .remove("publisher_error_" + site).apply();
    }

    private void checkKirinPublisher(JSONObject publisher, BooleanSupplier stopped) throws Exception {
        String url = publisher.getString("url");
        String page = new String(downloadManifest(url, 2 * 1024 * 1024, stopped, "Mozilla/5.0"), StandardCharsets.UTF_8);
        String key = publisherKey(publisher);
        if (publisher.has("baselineRevision")) {
            Matcher entry = Pattern.compile("<id>tag:github[.]com,2008:Grit::Commit/([0-9a-f]{40})</id>").matcher(page);
            if (!entry.find()) throw new IOException("Publisher release format changed");
            String revision = entry.group(1);
            JSONObject latest = new JSONObject().put("publisherRevision", revision)
                .put("revisionChanged", !revision.equals(publisher.getString("baselineRevision")));
            prefs.edit().putString("publisher_release_" + key, latest.toString())
                .remove("publisher_error_" + key).apply();
            return;
        }
        if (publisher.has("downloadPattern")) {
            Matcher link = Pattern.compile(publisher.getString("downloadPattern")).matcher(page);
            if (!link.find()) throw new IOException("Publisher release format changed");
            String signature = FileStore.hash(link.group(1));
            JSONObject previous = record("publisher_release_" + key);
            boolean changed = previous.has("downloadSignature") &&
                !signature.equals(previous.optString("downloadSignature"));
            JSONObject latest = new JSONObject().put("downloadSignature", signature)
                .put("downloadChanged", changed || previous.optBoolean("downloadChanged"));
            prefs.edit().putString("publisher_release_" + key, latest.toString())
                .remove("publisher_error_" + key).apply();
            return;
        }
        Matcher match = Pattern.compile(publisher.getString("versionPattern")).matcher(page);
        String version = "";
        while (match.find()) {
            String candidate = match.group(1);
            if (version.isEmpty() || RomIdentity.compareVersions("v" + candidate, "v" + version) > 0)
                version = candidate;
        }
        if (version.isEmpty()) throw new IOException("Publisher release format changed");
        JSONObject latest = new JSONObject().put("version", version).put("sourceUrl", url);
        prefs.edit().putString("publisher_release_" + key, latest.toString())
            .remove("publisher_error_" + key).apply();
    }

    boolean isTracked(Game game) {
        return !source(game).isEmpty() || prefs.contains("pending_" + game.uriKey);
    }

    void setSource(Game game, String source) throws IOException {
        if (!source.isEmpty()) requireHttps(source);
        prefs.edit().putString("source_" + game.uriKey, source).apply();
    }

    private JSONObject record(String prefix, Game game) {
        return record(prefix + game.uriKey);
    }

    private JSONObject record(String key) {
        try { return new JSONObject(prefs.getString(key, "{}")); }
        catch (Exception invalid) { return new JSONObject(); }
    }

    JSONObject installed(Game game) {
        if (game.kirin != null) return KirinUpdate.installed(game.kirin);
        JSONObject entry = record("installed_", game);
        return entry.optString("sha256").equals(game.fingerprint) ? entry : new JSONObject();
    }

    JSONObject displayInstalled(Game game) {
        JSONObject nativeRelease = installed(game);
        return nativeRelease.has("sha256") || game.scheduledRelease == null ? nativeRelease : game.scheduledRelease;
    }

    void applyIdentity(Game game) {
        JSONObject entry = installed(game);
        if (!entry.has("key")) {
            JSONObject pending = record("pending_", game);
            if (pending.optString("sha256").equals(game.fingerprint)) entry = pending;
        }
        game.key = entry.optString("key", game.key);
    }

    long releaseDate(Game game) { return displayInstalled(game).optLong("date"); }
    void refreshNewVersion(Game game, FileStore store) {
        JSONObject entry = displayInstalled(game);
        String releaseHash = entry.optString("sha256");
        String id = game.uriKey + "_" + releaseHash;
        game.newVersion = !releaseHash.isEmpty() && !prefs.getBoolean("saved_release_" + id, false);
        if (!game.newVersion) return;
        FileStore.SaveSnapshot current = store.readSaveSnapshot(game.sharedSave, game.kirin != null);
        if (current.sha256.isEmpty()) return;
        String baseline = entry.optString("saveBaseline");
        long baselineTime = entry.optLong("saveBaselineTime");
        if (baseline.isEmpty()) {
            baseline = prefs.getString("save_baseline_" + id, "");
            baselineTime = prefs.getLong("save_baseline_time_" + id, 0);
            if (baseline.isEmpty()) {
                prefs.edit().putString("save_baseline_" + id, current.sha256)
                    .putLong("save_baseline_time_" + id, current.modified).apply();
                return;
            }
        }
        if (ReleaseSave.changed(baseline, baselineTime, current.sha256, current.modified)) {
            prefs.edit().putBoolean("saved_release_" + id, true).apply();
            game.newVersion = false;
        }
    }

    String check(BooleanSupplier stopped) {
        synchronized (UPDATE_LOCK) {
            if (stopped.getAsBoolean()) return "Check interrupted";
            FileStore store = new FileStore(context);
            Uri tree = store.getUri(FileStore.ROMS);
            int configured = 0, installed = 0, failed = 0, checked = 0, publisherErrors = 0, deferred = 0;
            boolean installationAllowed = canInstall();
            Set<String> repositories = new HashSet<>();
            String firstError = "";
            for (Game game : store.scanForUpdates()) {
                if (stopped.getAsBoolean()) return "Check interrupted";
                JSONObject publisher = entry(game);
                String repository = publisherKey(publisher);
                if (monitorsPublisher(game) && !repository.isEmpty() && repositories.add(repository)) {
                    boolean githubRelease = game.kirin == null && !publisher.has("site");
                    if (githubRelease && prefs.getLong(RETRY_PREFIX + repository, 0) > System.currentTimeMillis()) {
                        deferred++;
                    } else {
                        try {
                            if (game.kirin != null) checkKirinPublisher(publisher, stopped);
                            else if (!githubRelease) checkPublisherSite(repository, stopped);
                            else checkPublisher(repository, stopped);
                            checked++;
                        } catch (Exception error) {
                            if (stopped.getAsBoolean()) return "Check interrupted";
                            if (githubRelease && recordPublisherFailure(repository, error)) {
                                deferred++;
                            } else {
                                if (!githubRelease) {
                                    prefs.edit().putString("publisher_error_" + repository, errorSummary(error)).apply();
                                }
                                publisherErrors++;
                            }
                        }
                    }
                }
                String source = source(game);
                if (!isTracked(game)) continue;
                configured++;
                if (!installationAllowed) continue;
                try {
                    if (game.kirin == null) {
                        if (update(store, tree, game, source, stopped)) installed++;
                    } else if (!source.isEmpty()) {
                        JSONObject manifest = new JSONObject(new String(downloadManifest(source, 1024 * 1024, stopped), StandardCharsets.UTF_8));
                        JSONObject next = KirinUpdate.install(context, game, manifest, source, store, stopped,
                            () -> !source.equals(source(game)));
                        if (next != null) {
                            finish(game, next);
                            installed++;
                        }
                    }
                } catch (Exception error) {
                    failed++;
                    if (firstError.isEmpty()) firstError = game.title + " · " +
                        (error.getMessage() == null ? errorSummary(error) : error.getMessage());
                }
            }
            return checked + " publisher feeds checked · " + publisherErrors + " failed" +
                (deferred == 0 ? "" : " · " + deferred + " deferred") + "\n" +
                configured + " installation feeds · " + installed + " installed · " + failed + " failed" +
                (configured > 0 && !installationAllowed ? "\nStorage access required for installs" : "") +
                (failed == 0 ? "" : "\n" + firstError);
        }
    }

    private static String errorSummary(Exception error) {
        if (error instanceof IOException && error.getMessage() != null &&
                (error.getMessage().startsWith("Release server returned HTTP") ||
                    error.getMessage().equals("Publisher release format changed"))) return error.getMessage();
        return error.getClass().getSimpleName();
    }

    private boolean update(FileStore store, Uri tree, Game game, String source, BooleanSupplier stopped)
            throws Exception {
        JSONObject current = installed(game);
        JSONObject pending = record("pending_", game);
        if (pending.has("sha256") && pending.optString("sha256").equals(game.fingerprint)) {
            finish(game, pending);
            return true;
        }
        if (source.isEmpty() || game.fingerprint == null) return false;

        File rom = romPath(tree, game.rom.getUri());
        boolean zip = game.fileName.toLowerCase(Locale.ROOT).endsWith(".zip");
        JSONObject release = new JSONObject(new String(downloadManifest(source, 64 * 1024, stopped), StandardCharsets.UTF_8));
        long sequence = release.getLong("sequence");
        if (sequence <= 0) throw new IOException("Invalid release sequence");
        if (sequence <= current.optLong("sequence")) return false;
        if (!current.has("sequence") && record("installed_", game).has("sequence"))
            throw new IOException("Installed ROM changed outside the updater");

        String sha = requireHash(release.getString("romSha256"));
        if (sha.equals(game.fingerprint)) return false;
        JSONArray bases = release.getJSONArray("fromRomSha256");
        boolean matches = false;
        for (int i = 0; i < bases.length(); i++)
            matches |= game.fingerprint.equals(requireHash(bases.getString(i)));
        if (!matches) throw new IOException("Release does not support this ROM build");
        if (!(zip ? "zip" : "gba").equals(release.getString("format")))
            throw new IOException("Release format differs from the existing ROM");
        if (!release.getBoolean("saveCompatible")) throw new IOException("Release requires a save migration");
        String version = requiredText(release, "version", 80);
        String notes = requiredText(release, "notes", 4000);
        long date = Instant.parse(release.getString("publishedAt")).toEpochMilli();
        if (date <= 0) throw new IOException("Invalid release date");

        File staged = File.createTempFile(".rom-shelf-", ".part", rom.getParentFile());
        try {
            HttpsURLConnection connection = connect(release.getString("downloadUrl"));
            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(staged)) {
                transfer(input, output, MAX_DOWNLOAD, stopped);
                output.getFD().sync();
            } finally { connection.disconnect(); }
            if (!sha.equals(payloadDigest(staged, zip))) throw new IOException("ROM checksum mismatch");
            if (zip && !zipMember(staged).equals(zipMember(rom)))
                throw new IOException("ZIP ROM name changed");
            if (stopped.getAsBoolean() || !source.equals(source(game)) ||
                !tree.equals(store.getUri(FileStore.ROMS)) || !game.fingerprint.equals(digest(rom, zip)))
                throw new IOException("ROM or update settings changed during download");

            preserveOriginal(rom, zip, game.fingerprint, stopped);
            if (stopped.getAsBoolean() || !source.equals(source(game)) ||
                !tree.equals(store.getUri(FileStore.ROMS)) || !game.fingerprint.equals(digest(rom, zip)))
                throw new IOException("ROM or update settings changed before installation");
            FileStore.SaveSnapshot baseline = store.captureSaveBeforeUpdate(game);
            JSONObject next = new JSONObject().put("key", game.key).put("sha256", sha)
                .put("sequence", sequence).put("version", version).put("notes", notes).put("date", date)
                .put("sourceUrl", source).put("saveBaseline", baseline.sha256)
                .put("saveBaselineTime", baseline.modified);
            if (!prefs.edit().putString("pending_" + game.uriKey, next.toString()).commit())
                throw new IOException("Could not record pending update");
            Files.move(staged.toPath(), rom.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            finish(game, next);
            return true;
        } finally { Files.deleteIfExists(staged.toPath()); }
    }

    private void finish(Game game, JSONObject release) throws IOException {
        if (!prefs.edit().putString("installed_" + game.uriKey, release.toString())
            .putLong("revision", prefs.getLong("revision", 0) + 1).commit())
            throw new IOException("Could not record installed update");
        notifyRelease(game, release);
        prefs.edit().remove("pending_" + game.uriKey).apply();
    }

    private void notifyRelease(Game game, JSONObject release) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "ROM releases",
            NotificationManager.IMPORTANCE_DEFAULT));
        PendingIntent open = PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String notes = release.optString("notes");
        notifications.notify(game.uriKey, 1, new Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(game.title + " " + release.optString("version") + " installed and ready")
            .setContentText(notes).setStyle(new Notification.BigTextStyle().bigText(notes))
            .setContentIntent(open).setAutoCancel(true).build());
    }

    private static String digest(File file, boolean zip) throws IOException {
        try (InputStream input = new FileInputStream(file)) { return GbaRomDigest.digest(input, zip); }
    }

    private static void preserveOriginal(File rom, boolean zip, String expected, BooleanSupplier stopped)
            throws IOException {
        File backup = new File(rom.getParentFile(), ".rom-shelf-" + FileStore.hash(rom.getName()).substring(0, 12) + "-" + expected + ".bak");
        if (backup.exists()) {
            if (backup.equals(backup.getCanonicalFile()) && expected.equals(digest(backup, zip))) return;
            throw new IOException("Existing ROM backup could not be verified");
        }
        File staged = File.createTempFile(".rom-shelf-backup-", ".part", rom.getParentFile());
        try {
            try (InputStream input = new FileInputStream(rom); FileOutputStream output = new FileOutputStream(staged)) {
                transfer(input, output, MAX_DOWNLOAD, stopped);
                output.getFD().sync();
            }
            if (!expected.equals(digest(staged, zip))) throw new IOException("Original ROM changed during backup");
            Files.move(staged.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(staged.toPath()); }
    }

    private static String payloadDigest(File file, boolean zipArchive) throws IOException {
        if (!zipArchive) return digest(file, false);
        String name = zipMember(file);
        try (ZipFile zip = new ZipFile(file); InputStream input = zip.getInputStream(zip.getEntry(name))) {
            String hash = GbaRomDigest.digest(input, false);
            if (hash == null || !hash.equals(digest(file, true)))
                throw new IOException("ZIP directory and ROM contents disagree");
            return hash;
        }
    }

    private static String zipMember(File file) throws IOException {
        try (ZipFile zip = new ZipFile(file)) {
            if (zip.size() != 1) throw new IOException("Updates require a ZIP containing only one ROM");
            String name = zip.entries().nextElement().getName();
            if (!name.toLowerCase(Locale.ROOT).endsWith(".gba") || name.contains("/") || name.contains("\\"))
                throw new IOException("ZIP must contain a root-level GBA ROM");
            return name;
        }
    }

    private static File romPath(Uri tree, Uri document) throws IOException {
        String authority = "com.android.externalstorage.documents";
        if (!authority.equals(tree.getAuthority()) || !authority.equals(document.getAuthority()))
            throw new IOException("Updates require a shared internal-storage ROM folder");
        String root = DocumentsContract.getTreeDocumentId(tree);
        String path = DocumentsContract.getDocumentId(document);
        if (!root.startsWith("primary:") || !path.startsWith(root + "/"))
            throw new IOException("ROM is outside the selected internal-storage folder");
        File storage = Environment.getExternalStorageDirectory().getCanonicalFile();
        File folder = new File(storage, root.substring(8));
        File rom = new File(storage, path.substring(8));
        if (!folder.equals(folder.getCanonicalFile()) || !rom.equals(rom.getCanonicalFile()) ||
            !rom.toPath().startsWith(folder.toPath()) || !rom.isFile())
            throw new IOException("Cannot verify the exact ROM path");
        return rom;
    }

    private static byte[] downloadManifest(String url, int limit, BooleanSupplier stopped) throws IOException {
        return downloadManifest(url, limit, stopped, null);
    }

    private static byte[] downloadManifest(String url, int limit, BooleanSupplier stopped, String userAgent) throws IOException {
        HttpsURLConnection connection = connect(url, userAgent);
        try (InputStream input = connection.getInputStream()) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            transfer(input, output, limit, stopped);
            return output.toByteArray();
        } finally { connection.disconnect(); }
    }

    static HttpsURLConnection connect(String address) throws IOException {
        return connect(address, null);
    }

    private static HttpsURLConnection connect(String address, String userAgent) throws IOException {
        URL url = requireHttps(address);
        for (int count = 0; count < 6; count++) {
            HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
            connection.setInstanceFollowRedirects(false);
            if (userAgent != null) connection.setRequestProperty("User-Agent", userAgent);
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(15000);
            boolean success = false;
            try {
                int status = connection.getResponseCode();
                if (status == 200) {
                    success = true;
                    return connection;
                }
                String location = connection.getHeaderField("Location");
                if (status < 300 || status >= 400 || location == null) {
                    if ("api.github.com".equalsIgnoreCase(url.getHost())) {
                        long retryAt = GitHubRateLimit.retryAt(status, connection.getHeaderField("X-RateLimit-Remaining"),
                            connection.getHeaderField("X-RateLimit-Reset"), connection.getHeaderField("Retry-After"),
                            System.currentTimeMillis());
                        if (retryAt > 0) throw new GitHubRateLimit(status, retryAt);
                    }
                    throw new IOException("Release server returned HTTP " + status);
                }
                url = requireHttps(new URL(url, location).toExternalForm());
            } finally { if (!success) connection.disconnect(); }
        }
        throw new IOException("Too many release redirects");
    }

    private static URL requireHttps(String address) throws IOException {
        URL url = new URL(address);
        if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty() || url.getUserInfo() != null)
            throw new IOException("Use an HTTPS release URL without credentials");
        return url;
    }

    static String requireHash(String value) throws IOException {
        if (!value.matches("[0-9a-fA-F]{64}")) throw new IOException("Invalid release checksum");
        return value.toLowerCase(Locale.ROOT);
    }

    static String requiredText(JSONObject release, String key, int max) throws Exception {
        String text = release.getString(key).trim();
        if (text.isEmpty() || text.length() > max) throw new IOException("Invalid release " + key);
        return text;
    }

    static void transfer(InputStream input, java.io.OutputStream output, long limit,
            BooleanSupplier stopped) throws IOException {
        byte[] buffer = new byte[32768];
        long total = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            total += count;
            if (total > limit || stopped.getAsBoolean()) throw new IOException("Release download interrupted or too large");
            output.write(buffer, 0, count);
        }
    }
}

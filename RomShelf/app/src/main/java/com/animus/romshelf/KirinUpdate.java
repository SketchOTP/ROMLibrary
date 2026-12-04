package com.animus.romshelf;

import android.content.Context;
import android.os.PowerManager;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

final class KirinUpdate {
    private static final String RECEIPT = ".rom-shelf-installed-kirin.json";
    private static final long MAX_ARCHIVE = 4L * 1024 * 1024 * 1024;
    private static final int MAX_FILES = 150000;
    private static final Object INSTALL_LOCK = new Object();
    private static final Set<String> ASSET_DIRS = Set.of("Audio", "Data", "Fonts", "Graphics", "PBS", "Plugins", "Scripts");

    private static File rollback(KirinLibrary game) {
        return new File(game.folder.getParentFile(), "." + game.folder.getName() + ".romshelf-rollback");
    }

    static boolean hasRecovery(KirinLibrary game) {
        return !game.folder.exists() && rollback(game).isDirectory();
    }

    static void recover(KirinLibrary game) throws IOException {
        synchronized (INSTALL_LOCK) {
            if (hasRecovery(game)) move(rollback(game).toPath(), game.folder.toPath());
        }
    }

    static JSONObject installed(KirinLibrary game) {
        File file = new File(game.folder, RECEIPT);
        try {
            if (file.isFile() && file.length() <= 16384)
                return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception invalid) { }
        return new JSONObject();
    }

    private record Change(String before, String after) {}
    private record Stamp(long size, long modified, boolean directory) {}

    static JSONObject install(Context context, Game game, JSONObject manifest, String source,
            FileStore store, BooleanSupplier stopped, BooleanSupplier settingsChanged) throws Exception {
        KirinLibrary kirin = game.kirin;
        recover(kirin);
        long sequence = manifest.getLong("sequence");
        if (sequence <= 0) throw new IOException("Invalid release sequence");
        if (sequence <= installed(kirin).optLong("sequence")) return null;
        if (!"kirin-overlay-v1".equals(manifest.getString("format")) ||
            !kirin.registeredTitle.equals(manifest.getString("registeredTitle")) ||
            !manifest.getBoolean("saveCompatible")) throw new IOException("Kirin game or save compatibility requires review");

        String version = RomUpdates.requiredText(manifest, "version", 80);
        String notes = RomUpdates.requiredText(manifest, "notes", 4000);
        long date = Instant.parse(manifest.getString("publishedAt")).toEpochMilli();
        String archiveHash = RomUpdates.requireHash(manifest.getString("archiveSha256"));
        Map<String, Change> changes = readChanges(manifest.getJSONObject("files"));
        Path current = kirin.folder.toPath();
        for (Map.Entry<String, Change> item : changes.entrySet())
            checkPredecessor(current, item.getKey(), item.getValue());

        Path work = Files.createTempDirectory(current.getParent(), ".romshelf-kirin-stage-");
        try {
            Path archive = work.resolve("download.zip");
            var connection = RomUpdates.connect(manifest.getString("downloadUrl"));
            try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(archive.toFile())) {
                RomUpdates.transfer(input, output, MAX_ARCHIVE, stopped);
                output.getFD().sync();
            } finally { connection.disconnect(); }
            if (!archiveHash.equals(hash(archive, stopped))) throw new IOException("Kirin archive checksum mismatch");

            Path staged = work.resolve("game");
            Map<Path, Stamp> original = snapshot(current, staged, stopped);
            overlay(archive, staged, changes, stopped);
            if (!Files.isRegularFile(staged.resolve(kirin.executable.getName())))
                throw new IOException("Kirin executable is missing from staged game");
            FileStore.SaveSnapshot save = store.readSaveSnapshot(kirin.latestSave(), true);
            if (save.sha256.isEmpty()) throw new IOException("Could not verify Kirin save baseline");
            JSONObject receipt = new JSONObject().put("sequence", sequence).put("version", version)
                .put("notes", notes).put("date", date).put("sourceUrl", source).put("sha256", archiveHash)
                .put("saveBaseline", save.sha256).put("saveBaselineTime", save.modified);
            try (FileOutputStream output = new FileOutputStream(staged.resolve(RECEIPT).toFile())) {
                output.write(receipt.toString().getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            }
            if (!original.equals(snapshot(current, null, stopped)))
                throw new IOException("Kirin game changed during staging");
            backupSharedSaves(context, game, stopped);
            synchronized (INSTALL_LOCK) {
                PowerManager power = context.getSystemService(PowerManager.class);
                if (aborted(stopped) || settingsChanged.getAsBoolean() || power.isInteractive())
                    throw new IOException("Kirin installation deferred until the Pixel screen is off");
                Path backup = rollback(kirin).toPath();
                if (Files.exists(backup)) move(backup, work.resolveSibling(work.getFileName() + "-previous"));
                move(current, backup);
                try { move(staged, current); }
                catch (IOException error) {
                    move(backup, current);
                    throw error;
                }
            }
            return receipt;
        } finally {
            try { removeStage(work); }
            catch (IOException cleanup) {
                android.util.Log.w("KirinUpdate", "Could not clear staging files", cleanup);
            }
        }
    }

    private static void backupSharedSaves(Context context, Game game, BooleanSupplier stopped) throws IOException {
        Path saves = game.kirin.saves.toPath();
        if (!Files.exists(saves)) return;
        if (!Files.isDirectory(saves, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Kirin save directory is unavailable");
        Path backups = context.getFilesDir().toPath().resolve("kirin-save-backups").resolve(game.uriKey);
        Files.createDirectories(backups);
        Path backup = Files.createTempDirectory(backups, "snapshot-");
        try {
            Map<Path, Stamp> before = snapshot(saves, backup.resolve("Saved Games"), stopped);
            if (!before.equals(snapshot(saves, null, stopped)))
                throw new IOException("Kirin saves changed during backup");
            Files.createFile(backup.resolve("complete"));
        } catch (IOException error) {
            try { removeStage(backup); }
            catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
    }

    private static void removeStage(Path work) throws IOException {
        try (Stream<Path> tree = Files.walk(work)) {
            for (Path path : (Iterable<Path>) tree.sorted(java.util.Comparator.reverseOrder())::iterator)
                Files.deleteIfExists(path);
        }
    }

    private static Map<String, Change> readChanges(JSONObject files) throws Exception {
        if (files.length() == 0 || files.length() > 2048) throw new IOException("Invalid Kirin file list");
        Map<String, Change> changes = new LinkedHashMap<>();
        for (Iterator<String> entries = files.keys(); entries.hasNext();) {
            String path = entries.next();
            String[] parts = path.split("/", -1);
            if (parts.length < 2 || !ASSET_DIRS.contains(parts[0]) || path.length() > 512)
                throw new IOException("Kirin update path is outside game assets");
            for (String part : parts) {
                String lower = part.toLowerCase(java.util.Locale.ROOT);
                if (!KirinLibrary.safeName(part) || part.startsWith(".") ||
                    lower.contains("save") || lower.contains("backup") || lower.endsWith(".sav") ||
                    lower.equals("game.rxdata") || lower.equals("game.dat"))
                    throw new IOException("Kirin update includes a protected path");
            }
            JSONObject entry = files.getJSONObject(path);
            changes.put(path, new Change(entry.isNull("fromSha256") && entry.has("fromSha256") ? null :
                RomUpdates.requireHash(entry.getString("fromSha256")), RomUpdates.requireHash(entry.getString("sha256"))));
        }
        return changes;
    }

    private static void checkPredecessor(Path root, String relative, Change change) throws Exception {
        Path file = root.resolve(relative);
        if (!file.toFile().getCanonicalFile().toPath().equals(file))
            throw new IOException("Kirin asset path changed");
        if (change.before == null ? Files.exists(file, LinkOption.NOFOLLOW_LINKS) :
            !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !change.before.equals(hash(file, () -> false)))
            throw new IOException("Kirin asset differs from the verified predecessor: " + relative);
    }

    private static Map<Path, Stamp> snapshot(Path source, Path destination, BooleanSupplier stopped) throws IOException {
        Map<Path, Stamp> contents = new HashMap<>();
        try (Stream<Path> tree = Files.walk(source)) {
            for (Path item : (Iterable<Path>) tree::iterator) {
                if (aborted(stopped) || contents.size() >= MAX_FILES) throw new IOException("Kirin staging interrupted or too large");
                Path name = source.relativize(item);
                var stat = Files.readAttributes(item, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!stat.isDirectory() && !stat.isRegularFile()) throw new IOException("Unexpected entry in Kirin game");
                contents.put(name, new Stamp(stat.size(), stat.lastModifiedTime().toMillis(), stat.isDirectory()));
                if (destination == null) continue;
                Path target = destination.resolve(name);
                if (stat.isDirectory()) Files.createDirectory(target);
                else {
                    try (InputStream input = Files.newInputStream(item); FileOutputStream output = new FileOutputStream(target.toFile())) {
                        RomUpdates.transfer(input, output, MAX_ARCHIVE, stopped);
                        output.getFD().sync();
                    }
                    Files.setLastModifiedTime(target, stat.lastModifiedTime());
                }
            }
        }
        return contents;
    }

    private static void overlay(Path archive, Path staged, Map<String, Change> changes, BooleanSupplier stopped) throws Exception {
        Set<String> seen = new HashSet<>();
        long remaining = MAX_ARCHIVE;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            if (zip.size() != changes.size()) throw new IOException("Kirin archive does not match its file list");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                Change change = changes.get(name);
                if (entry.isDirectory() || change == null || !seen.add(name) ||
                    entry.getSize() < 0 || entry.getSize() > remaining)
                    throw new IOException("Unexpected Kirin archive entry");
                checkPredecessor(staged, name, change);
                Path file = staged.resolve(name);
                Files.createDirectories(file.getParent());
                try (InputStream input = zip.getInputStream(entry); FileOutputStream output = new FileOutputStream(file.toFile())) {
                    RomUpdates.transfer(input, output, entry.getSize(), stopped);
                    output.getFD().sync();
                }
                if (!change.after.equals(hash(file, stopped))) throw new IOException("Kirin asset checksum mismatch");
                remaining -= entry.getSize();
            }
        }
    }

    private static String hash(Path file, BooleanSupplier stopped) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[32768];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (aborted(stopped)) throw new IOException("Kirin checksum interrupted");
                digest.update(buffer, 0, count);
            }
        }
        return GbaRomDigest.hex(digest.digest());
    }

    private static boolean aborted(BooleanSupplier stopped) {
        return Thread.currentThread().isInterrupted() || stopped.getAsBoolean();
    }

    private static void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
    }
}

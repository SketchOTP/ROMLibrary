package com.animus.romshelf;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keeps the rollback snapshot durable and outside visible restore history until a swap commits. */
final class SaveBackupJournal {
    private static final int MAX_SAVE_BYTES = 8 * 1024 * 1024;

    private SaveBackupJournal() {}

    static void retain(Path dir, String key, String target, byte[] original, byte[] replacement) throws IOException {
        if (!Files.isDirectory(dir)) {
            Files.createDirectory(dir);
            syncDirectory(dir.getParent());
        }
        String visible = System.currentTimeMillis() + "_" + UUID.randomUUID() + "_" + key;
        String marker = visible + "." + digest(target.getBytes(StandardCharsets.UTF_8)) + "."
            + digest(original) + "." + digest(replacement) + ".pending";
        Path stage = Files.createTempFile(dir, "save-journal-", ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(stage.toFile())) {
                output.write(original);
                output.getFD().sync();
            }
            Files.move(stage, dir.resolve(marker), StandardCopyOption.ATOMIC_MOVE);
            syncDirectory(dir);
        } finally {
            Files.deleteIfExists(stage);
        }
    }

    static boolean hasPending(Path dir, String key) throws IOException {
        return pendingNames(dir, key).length != 0;
    }

    static void reconcile(Path dir, String key, String target, byte[] current) throws IOException {
        String[] names = pendingNames(dir, key);
        if (names.length == 0) return;
        if (names.length != 1) throw new IOException("Multiple save replacements are pending. The original backups were retained.");
        Pattern pattern = Pattern.compile("^([0-9]+_[0-9a-f-]+_" + Pattern.quote(key)
            + ")\\.([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{43})\\.pending$");
        Matcher fields = pattern.matcher(names[0]);
        if (!fields.matches() || !fields.group(2).equals(digest(target.getBytes(StandardCharsets.UTF_8)))) {
            throw new IOException("Relink the original save folder to recover its pending backup.");
        }
        Path pending = dir.resolve(names[0]);
        if (!Files.isRegularFile(pending, LinkOption.NOFOLLOW_LINKS)
                || Files.size(pending) > MAX_SAVE_BYTES
                || !fields.group(3).equals(digest(Files.readAllBytes(pending)))) {
            throw new IOException("Cannot verify the pending backup. It was retained for recovery.");
        }
        String currentHash = digest(current);
        if (fields.group(3).equals(currentHash)) {
            Files.delete(pending);
        } else if (fields.group(4).equals(currentHash)) {
            Path visible = dir.resolve(fields.group(1) + ".sav");
            if (Files.exists(visible)) throw new IOException("Restore history already contains this pending backup name.");
            Files.move(pending, visible, StandardCopyOption.ATOMIC_MOVE);
        } else {
            throw new IOException("Save changed outside ROM Shelf. The pending backup was retained.");
        }
        syncDirectory(dir);
    }

    private static String[] pendingNames(Path dir, String key) throws IOException {
        if (Files.notExists(dir)) return new String[0];
        String[] names = dir.toFile().list((folder, name) ->
            name.contains("_" + key + ".") && name.endsWith(".pending"));
        if (names == null) throw new IOException("Cannot read the save backup journal");
        return names;
    }

    private static void syncDirectory(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static String digest(byte[] bytes) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(bytes));
        }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}

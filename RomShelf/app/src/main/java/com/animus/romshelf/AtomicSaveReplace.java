package com.animus.romshelf;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;

/** Publishes a verified replacement without opening the live save for writing. */
final class AtomicSaveReplace {
    interface Backup { void retain(byte[] original) throws Exception; }
    interface Move { void publish(Path stage, Path target) throws IOException; }

    private AtomicSaveReplace() {}

    static void replace(Path target, byte[] original, byte[] replacement, Backup backup) throws Exception {
        replace(target, original, replacement, backup, (stage, destination) ->
            Files.move(stage, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
    }

    static void replace(Path target, byte[] original, byte[] replacement, Backup backup, Move move) throws Exception {
        if (original.length == 0 || replacement.length == 0) throw new IOException("Save is empty");
        if (!matches(target, original)) throw new IOException("The destination save has changed. Close the emulator and review the replacement again.");
        if (MessageDigest.isEqual(original, replacement)) return;

        Path stage = Files.createTempFile(target.getParent(), "rom-shelf-save-", ".partial");
        try {
            try (FileOutputStream output = new FileOutputStream(stage.toFile())) {
                output.write(replacement);
                output.getFD().sync();
            }
            if (!matches(stage, replacement)) throw new IOException("Staged save failed verification");
            backup.retain(original);
            if (!matches(target, original)) throw new IOException("The destination save changed during replacement. Close the emulator and try again.");
            move.publish(stage, target);
        } catch (Exception failure) {
            try { Files.deleteIfExists(stage); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static boolean matches(Path path, byte[] expected) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) != expected.length) return false;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[8192];
            int offset = 0;
            for (int count; (count = input.read(buffer)) != -1; offset += count) {
                if (count > expected.length - offset) return false;
                for (int index = 0; index < count; index++) {
                    if (buffer[index] != expected[offset + index]) return false;
                }
            }
            return offset == expected.length;
        }
    }
}

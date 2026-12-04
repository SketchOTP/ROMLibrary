package com.animus.romshelf;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class AtomicSaveReplaceTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static final byte[] PREVIOUS = {1, 2, 3};
    private static final byte[] REPLACEMENT = {4, 5, 6};

    @Test public void replacesOnlyAfterVerifiedStageAndBackup() throws Exception {
        Path target = target();
        Path backup = folder.getRoot().toPath().resolve("backup");
        AtomicSaveReplace.replace(target, PREVIOUS, REPLACEMENT, original -> {
            assertArrayEquals(PREVIOUS, Files.readAllBytes(target));
            Files.write(backup, original);
        }, (stage, destination) -> {
            assertArrayEquals(REPLACEMENT, Files.readAllBytes(stage));
            assertArrayEquals(PREVIOUS, Files.readAllBytes(backup));
            Files.move(stage, destination, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        });
        assertArrayEquals(REPLACEMENT, Files.readAllBytes(target));
        assertEquals(2, folder.getRoot().list().length);
    }

    @Test public void unavailableAtomicMoveLeavesTargetAndBackupUntouched() throws Exception {
        Path target = target();
        Path backup = folder.getRoot().toPath().resolve("backup");
        assertThrows(AtomicMoveNotSupportedException.class, () ->
            AtomicSaveReplace.replace(target, PREVIOUS, REPLACEMENT, original -> Files.write(backup, original),
                (stage, destination) -> { throw new AtomicMoveNotSupportedException("stage", "save", "test"); }));
        assertArrayEquals(PREVIOUS, Files.readAllBytes(target));
        assertArrayEquals(PREVIOUS, Files.readAllBytes(backup));
        assertEquals(2, folder.getRoot().list().length);
    }

    @Test public void backupFailureRefusesOverwriteAndCleansStaging() throws Exception {
        Path target = target();
        assertThrows(IOException.class, () -> AtomicSaveReplace.replace(target, PREVIOUS, REPLACEMENT,
            original -> { throw new IOException("backup unavailable"); },
            (stage, destination) -> { throw new AssertionError("must not publish"); }));
        assertArrayEquals(PREVIOUS, Files.readAllBytes(target));
        assertEquals(1, folder.getRoot().list().length);
    }

    @Test public void saveChangedAfterBackupIsNeverReplaced() throws Exception {
        Path target = target();
        byte[] newer = {7, 8, 9};
        assertThrows(IOException.class, () -> AtomicSaveReplace.replace(target, PREVIOUS, REPLACEMENT,
            original -> Files.write(target, newer),
            (stage, destination) -> { throw new AssertionError("must not replace concurrent save"); }));
        assertArrayEquals(newer, Files.readAllBytes(target));
        assertEquals(1, folder.getRoot().list().length);
    }

    @Test public void identicalSaveIsANoOp() throws Exception {
        Path target = target();
        AtomicSaveReplace.replace(target, PREVIOUS, PREVIOUS,
            original -> { throw new AssertionError("must not make redundant backup"); },
            (stage, destination) -> { throw new AssertionError("must not replace identical save"); });
        assertArrayEquals(PREVIOUS, Files.readAllBytes(target));
    }

    private Path target() throws IOException {
        Path path = folder.getRoot().toPath().resolve("Game.sav");
        return Files.write(path, PREVIOUS);
    }
}

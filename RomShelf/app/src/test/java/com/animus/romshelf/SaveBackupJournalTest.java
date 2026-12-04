package com.animus.romshelf;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class SaveBackupJournalTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private static final String KEY = "shared_saves_012345abcdef";
    private static final String TARGET = "/local/saves/Game.sav";
    private static final byte[] OLD = {1, 2, 3};
    private static final byte[] NEW = {4, 5, 6};
    private static final byte[] PREVIOUS_HISTORY = {10, 11};

    @Test public void failedRestoreRetryUsesOriginalVisibleBackup() throws Exception {
        Path dir = folder.getRoot().toPath();
        Path target = Files.write(dir.resolve("current.bin"), OLD);
        Path visible = Files.write(dir.resolve("1_" + KEY + ".sav"), PREVIOUS_HISTORY);
        assertThrows(IOException.class, () -> AtomicSaveReplace.replace(target, OLD, PREVIOUS_HISTORY,
            original -> SaveBackupJournal.retain(dir, KEY, TARGET, original, PREVIOUS_HISTORY),
            (stage, destination) -> { throw new IOException("swapping failed"); }));
        assertTrue(SaveBackupJournal.hasPending(dir, KEY));
        assertEquals(1, visibleCount(dir));
        SaveBackupJournal.reconcile(dir, KEY, TARGET, Files.readAllBytes(target));
        assertEquals(1, visibleCount(dir));
        assertArrayEquals(PREVIOUS_HISTORY, Files.readAllBytes(visible));
        byte[] retry = Files.readAllBytes(visible);
        AtomicSaveReplace.replace(target, OLD, retry,
            original -> SaveBackupJournal.retain(dir, KEY, TARGET, original, retry));
        SaveBackupJournal.reconcile(dir, KEY, TARGET, Files.readAllBytes(target));
        assertArrayEquals(PREVIOUS_HISTORY, Files.readAllBytes(target));
        assertEquals(2, visibleCount(dir));
        assertEquals(3, dir.toFile().list().length);
    }

    @Test public void restartAfterSuccessfulSwapPublishesThePriorBytes() throws Exception {
        Path dir = folder.getRoot().toPath();
        SaveBackupJournal.retain(dir, KEY, TARGET, OLD, NEW);
        assertEquals(0, visibleCount(dir));
        SaveBackupJournal.reconcile(dir, KEY, TARGET, NEW);
        SaveBackupJournal.reconcile(dir, KEY, TARGET, NEW);
        assertEquals(1, visibleCount(dir));
        String[] names = dir.toFile().list((d, n) -> n.endsWith(".sav"));
        assertNotNull(names);
        assertArrayEquals(OLD, Files.readAllBytes(dir.resolve(names[0])));
    }

    @Test public void externalChangeKeepsPendingBackupAndBlocksAutomaticRecovery() throws Exception {
        Path dir = folder.getRoot().toPath();
        SaveBackupJournal.retain(dir, KEY, TARGET, OLD, NEW);
        assertThrows(IOException.class, () -> SaveBackupJournal.reconcile(dir, KEY, TARGET, new byte[] {42}));
        assertThrows(IOException.class, () -> SaveBackupJournal.reconcile(dir, KEY, "/different/Game.sav", NEW));
        assertEquals(0, visibleCount(dir));
        assertTrue(SaveBackupJournal.hasPending(dir, KEY));
        assertEquals(1, dir.toFile().list().length);
    }

    @Test public void damagedPendingBackupIsKeptOutOfRestoreHistory() throws Exception {
        Path dir = folder.getRoot().toPath();
        SaveBackupJournal.retain(dir, KEY, TARGET, OLD, NEW);
        String[] names = dir.toFile().list((d, n) -> n.endsWith(".pending"));
        assertNotNull(names);
        Files.write(dir.resolve(names[0]), new byte[] {99});
        assertThrows(IOException.class, () -> SaveBackupJournal.reconcile(dir, KEY, TARGET, NEW));
        assertEquals(0, visibleCount(dir));
        assertTrue(SaveBackupJournal.hasPending(dir, KEY));
    }

    private static int visibleCount(Path directory) {
        String[] backupNames = directory.toFile().list((dir, name) -> name.endsWith(".sav"));
        assertNotNull(backupNames);
        return backupNames.length;
    }
}

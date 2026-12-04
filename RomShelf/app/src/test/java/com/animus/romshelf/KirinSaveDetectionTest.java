package com.animus.romshelf;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class KirinSaveDetectionTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void exactDirectoryWinsAndFoldedAliasMustBeUnique() throws IOException {
        File root = temporary.getRoot().getCanonicalFile();
        File accent = temporary.newFolder("Pokémon Adventure").getCanonicalFile();
        assertEquals(accent, KirinLibrary.resolveSaveDirectory(root, "Pokemon Adventure", true));
        assertEquals(accent, KirinLibrary.resolveSaveDirectory(root, "POKE\u0301MON ADVENTURE", true));
        assertNull(KirinLibrary.resolveSaveDirectory(root, "Pokemon Adventure", false));

        temporary.newFolder("Pokèmon Adventure");
        assertNull(KirinLibrary.resolveSaveDirectory(root, "Pokemon Adventure", true));
        assertEquals(accent, KirinLibrary.resolveSaveDirectory(root, "Pokémon Adventure", false));
    }

    @Test public void nestedSameTitleSavesAreReadWithoutCountingMetadataOrBackups() throws IOException {
        File directory = temporary.newFolder("Example").getCanonicalFile();
        File direct = Files.createFile(directory.toPath().resolve("Game.rxdata")).toFile();
        File nested = Files.createDirectory(directory.toPath().resolve("Example")).toFile();
        Files.createFile(directory.toPath().resolve("Settings.rxdata"));
        Files.createFile(nested.toPath().resolve("Scripts.rxdata"));
        Files.createFile(nested.toPath().resolve("Backup_0.rxdata"));
        File unrelated = Files.createDirectory(directory.toPath().resolve("Other Game")).toFile();
        Files.createFile(unrelated.toPath().resolve("Game.rxdata"));
        assertEquals(direct, KirinLibrary.latestSharedSave(directory, "Example"));

        File latest = Files.createFile(nested.toPath().resolve("Game.rxdata")).toFile();
        assertTrue(latest.setLastModified(direct.lastModified() + 10_000));
        assertEquals(latest, KirinLibrary.latestSharedSave(directory, "Example"));
    }

    @Test public void linksAndParentTraversalCannotEscapeSaveRoot() throws IOException {
        File root = temporary.newFolder("Saved Games").getCanonicalFile();
        File other = temporary.newFolder("Other").getCanonicalFile();
        Files.createSymbolicLink(root.toPath().resolve("Example"), other.toPath());
        assertNull(KirinLibrary.resolveSaveDirectory(root, "Example", true));
        assertNull(KirinLibrary.resolveSaveDirectory(root, "..", true));

        File directory = Files.createDirectory(root.toPath().resolve("Second")).toFile();
        File otherSave = Files.createFile(other.toPath().resolve("Game.rxdata")).toFile();
        Files.createSymbolicLink(directory.toPath().resolve("Game.rxdata"), otherSave.toPath());
        assertNull(KirinLibrary.latestSharedSave(directory, "Second"));
    }
}

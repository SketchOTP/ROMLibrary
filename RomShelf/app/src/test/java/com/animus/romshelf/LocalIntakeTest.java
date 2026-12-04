package com.animus.romshelf;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;

public final class LocalIntakeTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    @Test public void reviewListsSourcesAndSeparateDestinations() {
        String description = LocalIntake.describe(
                List.of("Demo.GBA", "Demo.gba.sav"), "ROMs", "Shared saves");
        assertTrue(description.contains("Demo.GBA"));
        assertTrue(description.contains("Demo.gba.sav"));
        assertTrue(description.contains("ROMs"));
        assertTrue(description.contains("Shared saves"));
        assertTrue(description.contains("Existing shared saves stay untouched"));
    }

    @Test public void rejectsUnsupportedFilesAndRequiredFolders() {
        assertThrows(IllegalArgumentException.class,
            () -> LocalIntake.describe(List.of("Demo.ips"), "ROMs", null));
        assertThrows(IllegalArgumentException.class,
            () -> LocalIntake.describe(List.of("Demo.gba"), null, "Saves"));
        assertThrows(IllegalArgumentException.class,
            () -> LocalIntake.describe(List.of("Demo.sav"), "ROMs", null));
    }

    @Test public void patchedOutputUsesPatchNameAndRequiresAnExactFilePair() {
        assertEquals("Cinder.gba", LocalIntake.patchedRomName("Base.GBA", "Cinder.BPS"));
        assertThrows(IllegalArgumentException.class, () -> LocalIntake.patchedRomName("Base.zip", "Cinder.bps"));
        assertThrows(IllegalArgumentException.class, () -> LocalIntake.patchedRomName("Base.gba", ".bps"));
        assertThrows(IllegalArgumentException.class, () -> LocalIntake.patchedRomName("Base.gba", "../Cinder.bps"));
    }

    @Test public void existingSaveIsNeverStagedOrOverwritten() throws Exception {
        Path target = folder.getRoot().toPath().resolve("Demo.sav");
        byte[] original = {1, 2, 3};
        Files.write(target, original);
        assertFalse(LocalIntake.publishNewSave(() -> Files.exists(target),
            () -> { throw new AssertionError("must not stage for an existing save"); },
            () -> { throw new AssertionError("must not promote for an existing save"); }));
        assertArrayEquals(original, Files.readAllBytes(target));
    }

    @Test public void saveAppearingDuringStagingIsPreserved() throws Exception {
        Path target = folder.getRoot().toPath().resolve("Demo.sav");
        byte[] newEmulatorSave = {5, 6, 7};
        assertFalse(LocalIntake.publishNewSave(() -> Files.exists(target), () -> {
            Files.write(target, newEmulatorSave);
        }, () -> { throw new AssertionError("must not promote over a new emulator save"); }));
        assertArrayEquals(newEmulatorSave, Files.readAllBytes(target));
    }

    @Test public void interruptedStageNeverPublishesAnIncompleteSave() throws Exception {
        Path target = folder.getRoot().toPath().resolve("Demo.sav");
        assertThrows(IOException.class, () -> LocalIntake.publishNewSave(() -> Files.exists(target),
            () -> { throw new IOException("interrupted"); },
            () -> { throw new AssertionError("must not promote after stage failure"); }));
        assertFalse(Files.exists(target));
    }

    @Test public void verifiedNewSaveCanBePublished() throws Exception {
        Path target = folder.getRoot().toPath().resolve("Demo.sav");
        Path stage = folder.getRoot().toPath().resolve("intake.partial");
        byte[] source = {9, 8, 7};
        assertTrue(LocalIntake.publishNewSave(() -> Files.exists(target),
            () -> Files.write(stage, source), () -> Files.move(stage, target)));
        assertArrayEquals(source, Files.readAllBytes(target));
        assertFalse(Files.exists(stage));
    }

    @Test public void romOnlyReviewExplainsSaveHandling() {
        assertTrue(LocalIntake.describe(List.of("Demo.gba"), "ROMs", null)
            .contains("No saves were selected."));
    }

    @Test public void saveOnlyDoesNotRequireRomFolder() {
        String description = LocalIntake.describe(List.of("Demo.SAV"), null, "Saves");
        assertTrue(description.contains("Saves"));
    }

    @Test public void fileKindsAreCaseInsensitiveAndRejectEmptyStems() {
        assertEquals(LocalIntake.Kind.ROM, LocalIntake.kind("Demo.ZIP"));
        assertEquals(LocalIntake.Kind.SAVE, LocalIntake.kind("Demo.GBA.SAV"));
        assertThrows(IllegalArgumentException.class, () -> LocalIntake.kind(".gba"));
        assertThrows(IllegalArgumentException.class, () -> LocalIntake.kind("x\ny.gba"));
    }
}

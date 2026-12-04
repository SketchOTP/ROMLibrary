package com.animus.romshelf;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

final class LocalIntake {
    enum Kind { ROM, SAVE }

    private LocalIntake() {}

    @FunctionalInterface
    interface SaveStep {
        void run() throws Exception;
    }

    static boolean publishNewSave(BooleanSupplier collision, SaveStep stage, SaveStep publish)
            throws Exception {
        if (collision.getAsBoolean()) return false;
        stage.run();
        if (collision.getAsBoolean()) return false;
        publish.run();
        return true;
    }

    static Kind kind(String name) {
        if (name == null || !name.matches("(?i)[^/\\\\\\p{Cntrl}]+\\.(gba|zip|sav)")) {
            throw new IllegalArgumentException("Choose .gba or .zip games and optional .sav files");
        }
        return name.toLowerCase(Locale.ROOT).endsWith(".sav") ? Kind.SAVE : Kind.ROM;
    }

    static boolean isPatch(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).endsWith(".bps");
    }

    static String patchedRomName(String baseName, String patchName) {
        if (kind(baseName) != Kind.ROM || !baseName.toLowerCase(Locale.ROOT).endsWith(".gba")
                || !isPatch(patchName) || patchName.length() <= 4) {
            throw new IllegalArgumentException("Select one base .gba and one .bps patch");
        }
        String output = patchName.substring(0, patchName.length() - 4) + ".gba";
        kind(output);
        return output;
    }

    static String describe(List<String> names, String romFolder, String saveFolder) {
        if (names.isEmpty()) throw new IllegalArgumentException("No files selected");
        List<String> roms = new ArrayList<>();
        List<String> saves = new ArrayList<>();
        for (String name : names) {
            (kind(name) == Kind.ROM ? roms : saves).add(name);
        }
        List<String> sections = new ArrayList<>();
        if (!roms.isEmpty()) {
            if (romFolder == null) throw new IllegalArgumentException("Link a writable ROM folder");
            sections.add("ROM folder: " + romFolder + "\n" + String.join("\n", roms)
                + "\nExact duplicates are skipped. A different ROM with the same name gets a numbered filename.");
        }
        if (!saves.isEmpty()) {
            if (saveFolder == null) throw new IllegalArgumentException("Link a writable shared save folder");
            sections.add("Shared save folder: " + saveFolder + "\n" + String.join("\n", saves)
                + "\nExisting shared saves stay untouched. Saves for a failed or renamed ROM are skipped.");
        } else {
            sections.add("No saves were selected.");
        }
        sections.add("Original files stay where they are.");
        return String.join("\n\n", sections);
    }
}

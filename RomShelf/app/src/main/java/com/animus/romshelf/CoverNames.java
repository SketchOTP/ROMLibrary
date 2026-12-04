package com.animus.romshelf;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class CoverNames {
    private CoverNames() { }

    static String exact(String title) {
        return Normalizer.normalize(title, Normalizer.Form.NFC).trim().toLowerCase(Locale.ROOT);
    }

    static <T> void addUnique(Map<String, T> index, Set<String> ambiguous, String filename, T value) {
        String stem = filename.substring(0, filename.lastIndexOf('.'));
        // Earlier ROM Shelf exports appended eight hex digits to the display label.
        String key = exact(stem.replaceFirst("(?i) - [0-9a-f]{8}$", ""));
        if (key.isEmpty() || ambiguous.contains(key)) return;
        if (index.putIfAbsent(key, value) != null) {
            index.remove(key);
            ambiguous.add(key);
        }
    }
}

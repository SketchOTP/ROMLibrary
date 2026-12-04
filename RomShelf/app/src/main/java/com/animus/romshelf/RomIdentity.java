package com.animus.romshelf;

import java.text.Normalizer;
import java.util.Locale;

/** Stable preference key based on ROM bytes, with a URI fallback for unreadable files. */
final class RomIdentity {
    private RomIdentity() { }

    static String key(String fingerprint, String uriKey) {
        if (fingerprint != null && fingerprint.matches("[0-9a-f]{64}")) return "rom_" + fingerprint;
        return uriKey;
    }

    static String titleKey(String title) {
        String key = Normalizer.normalize(title, Normalizer.Form.NFKD)
            .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9]+", " ").trim()
            .replaceFirst("^pokemon ", "").replaceFirst(" version$", "")
            .replace(" ", "");
        if (key.equals("theblackaccordemeraldexpansion") || key.equals("theblackaccord")) return "blackaccord";
        return key;
    }

    static int compareVersions(String left, String right) {
        String[] a = left.replaceFirst("^v", "").split("[^0-9]+");
        String[] b = right.replaceFirst("^v", "").split("[^0-9]+");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            String x = i < a.length ? a[i].replaceFirst("^0+", "") : "";
            String y = i < b.length ? b[i].replaceFirst("^0+", "") : "";
            int order = Integer.compare(x.length(), y.length());
            if (order == 0) order = x.compareTo(y);
            if (order != 0) return order;
        }
        return 0;
    }
}

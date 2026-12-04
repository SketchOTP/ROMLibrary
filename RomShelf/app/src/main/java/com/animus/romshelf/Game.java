package com.animus.romshelf;

import androidx.documentfile.provider.DocumentFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class Game {
    final DocumentFile rom;
    final KirinLibrary kirin;
    final String fileName;
    final String stem;
    String title;
    String version;
    final String uriKey;
    String key;
    String family;
    final List<String> legacyKeys = new ArrayList<>();
    final List<String> saveStems = new ArrayList<>();
    DocumentFile sharedSave;
    long sharedStamp;
    // Estimated from returning from Pizza; Android hides Pizza's actual .stat mtime.
    long pizzaQuickStateStamp;
    long pizzaSessionStamp;
    String fingerprint;
    org.json.JSONObject scheduledRelease;
    boolean newVersion;

    private static final Pattern VERSION = Pattern.compile("(?i)(?<![a-z0-9])v(?:er(?:sion)?)?[ ._-]*(\\d+(?:\\.\\d+){0,3}(?:[-_ ]?(?:alpha|beta|rc)\\d*)?)");
    private static final Pattern PAREN_VERSION = Pattern.compile("(?i)\\((\\d+(?:\\.\\d+){1,3}[ab]?)\\)");
    private static final Pattern REV = Pattern.compile("(?i)\\b(?:rev(?:ision)?\\.?|beta|alpha)\\s*[0-9]+\\b");
    private static final Pattern REGION = Pattern.compile("(?i)\\b(USA|Europe|Japan|World|Australia|Korea)\\b");

    Game(DocumentFile file) {
        rom = file;
        kirin = null;
        fileName = file.getName() == null ? "Untitled.gba" : file.getName();
        stem = fileName.replaceFirst("(?i)\\.(gba|zip)$", "");
        uriKey = FileStore.hash(file.getUri().toString());
        key = uriKey;
        legacyKeys.add(uriKey);
        saveStems.add(stem);
        Matcher v = VERSION.matcher(stem);
        Matcher r = REV.matcher(stem);
        Matcher parenthesized = PAREN_VERSION.matcher(stem);
        String tag = null;
        if (v.find()) tag = "v" + v.group(1).replace(" ", "");
        else if (parenthesized.find()) tag = "v" + parenthesized.group(1);
        else if (r.find()) tag = r.group().trim();
        Matcher region = REGION.matcher(stem);
        String area = region.find() ? region.group(1) : null;
        version = tag == null ? (area == null ? "GBA" : "GBA · " + area) : (area == null ? tag : tag + " · " + area);
        title = cleanTitle(stem);
        family = RomIdentity.titleKey(title);
    }

    Game(KirinLibrary game) {
        kirin = game;
        rom = DocumentFile.fromFile(game.executable);
        title = game.registeredTitle.equalsIgnoreCase("infinitefusion")
            ? "Pokémon Infinite Fusion" : game.registeredTitle.replaceFirst("^Pokemon ", "Pokémon ");
        fileName = game.registeredTitle;
        stem = title;
        uriKey = "kirin_" + FileStore.hash(game.folder.getAbsolutePath());
        key = uriKey;
        version = game.localVersion();
        family = "";
    }

    static String cleanTitle(String input) {
        String s = input.replaceFirst("(?i)\\.(gba|zip)$", "");
        s = s.replaceAll("(?i)^\\s*\\d{3,6}\\s*[-_.]\\s*", "");
        s = s.replaceAll("(?i)\\([^)]*\\)", " ").replaceAll("\\[[^]]*]", " ");
        s = s.replaceAll("(?i)(?<![a-z])v(?:er(?:sion)?)?[ ._-]*\\d+(?:\\.\\d+){0,3}(?:[-_ ]?(?:alpha|beta|rc)\\d*)?", " ");
        s = s.replaceAll("(?i)\\b(?:final|patched|clean|fixed|no-intro|decrypted|multilang|dump|release)\\b", " ");
        s = s.replace('_', ' ').replaceAll("(?<=[a-z])(?=[A-Z])", " ");
        s = s.replaceAll("\\s*[-]+\\s*", " - ").replaceAll("\\s+", " ").replaceAll("(?:\\s*-\\s*)+$", "").trim();
        if (s.length() == 0) return input;
        StringBuilder b = new StringBuilder();
        for (String word : s.split(" ")) {
            if (b.length() > 0) b.append(' ');
            if (word.length() == 0) continue;
            if (word.equals("-")) { b.append(word); continue; }
            String lower = word.toLowerCase(Locale.ROOT);
            if (lower.equals("gba") || lower.equals("dx") || lower.equals("rpg") || lower.equals("nes")) b.append(lower.toUpperCase(Locale.ROOT));
            else if (lower.equals("pokemon")) b.append("Pokémon");
            else if (word.matches("[IVX]{2,5}")) b.append(word);
            else b.append(Character.toUpperCase(lower.charAt(0))).append(lower.substring(1));
        }
        return b.toString().replace(" - The ", ": The ").trim();
    }

    void alias(Game other) {
        if (!other.key.equals(key) && !legacyKeys.contains(other.key)) legacyKeys.add(other.key);
        for (String oldKey : other.legacyKeys) if (!legacyKeys.contains(oldKey)) legacyKeys.add(oldKey);
    }

    String familyKey() { return family.isEmpty() ? key : "family_" + family; }

    void setFingerprint(String digest) {
        fingerprint = digest;
        key = RomIdentity.key(digest, uriKey);
    }

    Game copyForSaveRefresh() {
        Game copy = kirin == null ? new Game(rom) : new Game(kirin);
        copy.key = key;
        copy.family = family;
        copy.title = title;
        copy.version = version;
        copy.fingerprint = fingerprint;
        copy.scheduledRelease = scheduledRelease;
        copy.newVersion = newVersion;
        copy.pizzaQuickStateStamp = pizzaQuickStateStamp;
        copy.pizzaSessionStamp = pizzaSessionStamp;
        copy.saveStems.clear(); copy.saveStems.addAll(saveStems);
        copy.legacyKeys.clear(); copy.legacyKeys.addAll(legacyKeys);
        return copy;
    }

    static long newestActivityTime(long batterySaveMillis, long pizzaQuickStateMillis, long pizzaSessionMillis) {
        return Math.max(Math.max(Math.max(0, batterySaveMillis), Math.max(0, pizzaQuickStateMillis)),
            Math.max(0, pizzaSessionMillis));
    }
    long lastPlayedEstimate() { return newestActivityTime(sharedStamp, pizzaQuickStateStamp, pizzaSessionStamp); }
    String activitySource() {
        if (kirin != null) return sharedSave == null ? "No activity found" : "Kirin save";
        if (pizzaQuickStateStamp > 0 && pizzaQuickStateStamp >= Math.max(sharedStamp, pizzaSessionStamp)) return "Pizza quickstate estimate";
        if (pizzaSessionStamp > sharedStamp) return "Pizza session";
        if (sharedStamp >= pizzaSessionStamp && sharedStamp > 0) return "Battery save";
        return pizzaSessionStamp > 0 ? "Pizza session" : "No activity found";
    }
    String saveStatus() { return sharedSave != null ? "SAVED" : "SAVE NOT FOUND"; }
    String nameForSave() { return stem + ".sav"; }
    String keyForSave() { return stem.toLowerCase(Locale.ROOT); }
}

package com.animus.romshelf;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Environment;
import androidx.documentfile.provider.DocumentFile;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilenameFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class KirinLibrary {
    static final String PACKAGE = "com.gmax.kirin";
    static final String ACTION = PACKAGE + ".action.LAUNCH_GAME_SHORTCUT";
    private static final int MAX_REGISTRY = 256 * 1024;
    final File folder;
    final File executable;
    final String registeredTitle;
    final File icon;
    final File saves;
    private final boolean allowSaveAlias;

    private KirinLibrary(File folder, File executable, String title, File icon, File saves,
                         boolean allowSaveAlias) {
        this.folder = folder;
        this.executable = executable;
        registeredTitle = title;
        this.icon = icon;
        this.saves = saves;
        this.allowSaveAlias = allowSaveAlias;
    }

    static List<Game> scan() {
        List<Game> games = new ArrayList<>();
        if (!RomUpdates.canInstall()) return games;
        try {
            File storage = Environment.getExternalStorageDirectory().getCanonicalFile();
            File kirin = new File(storage, "Kirin");
            File registry = new File(kirin, "game-library.json");
            try (FileInputStream input = new FileInputStream(registry)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                RomUpdates.transfer(input, bytes, MAX_REGISTRY, () -> false);
                JSONArray records = new JSONArray(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                Map<String, Integer> saveTitleCounts = new HashMap<>();
                for (int i = 0; i < records.length(); i++) {
                    JSONObject entry = records.optJSONObject(i);
                    if (entry == null) continue;
                    String title = entry.optString("title").trim();
                    if (safeName(title)) saveTitleCounts.merge(saveDirectoryKey(title), 1, Integer::sum);
                }
                Set<File> folders = new HashSet<>();
                for (int i = 0; i < records.length(); i++) {
                    try {
                        JSONObject entry = records.getJSONObject(i);
                        String title = entry.getString("title").trim();
                        if (!safeName(title)) continue;
                        File registered = new File(entry.getString("path"));
                        File folder = registered.getCanonicalFile();
                        String exeName = entry.optString("executableName", "Game.exe");
                        if (!safeName(exeName) || !folder.toPath().startsWith(storage.toPath()) ||
                            folder.equals(storage) || !registered.equals(folder) || !folders.add(folder)) continue;
                        File executable = new File(folder, exeName);
                        if (!executable.equals(executable.getCanonicalFile())) continue;
                        File icon = new File(entry.optString("iconPath")).getCanonicalFile();
                        if (!icon.toPath().startsWith(folder.toPath()) || !icon.isFile()) icon = null;
                        File saveRoot = new File(kirin, "Saved Games");
                        File saves = new File(saveRoot, title);
                        boolean allowSaveAlias = saveTitleCounts.getOrDefault(saveDirectoryKey(title), 0) == 1;
                        KirinLibrary game = new KirinLibrary(folder, executable, title, icon, saves, allowSaveAlias);
                        if (executable.isFile() || KirinUpdate.hasRecovery(game)) games.add(new Game(game));
                    } catch (IOException | org.json.JSONException invalidRecord) { }
                }
            }
        } catch (IOException | org.json.JSONException | SecurityException unavailable) { }
        return games;
    }

    static boolean safeName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..") &&
            name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf(0) < 0;
    }

    String localVersion() {
        try {
            String name = switch (registeredTitle) {
                case "infinitefusion" -> "Data/VERSION";
                case "Pokemon GS Vitro" -> "version.txt";
                case "Pokemon Reborn" -> "Scripts/Reborn/Bootstrap.rb";
                case "Pokemon Rejuvenation" -> "Scripts/Rejuv/Bootstrap.rb";
                case "Pokemon Infinity" -> "README.txt";
                case "Pokemon Soulstones" -> "Version tracker.txt";
                default -> "";
            };
            File file = new File(folder, name);
            String version = "";
            if (file.isFile() && (registeredTitle.equals("Pokemon Reborn")
                    || registeredTitle.equals("Pokemon Rejuvenation"))) {
                String prefix = registeredTitle.equals("Pokemon Rejuvenation") ? "GAME_VERSION = " : "GAMEVERSION = ";
                try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(file.toPath())) {
                    for (int i = 0; i < 12; i++) {
                        String line = reader.readLine();
                        if (line == null) break;
                        if (!line.startsWith(prefix)) continue;
                        version = line.substring(prefix.length()).trim().replace("'", "").replace("\"", "");
                        break;
                    }
                }
            } else if (file.isFile() && (registeredTitle.equals("Pokemon Infinity")
                    || registeredTitle.equals("Pokemon Soulstones"))) {
                java.util.regex.Pattern release = java.util.regex.Pattern.compile(registeredTitle.equals("Pokemon Soulstones")
                    ? "^Patch\\s+(\\d+(?:\\.\\d+){1,3})\\s*$"
                    : "=+\\[\\s*(\\d+(?:\\.\\d+){1,3})\\s*\\]=+");
                try (java.io.BufferedReader reader = java.nio.file.Files.newBufferedReader(
                        file.toPath(), StandardCharsets.ISO_8859_1)) {
                    for (int i = 0; i < 20; i++) {
                        String line = reader.readLine();
                        if (line == null) break;
                        java.util.regex.Matcher match = release.matcher(line);
                        if (match.find()) {
                            version = match.group(1);
                            break;
                        }
                    }
                }
            } else if (file.isFile() && file.length() <= 4096) {
                version = new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim();
            } else if (registeredTitle.equals("Pokemon Z")) {
                java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(?i) v(\\d+(?:\\.\\d+){1,3})$").matcher(folder.getName());
                if (matcher.find()) version = matcher.group(1);
            }
            if (version.matches("[vV]?\\d+(?:\\.\\d+){1,3}")) return "v" + version.replaceFirst("^[vV]", "");
        } catch (IOException unavailable) { }
        return "Kirin";
    }

    File artwork() {
        String local = switch (registeredTitle) {
            case "infinitefusion" -> "Graphics/Titles/gen1_bg_logo.png";
            case "Pokemon GS Vitro" -> "Graphics/Titles/title.png";
            case "Pokemon Myth 2" -> "Graphics/Titles/title.png";
            case "Pokemon Anil" -> "1. Custom Steam and JoiPlay Covers/Indigo_Cover.png";
            case "Pokemon Z" -> "Graphics/Titles/armaTitulo.png";
            case "Pokemon Reborn" -> "icon.png";
            default -> "";
        };
        File cover = new File(folder, local);
        return cover.isFile() ? cover : icon;
    }

    Intent launchIntent(PackageManager packages) {
        Intent launcher = packages.getLaunchIntentForPackage(PACKAGE);
        if (launcher == null || launcher.getComponent() == null)
            throw new ActivityNotFoundException("Kirin is unavailable");
        return new Intent(ACTION).setComponent(launcher.getComponent())
            .putExtra("shortcut_game_path", folder.getAbsolutePath())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    DocumentFile latestSave() {
        File directory = resolveSaveDirectory(saves.getParentFile(), registeredTitle, allowSaveAlias);
        File latest = latestSharedSave(directory, registeredTitle);
        if (latest == null) {
            latest = switch (registeredTitle) {
                case "Pokemon Anil" -> latestSaveIn(folder, (dir, name) -> name.matches("Partida [0-9]+[.]rxdata"));
                case "Pokemon Reborn" -> latestSaveIn(new File(folder, "Save Data"),
                    (dir, name) -> name.matches("Game(?:_[0-9]+)?[.](?:rxdata|dat)"));
                default -> null;
            };
        }
        return latest == null ? null : DocumentFile.fromFile(latest);
    }

    static File resolveSaveDirectory(File root, String title, boolean allowAlias) {
        if (!safeName(title) || !isRealDirectory(root)) return null;
        File exact = new File(root, title);
        if (isRealDirectory(exact)) return exact;
        if (!allowAlias) return null;
        String expected = saveDirectoryKey(title);
        File[] folders = root.listFiles((dir, name) -> expected.equals(saveDirectoryKey(name)));
        File match = null;
        if (folders != null) {
            for (File candidate : folders) {
                if (!isRealDirectory(candidate)) continue;
                if (match != null) return null;
                match = candidate;
            }
        }
        return match;
    }

    private static String saveDirectoryKey(String title) {
        return Normalizer.normalize(title, Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }

    static File latestSharedSave(File directory, String title) {
        if (directory == null) return null;
        FilenameFilter liveSave = (dir, name) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            return lower.endsWith(".rxdata") && !lower.startsWith("backup_")
                && !lower.equals("settings.rxdata") && !lower.equals("scripts.rxdata");
        };
        File latest = latestSaveIn(directory, liveSave);
        File nested = resolveSaveDirectory(directory, title, true);
        if (nested != null) {
            File nestedSave = latestSaveIn(nested, liveSave);
            if (nestedSave != null && (latest == null || nestedSave.lastModified() > latest.lastModified()))
                latest = nestedSave;
        }
        return latest;
    }

    private static boolean isRealDirectory(File file) {
        return file.isDirectory() && isCanonical(file);
    }

    private static boolean isCanonical(File file) {
        try {
            return file.equals(file.getCanonicalFile());
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static File latestSaveIn(File folder, FilenameFilter filter) {
        if (!isRealDirectory(folder)) return null;
        File[] items = folder.listFiles(filter);
        File latest = null;
        if (items != null) {
            for (File item : items) {
                if (item.isFile() && isCanonical(item) && (latest == null || item.lastModified() > latest.lastModified())) latest = item;
            }
        }
        return latest;
    }
}

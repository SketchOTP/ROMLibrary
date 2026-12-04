package com.animus.romshelf;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

final class GameLog {
    private static final int LIMIT = 512 * 1024;
    private static final String FILENAME = "game-log.json";
    private final AtomicFile history;
    private final File export;
    private final File inputFolder;

    GameLog(Context context) {
        history = new AtomicFile(new File(context.getFilesDir(), FILENAME));
        File external = context.getExternalFilesDir(null);
        export = external == null ? null : new File(external, FILENAME);
        inputFolder = new File(Environment.getExternalStorageDirectory(), "Johnemulators/GBA/game");
    }

    static boolean eligible(String status, boolean visible, int explicitRating) {
        return status.equals("active") && visible && (explicitRating == 1 || explicitRating == 2);
    }

    static String status(boolean active, boolean removed) {
        if (active) return "active";
        return removed ? "removed" : "historical";
    }

    void invalidateExport() throws IOException {
        if (export != null) {
            write(new AtomicFile(export), bytes("{\"schema\":1,\"available\":false,\"games\":[]}\n"));
        }
    }

    List<JSONObject> update(List<Game> visible, List<Game> candidates, SharedPreferences ratings,
                            ToIntFunction<Game> effectiveRating) throws IOException, JSONException {
        String prior = readHistory();
        JSONArray old = prior.isEmpty() ? new JSONArray() : new JSONObject(prior).getJSONArray("games");
        Map<String, JSONObject> log = new LinkedHashMap<>();
        for (JSONObject entry : rows(old)) {
            log.put(identity(entry), entry);
            entry.put("status", status(false, "removed".equals(entry.optString("status"))))
                .put("visible", false).put("eligible", false);
        }
        Map<String, ?> ratingsSnapshot = ratings.getAll();
        for (Game game : candidates) record(log, game, false, ratingsSnapshot, effectiveRating);
        for (Game game : visible) record(log, game, true, ratingsSnapshot, effectiveRating);
        for (JSONObject seed : rows(input("rom-shelf-game-history.json"))) {
            String id = identity(seed);
            JSONObject entry = uniqueKnownEntry(log, seed);
            if (entry != null) {
                JSONObject placeholder = log.remove(id);
                if (placeholder != null) mergeSources(entry, placeholder.optJSONArray("sources"));
            } else {
                entry = log.get(id);
            }
            if (entry == null) {
                String platform = seed.getString("platform");
                String name = seed.getString("name");
                entry = new JSONObject().put("platform", platform).put("name", name)
                    .put("title", platform.equals("gba") ? Game.cleanTitle(name) : name)
                    .put("rating", -1).put("explicitRating", -1).put("status", "historical")
                    .put("visible", false).put("eligible", false);
                log.put(id, entry);
            }
            mergeSources(entry, seed.optJSONArray("sources"));
        }
        for (JSONObject row : rows(input("rom-shelf-game-removed.json"))) {
            JSONObject entry = row.optString("path").isEmpty() ? uniqueKnownEntry(log, row) : log.get(identity(row));
            if (entry != null && !"active".equals(entry.optString("status"))) entry.put("status", "removed");
        }
        List<JSONObject> result = new ArrayList<>(log.values());
        result.sort((a, b) -> {
            int byTitle = String.CASE_INSENSITIVE_ORDER.compare(a.optString("title"), b.optString("title"));
            if (byTitle != 0) return byTitle;
            int byName = a.optString("name").compareTo(b.optString("name"));
            return byName == 0 ? identity(a).compareTo(identity(b)) : byName;
        });
        JSONObject data = new JSONObject().put("schema", 1).put("games", new JSONArray(result));
        String serialized = data.toString() + "\n";
        if (!prior.equals(serialized)) write(history, bytes(serialized));
        if (export == null) throw new IOException("Game Log export folder is unavailable");
        data.put("available", true).put("scanTimeMillis", System.currentTimeMillis());
        write(new AtomicFile(export), bytes(data.toString() + "\n"));
        return result;
    }

    private static void record(Map<String, JSONObject> log, Game game, boolean visible,
                               Map<String, ?> ratings, ToIntFunction<Game> effectiveRating) throws JSONException {
        String platform = game.kirin == null ? "gba" : "kirin";
        String path = game.kirin == null ? game.rom.getUri().toString() : game.kirin.folder.getAbsolutePath();
        String fingerprint = game.fingerprint == null ? "" : game.fingerprint;
        String id = exactKey(platform, game.fileName, path, fingerprint);
        JSONObject entry = log.containsKey(id) ? log.get(id) : new JSONObject();
        Object stored = ratings.get("rating_" + game.familyKey());
        int explicit = stored instanceof Integer value && value >= 0 && value <= 5 ? value : -1;
        entry.put("platform", platform).put("name", game.fileName).put("title", game.title)
            .put("version", game.version).put("familyKey", game.familyKey())
            .put("fingerprint", fingerprint).put("path", path)
            .put("status", status(true, false)).put("visible", visible).put("explicitRating", explicit)
            .put("rating", effectiveRating.applyAsInt(game)).put("eligible", eligible("active", visible, explicit));
        mergeSources(entry, new JSONArray().put(game.kirin == null ? "ROM Shelf scan" : "Kirin registration"));
        log.put(id, entry);
    }

    private static void mergeSources(JSONObject entry, JSONArray additions) throws JSONException {
        Set<String> sources = new java.util.LinkedHashSet<>();
        JSONArray prior = entry.optJSONArray("sources");
        if (prior != null) for (int i = 0; i < prior.length(); i++) sources.add(prior.getString(i));
        if (additions != null) {
            for (int i = 0; i < additions.length(); i++) {
                String source = additions.getString(i);
                if (!source.trim().isEmpty() && source.length() <= 250) sources.add(source);
            }
        }
        entry.put("sources", new JSONArray(sources));
    }

    static String exactKey(String platform, String name, String path, String fingerprint) {
        return platform + "\0" + name + "\0" + path + "\0" + fingerprint;
    }

    private static String identity(JSONObject entry) {
        return exactKey(entry.optString("platform"), entry.optString("name"),
            entry.optString("path"), entry.optString("fingerprint"));
    }

    private static JSONObject uniqueKnownEntry(Map<String, JSONObject> log, JSONObject query) {
        JSONObject matched = null;
        for (JSONObject row : log.values()) {
            if (row.optString("path").isEmpty()
                || !row.optString("platform").equals(query.optString("platform"))
                || !row.optString("name").equals(query.optString("name"))) continue;
            if (matched != null) return null;
            matched = row;
        }
        return matched;
    }

    private static List<JSONObject> rows(JSONArray array) throws JSONException {
        List<JSONObject> rows = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.getJSONObject(i);
            String platform = item.getString("platform");
            String name = item.getString("name");
            if ((!platform.equals("gba") && !platform.equals("kirin")) || name.trim().isEmpty() || name.length() > 250)
                throw new JSONException("Invalid Game Log identity");
            rows.add(item);
        }
        return rows;
    }

    private JSONArray input(String filename) throws IOException, JSONException {
        try { return new JSONArray(readFile(new File(inputFolder, filename))); }
        catch (FileNotFoundException optional) { return new JSONArray(); }
    }

    private String readHistory() throws IOException {
        try (FileInputStream stream = history.openRead()) { return read(stream); }
        catch (FileNotFoundException missing) { return ""; }
    }

    private static String readFile(File file) throws IOException {
        try (FileInputStream stream = new FileInputStream(file)) { return read(stream); }
    }

    private static String read(FileInputStream stream) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        RomUpdates.transfer(stream, bytes, LIMIT, () -> false);
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String data) throws IOException {
        byte[] encoded = data.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > LIMIT) throw new IOException("Game Log exceeds its size limit");
        return encoded;
    }

    private static void write(AtomicFile target, byte[] bytes) throws IOException {
        FileOutputStream output = target.startWrite();
        try {
            output.write(bytes);
            output.getFD().sync();
            target.finishWrite(output);
        } catch (IOException failure) {
            target.failWrite(output);
            throw failure;
        }
    }
}

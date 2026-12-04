package com.animus.romshelf;

import android.os.Environment;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

final class CommunityRatings {
    record Review(int stars, String summary, String checked, String version, String sources) {}

    static Map<String, Review> read() {
        File file = new File(Environment.getExternalStorageDirectory(),
            "Johnemulators/GBA/game/rom-shelf-community-reviews.json");
        try (FileInputStream input = new FileInputStream(file)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            RomUpdates.transfer(input, bytes, 512 * 1024, () -> false);
            JSONObject index = new JSONObject(bytes.toString(StandardCharsets.UTF_8.name()));
            if (index.getInt("schema") != 1) return Map.of();
            String checked = index.getString("checked");
            JSONArray entries = index.getJSONArray("games");
            Map<String, Review> reviews = new HashMap<>();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                int stars = entry.getInt("stars");
                if (stars < 0 || stars > 5) continue;
                JSONArray sources = entry.getJSONArray("sources");
                StringBuilder links = new StringBuilder();
                for (int j = 0; j < sources.length(); j++) {
                    JSONObject source = sources.getJSONObject(j);
                    String url = source.getString("url");
                    if (url.startsWith("https://")) {
                        links.append("\n\n").append(source.getString("title")).append('\n').append(url);
                    }
                }
                reviews.put(entry.getString("platform") + ":" + entry.getString("name"),
                    new Review(stars, entry.getString("summary"), entry.optString("checked", checked),
                        entry.optString("reviewedVersion"), links.toString()));
            }
            return reviews;
        } catch (IOException | JSONException | SecurityException unreadable) {
            return Map.of();
        }
    }

    static String key(Game game) {
        return game.kirin == null ? "gba:" + game.fileName : "kirin:" + game.kirin.registeredTitle;
    }
}

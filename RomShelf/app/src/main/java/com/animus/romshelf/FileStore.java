package com.animus.romshelf;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import androidx.documentfile.provider.DocumentFile;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

final class FileStore {
    static final String ROMS = "roms", SHARED = "shared_saves", JOHN = "john", PIZZA = "pizza";
    private static final Object SAVE_REPLACEMENT_LOCK = new Object();
    private static final int MAX_SCAN = 3500;
    private static final int MAX_SAVE_BYTES = 8 * 1024 * 1024;
    private static final long MAX_ROM_FILE_BYTES = 128L * 1024L * 1024L;
    private final Context context;
    private final SharedPreferences prefs;
    private int duplicateCount;
    private volatile boolean sharedSaveScanAvailable;
    private List<Game> romCandidates = new ArrayList<>();
    private String receiptSnapshot = "";
    int duplicateCount() { return duplicateCount; }

    FileStore(Context c) {
        context = c.getApplicationContext();
        prefs = context.getSharedPreferences("rom_shelf", Context.MODE_PRIVATE);
    }

    Uri getUri(String key) {
        if (ROMS.equals(key)) {
            String roms = prefs.getString("folder_" + ROMS, null);
            return roms == null ? null : Uri.parse(roms);
        }
        // One selected battery-save directory is canonical for both emulators.
        // Older installs may have only the John GBA or Pizza Boy tree saved.
        String s = prefs.getString("folder_" + SHARED, null);
        if (s == null) s = prefs.getString("folder_" + JOHN, null);
        if (s == null) s = prefs.getString("folder_" + PIZZA, null);
        return s == null ? null : Uri.parse(s);
    }

    void saveUri(String key, Uri uri) {
        prefs.edit().putString("folder_" + key, uri.toString()).apply();
    }

    DocumentFile folder(String key) {
        Uri uri = getUri(key);
        return uri == null ? null : DocumentFile.fromTreeUri(context, uri);
    }

    private String readInstallReceipts(DocumentFile root) {
        DocumentFile receipt = root == null ? null : root.findFile("rom-shelf-installed.json");
        if (receipt == null) return "";
        try (InputStream input = context.getContentResolver().openInputStream(receipt.getUri())) {
            if (input == null) return "";
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (output.size() + count > 64 * 1024) return "";
                output.write(buffer, 0, count);
            }
            return output.toString("UTF-8");
        } catch (Exception unavailable) { return ""; }
    }

    boolean installReceiptsChanged() {
        return !receiptSnapshot.equals(readInstallReceipts(folder(ROMS)));
    }

    List<Game> scan() {
        List<Game> scanned = new ArrayList<>();
        duplicateCount = 0;
        DocumentFile roms = folder(ROMS);
        receiptSnapshot = readInstallReceipts(roms);
        org.json.JSONObject receipts;
        try { receipts = new org.json.JSONObject(receiptSnapshot); }
        catch (org.json.JSONException invalid) { receipts = new org.json.JSONObject(); }
        romCandidates = scanned;
        if (roms != null) walkRoms(roms, scanned, 0, new int[] {0});
        scanned.sort(Comparator.comparing(g -> g.rom.getUri().toString()));
        RomUpdates updates = new RomUpdates(context);
        for (Game g : scanned) {
            g.setFingerprint(romDigest(g));
            org.json.JSONObject installed = receipts.optJSONObject(g.fileName);
            if (installed != null && installed.optString("sha256").equals(g.fingerprint)
                    && installed.optString("version").matches("v[0-9]+(?:\\.[0-9]+){1,3}")) {
                g.scheduledRelease = installed;
                addPriorIdentities(g, installed.optJSONArray("previous"), roms.getUri());
            }
            updates.applyIdentity(g);
            migrateIdentity(g);
            g.title = prefs.getString("title_" + g.key, g.title);
            g.version = prefs.getString("version_" + g.key, g.version);
        }
        return refreshSaveState();
    }

    private void addPriorIdentities(Game game, org.json.JSONArray previous, Uri root) {
        if (previous == null) return;
        for (int i = 0; i < previous.length(); i++) {
            org.json.JSONObject entry = previous.optJSONObject(i);
            if (entry == null) continue;
            String sha = entry.optString("sha256");
            String name = entry.optString("filename");
            if (!sha.matches("[0-9a-f]{64}") || name.isEmpty() || name.contains("/")) continue;
            game.legacyKeys.add(RomIdentity.key(sha, ""));
            String folderId = android.provider.DocumentsContract.getDocumentId(root);
            Uri oldUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(root, folderId + "/" + name);
            game.legacyKeys.add(hash(oldUri.toString()));
        }
    }

    private static int groupRoot(int[] parents, int index) {
        while (parents[index] != index) {
            parents[index] = parents[parents[index]];
            index = parents[index];
        }
        return index;
    }

    private static void joinDuplicate(Map<String, Integer> seen, String key, int[] parents, int i) {
        if (key == null || key.isEmpty()) return;
        Integer previous = seen.putIfAbsent(key, i);
        if (previous != null) parents[groupRoot(parents, i)] = groupRoot(parents, previous);
    }

    private List<Game> groupGames(List<Game> candidates) {
        int[] parents = new int[candidates.size()];
        Map<String, Integer> titles = new HashMap<>();
        Map<String, Integer> hashes = new HashMap<>();
        for (int i = 0; i < candidates.size(); i++) {
            parents[i] = i;
            Game game = candidates.get(i);
            joinDuplicate(titles, game.family, parents, i);
            joinDuplicate(hashes, game.fingerprint, parents, i);
        }
        Map<Integer, List<Game>> groups = new LinkedHashMap<>();
        for (int i = 0; i < candidates.size(); i++)
            groups.computeIfAbsent(groupRoot(parents, i), key -> new ArrayList<>()).add(candidates.get(i));
        Comparator<Game> winner = Comparator.comparingLong((Game game) -> game.sharedStamp)
            .thenComparing(game -> game.sharedSave != null)
            .thenComparing(game -> game.scheduledRelease != null)
            .thenComparing(game -> game.version, RomIdentity::compareVersions);
        List<Game> results = new ArrayList<>();
        for (List<Game> group : groups.values()) {
            Game best = java.util.Collections.max(group, winner);
            for (Game game : group) if (game != best) best.alias(game);
            best.family = group.stream().map(game -> game.family).filter(key -> !key.isEmpty())
                .min(String::compareTo).orElse("");
            results.add(best);
        }
        duplicateCount = candidates.size() - results.size();
        return results;
    }

    List<Game> scanForUpdates() {
        List<Game> games = new ArrayList<>();
        DocumentFile root = folder(ROMS);
        if (root != null) walkRoms(root, games, 0, new int[] {0});
        RomUpdates updates = new RomUpdates(context);
        for (Game game : games) {
            if (!updates.isTracked(game)) continue;
            game.setFingerprint(romDigest(game));
            updates.applyIdentity(game);
            game.title = prefs.getString("title_" + game.key, game.title);
        }
        games.addAll(KirinLibrary.scan());
        return games;
    }

    private void migrateIdentity(Game game) {
        String stableKey = game.key;
        if (!stableKey.equals(game.uriKey)) {
            migrateString("title_" + game.uriKey, "title_" + stableKey);
            migrateString("version_" + game.uriKey, "version_" + stableKey);
        }
        String oldDigest = "sha_" + game.uriKey;
        if (prefs.contains(oldDigest)) prefs.edit().remove(oldDigest).apply();
    }

    private void migrateString(String oldKey, String newKey) {
        if (prefs.contains(newKey)) return;
        String old = prefs.getString(oldKey, "");
        if (!old.isEmpty()) prefs.edit().putString(newKey, old).apply();
    }

    List<Game> gameLogCandidates() {
        return new ArrayList<>(romCandidates);
    }

    List<Game> refreshSaveState() {
        List<Game> candidates = new ArrayList<>();
        for (Game original : romCandidates) {
            Game game = original.copyForSaveRefresh();
            game.title = prefs.getString("title_" + game.key, game.title);
            game.version = prefs.getString("version_" + game.key, game.version);
            candidates.add(game);
        }
        applySaveState(candidates, loadSaveMaps());
        List<Game> selected = groupGames(candidates);
        RomUpdates updates = new RomUpdates(context);
        for (Game game : selected) updates.refreshNewVersion(game, this);
        for (Game game : KirinLibrary.scan()) {
            game.title = prefs.getString("title_" + game.key, game.title);
            game.version = prefs.getString("version_" + game.key, game.version);
            game.sharedSave = game.kirin.latestSave();
            game.sharedStamp = game.sharedSave == null ? 0 : game.sharedSave.lastModified();
            updates.refreshNewVersion(game, this);
            selected.add(game);
        }
        return selected;
    }

    static final class SaveSnapshot {
        final String sha256;
        final long modified;

        SaveSnapshot(String sha256, long modified) {
            this.sha256 = sha256;
            this.modified = modified;
        }
    }

    SaveSnapshot readSaveSnapshot(DocumentFile save, boolean kirin) {
        if (!kirin && getUri(SHARED) == null) return new SaveSnapshot("", 0);
        if (save == null) return new SaveSnapshot("none", 0);
        try (InputStream input = context.getContentResolver().openInputStream(save.getUri())) {
            if (input != null && save.length() <= MAX_SAVE_BYTES) {
                long before = save.lastModified();
                String hash = GbaRomDigest.digest(input, false);
                if (hash != null && before == save.lastModified()) return new SaveSnapshot(hash, before);
            }
        } catch (Exception unavailable) { }
        return new SaveSnapshot("", 0);
    }

    SaveSnapshot captureSaveBeforeUpdate(Game game) {
        Game candidate = game.copyForSaveRefresh();
        applySaveState(java.util.Collections.singletonList(candidate), loadSaveMaps());
        return readSaveSnapshot(candidate.sharedSave, false);
    }

    private Map<String, Map<String, DocumentFile>> loadSaveMaps() {
        Map<String, Map<String, DocumentFile>> result = new HashMap<>();
        DocumentFile directory = folder(SHARED);
        if (directory == null) directory = adjacentSharedSaveFolder();
        sharedSaveScanAvailable = directory != null && directory.isDirectory() && directory.canRead();
        result.put(SHARED, findSaves(sharedSaveScanAvailable ? directory : null, SHARED));
        return result;
    }

    boolean sharedSaveScanAvailable() { return sharedSaveScanAvailable; }

    // Discovery only. Manual writes still require a separately selected SAF folder.
    private DocumentFile adjacentSharedSaveFolder() {
        Uri root = getUri(ROMS);
        if (root == null || !RomUpdates.canInstall() ||
                !"com.android.externalstorage.documents".equals(root.getAuthority())) return null;
        try {
            Path volume = Environment.getExternalStorageDirectory().getCanonicalFile().toPath();
            Path roms = primaryDocumentPath(volume, DocumentsContract.getTreeDocumentId(root));
            Path parent = roms.getParent();
            if (parent == null || parent.equals(volume) || !parent.startsWith(volume)) return null;
            String directory = roms.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!directory.equals("game") && !directory.equals("games") && !directory.equals("roms")) return null;
            for (String name : new String[] {"save", "saves"}) {
                Path candidate = parent.resolve(name);
                if (!candidate.equals(candidate.toFile().getCanonicalFile().toPath())) continue;
                File files = candidate.toFile();
                if (files.isDirectory() && files.canRead()) return DocumentFile.fromFile(files);
            }
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) { }
        return null;
    }

    private void applySaveState(List<Game> games, Map<String, Map<String, DocumentFile>> saves) {
        for (Game game : games) {
            game.sharedSave = null; game.sharedStamp = 0;
            for (String stem : game.saveStems) {
                String key = stem.toLowerCase(Locale.ROOT);
                considerSave(game, SHARED, saves.get(SHARED).get(key));
            }
        }
    }

    private void considerSave(Game game, String destination, DocumentFile save) {
        if (save == null || !SHARED.equals(destination)) return;
        long time = originalActivityTime(game, destination, save);
        if (game.sharedSave == null || time > game.sharedStamp) {
            game.sharedSave = save; game.sharedStamp = time;
        }
    }

    void setMetadata(Game g, String title, String version) {
        prefs.edit().putString("title_" + g.key, title).putString("version_" + g.key, version).apply();
        g.title = title;
        g.version = version;
    }

    static final class IntakeReview {
        final String description;
        final Uri romFolder;
        final Uri saveFolder;
        final List<String> names;
        final List<String> fingerprints;

        IntakeReview(String description, Uri romFolder, Uri saveFolder, List<String> names,
                List<String> fingerprints) {
            this.description = description;
            this.romFolder = romFolder;
            this.saveFolder = saveFolder;
            this.names = java.util.Collections.unmodifiableList(new ArrayList<>(names));
            this.fingerprints = java.util.Collections.unmodifiableList(new ArrayList<>(fingerprints));
        }

        boolean matches(IntakeReview current) {
            return java.util.Objects.equals(romFolder, current.romFolder)
                && java.util.Objects.equals(saveFolder, current.saveFolder)
                && names.equals(current.names) && fingerprints.equals(current.fingerprints);
        }
    }

    IntakeReview inspectIntake(List<Uri> selected) throws Exception {
        DocumentFile romRoot = folder(ROMS);
        DocumentFile saveRoot = folder(SHARED);
        List<String> names = new ArrayList<>();
        List<String> fingerprints = new ArrayList<>();
        boolean hasRoms = false;
        boolean hasSaves = false;
        for (Uri uri : selected) {
            DocumentFile source = DocumentFile.fromSingleUri(context, uri);
            String name = source == null ? null : source.getName();
            LocalIntake.Kind kind = LocalIntake.kind(name);
            if (!source.isFile() || !source.canRead()) {
                throw new IllegalArgumentException("Cannot read " + name);
            }
            names.add(name);
            if (kind == LocalIntake.Kind.ROM) {
                hasRoms = true;
                if (source.length() > MAX_ROM_FILE_BYTES) {
                    throw new IllegalArgumentException(name + " exceeds the 128 MiB import limit");
                }
                String fingerprint = digestRom(uri, name);
                if (fingerprint == null) throw new IllegalArgumentException("No GBA ROM found in " + name);
                fingerprints.add(fingerprint);
            } else {
                hasSaves = true;
                saveFileName(name);
                fingerprints.add(GbaRomDigest.hex(MessageDigest.getInstance("SHA-256").digest(readDocument(source))));
            }
        }
        return new IntakeReview(LocalIntake.describe(names, writableFolderName(romRoot), writableFolderName(saveRoot)),
            hasRoms ? romRoot.getUri() : null, hasSaves ? saveRoot.getUri() : null, names, fingerprints);
    }

    static final class PatchReview {
        final String description;
        final Uri romFolder;
        final String outputName;
        final byte[] output;

        PatchReview(String description, Uri romFolder, String outputName, byte[] output) {
            this.description = description;
            this.romFolder = romFolder;
            this.outputName = outputName;
            this.output = output;
        }
    }

    PatchReview inspectPatch(List<Uri> selected) throws Exception {
        if (selected.size() != 2) throw new IllegalArgumentException("Select one base .gba and one .bps patch");
        DocumentFile first = DocumentFile.fromSingleUri(context, selected.get(0));
        DocumentFile second = DocumentFile.fromSingleUri(context, selected.get(1));
        if (first == null || second == null || !first.isFile() || !second.isFile()
                || !first.canRead() || !second.canRead()) {
            throw new IllegalArgumentException("Could not read both selected files");
        }
        boolean patchFirst = LocalIntake.isPatch(first.getName());
        DocumentFile patch = patchFirst ? first : second;
        DocumentFile base = patchFirst ? second : first;
        String outputName = LocalIntake.patchedRomName(base.getName(), patch.getName());
        DocumentFile root = folder(ROMS);
        String folderName = writableFolderName(root);
        if (folderName == null) throw new IllegalArgumentException("Link a writable ROM folder");
        byte[] baseBytes = readPatchInput(base, BpsPatch.MAX_ROM_BYTES);
        byte[] patchBytes = readPatchInput(patch, BpsPatch.MAX_PATCH_BYTES - baseBytes.length);
        byte[] output = BpsPatch.apply(baseBytes, patchBytes);
        if (output.length == 0 || baseBytes.length == 0) throw new IllegalArgumentException("Game files cannot be empty");
        String description = "Base ROM: " + base.getName() + "\nPatch: " + patch.getName()
            + "\nROM folder: " + folderName + "\nPatched game: " + outputName
            + "\n\nBPS checksums passed. Exact duplicates are skipped. A filename conflict gets a numbered filename."
            + "\n\nThe base ROM, patch and existing saves stay where they are.";
        return new PatchReview(description, root.getUri(), outputName, output);
    }

    String importPatchedRom(PatchReview review) throws Exception {
        DocumentFile root = folder(ROMS);
        if (writableFolderName(root) == null || !review.romFolder.equals(root.getUri())) {
            throw new IllegalStateException("The destination changed. Review the patch again.");
        }
        String hash = GbaRomDigest.hex(MessageDigest.getInstance("SHA-256").digest(review.output));
        Set<String> knownHashes = new HashSet<>();
        collectRomHashes(root, knownHashes, 0, new int[] {0});
        if (knownHashes.contains(hash)) return "An exact copy of this patched game is already on the Shelf.";
        Set<String> knownNames = new HashSet<>();
        collectRomNames(root, knownNames, 0, new int[] {0});
        String name = uniqueRomName(root, safeRomName(review.outputName), knownNames);
        try (InputStream input = new ByteArrayInputStream(review.output)) {
            copyRom(input, root, name, hash);
        }
        return "Added and verified " + name;
    }

    private byte[] readPatchInput(DocumentFile file, int limit) throws IOException {
        long size = file.length();
        if (size > limit) throw new IOException("The base ROM and BPS patch together must be at most 64 MiB");
        try (InputStream input = context.getContentResolver().openInputStream(file.getUri())) {
            if (input == null) throw new IOException("Cannot read " + file.getName());
            if (size > 0) {
                byte[] bytes = new byte[(int) size];
                int offset = 0;
                while (offset < bytes.length) {
                    int count = input.read(bytes, offset, bytes.length - offset);
                    if (count < 0) throw new IOException(file.getName() + " ended before its reported size");
                    offset += count;
                }
                if (input.read() != -1) throw new IOException(file.getName() + " changed or its size was incorrect");
                return bytes;
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[32768];
            for (int count; (count = input.read(buffer)) != -1;) {
                if (count > limit - bytes.size()) {
                    throw new IOException("The base ROM and BPS patch together must be at most 64 MiB");
                }
                bytes.write(buffer, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    private static String writableFolderName(DocumentFile folder) {
        if (folder == null || !folder.isDirectory() || !folder.canWrite()) return null;
        String name = folder.getName();
        return name == null || name.trim().isEmpty() ? folder.getUri().getPath() : name;
    }

    String importSelectedFiles(List<Uri> selected, List<Game> knownGames, IntakeReview review) throws Exception {
        if (!review.matches(inspectIntake(selected))) {
            throw new IllegalStateException("Selected files or destination changed. Review the import again.");
        }
        if (selected == null || selected.isEmpty()) return "No files selected";
        DocumentFile romRoot = folder(ROMS);
        DocumentFile saveRoot = folder(SHARED);
        Set<String> knownHashes = new HashSet<>();
        if (knownGames != null) for (Game game : knownGames) {
            if (game.fingerprint != null && !game.fingerprint.isEmpty()) knownHashes.add(game.fingerprint);
        }
        // Re-read the selected tree so a prior import that has not reached the next UI scan yet
        // cannot create another copy of the same ROM on a rapid second add.
        if (romRoot != null) collectRomHashes(romRoot, knownHashes, 0, new int[] {0});
        Set<String> knownNames = new HashSet<>();
        if (romRoot != null) collectRomNames(romRoot, knownNames, 0, new int[] {0});

        Map<String, SourceSave> selectedSaves = new LinkedHashMap<>();
        List<String> issues = new ArrayList<>();
        int addedRoms = 0, duplicateRoms = 0, addedSaves = 0, existingSaves = 0, unknownSaveTimes = 0, ignored = 0;
        Set<String> unsafeSaveStems = new HashSet<>();
        for (int index = 0; index < selected.size(); index++) {
            Uri uri = selected.get(index);
            DocumentFile source = DocumentFile.fromSingleUri(context, uri);
            String name = source == null ? null : source.getName();
            if (!review.names.get(index).equals(name)) {
                issues.add(review.names.get(index) + ": name changed after review");
                if (LocalIntake.kind(review.names.get(index)) == LocalIntake.Kind.ROM) {
                    unsafeSaveStems.add(romStem(review.names.get(index)));
                }
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".sav")) {
                String stem = lower.substring(0, lower.length() - 4);
                if (stem.endsWith(".gba")) stem = stem.substring(0, stem.length() - 4);
                else if (stem.endsWith(".zip")) stem = stem.substring(0, stem.length() - 4);
                SourceSave previous = selectedSaves.get(stem);
                long modified = Math.max(0, source.lastModified());
                if (previous == null || modified > previous.modified) {
                    selectedSaves.put(stem, new SourceSave(source, stem, modified, review.fingerprints.get(index)));
                }
                continue;
            }
            boolean zip = lower.endsWith(".zip");
            if (!zip && !lower.endsWith(".gba")) { ignored++; continue; }
            if (romRoot == null || !romRoot.canWrite()) {
                issues.add("ROM folder is not writable; ROM files were not copied");
                unsafeSaveStems.add(romStem(name));
                continue;
            }
            try {
                String digest = digestRom(uri, name);
                if (!review.fingerprints.get(index).equals(digest)) {
                    throw new IllegalArgumentException("ROM contents changed after review");
                }
                if (knownHashes.contains(digest)) {
                    duplicateRoms++;
                    if (!digest.equals(digestRomNamed(romRoot, name))) unsafeSaveStems.add(romStem(name));
                    continue;
                }
                String destinationName = uniqueRomName(romRoot, safeRomName(name), knownNames);
                copyRom(uri, romRoot, destinationName, digest);
                knownHashes.add(digest);
                if (!romStem(name).equals(romStem(destinationName))) unsafeSaveStems.add(romStem(name));
                knownNames.add(destinationName.toLowerCase(Locale.ROOT));
                addedRoms++;
            } catch (Exception e) {
                unsafeSaveStems.add(romStem(name));
                issues.add(name + ": " + message(e));
            }
        }

        if (!selectedSaves.isEmpty()) {
            if (saveRoot == null || !saveRoot.canWrite()) {
                issues.add("Shared save folder is not writable; selected .sav files were not copied");
            } else {
                for (SourceSave source : selectedSaves.values()) {
                    if (unsafeSaveStems.contains(source.stem)) {
                        issues.add(source.file.getName() + ": skipped because its ROM could not keep the selected name");
                        continue;
                    }
                    try {
                        byte[] contents = readDocument(source.file);
                        if (!source.fingerprint.equals(GbaRomDigest.hex(
                                MessageDigest.getInstance("SHA-256").digest(contents)))) {
                            throw new IllegalArgumentException("Save contents changed after review");
                        }
                        String saveName = saveFileName(source.file.getName());
                        DocumentFile written = stageNewIntakeSave(saveRoot, source.stem, saveName, contents);
                        if (written == null) {
                            existingSaves++;
                            continue;
                        }
                        recordImportedSaveTime(SHARED, source.stem, source.modified, written);
                        addedSaves++;
                        if (source.modified == 0) unknownSaveTimes++;
                    } catch (Exception e) {
                        issues.add(source.file.getName() + ": " + message(e));
                    }
                }
            }
        }

        StringBuilder result = new StringBuilder();
        result.append("Added ").append(addedRoms).append(" ROM").append(addedRoms == 1 ? "" : "s");
        if (duplicateRoms > 0) result.append(" · ").append(duplicateRoms).append(" exact duplicate ROM").append(duplicateRoms == 1 ? "" : "s").append(" skipped");
        if (addedSaves > 0) result.append(" · imported ").append(addedSaves).append(" new .sav").append(addedSaves == 1 ? "" : " files");
        if (existingSaves > 0) result.append(" · kept ").append(existingSaves).append(" existing shared save").append(existingSaves == 1 ? "" : "s");
        if (unknownSaveTimes > 0) result.append(" · timestamp unavailable for ").append(unknownSaveTimes).append(" selected save").append(unknownSaveTimes == 1 ? "" : "s");
        if (ignored > 0) result.append(" · ignored ").append(ignored).append(" unsupported file").append(ignored == 1 ? "" : "s");
        if (!issues.isEmpty()) result.append(" · ").append(String.join("; ", issues.subList(0, Math.min(2, issues.size()))));
        return result.toString();
    }

    private DocumentFile stageNewIntakeSave(DocumentFile root, String stem, String name, byte[] contents)
            throws Exception {
        if (intakeSaveCollision(root, stem, name)) return null;
        DocumentFile staged = root.createFile("application/octet-stream",
            "rom-shelf-save-" + UUID.randomUUID() + ".partial");
        if (staged == null) throw new IllegalStateException("Could not stage the selected save");
        boolean published = false;
        try {
            published = LocalIntake.publishNewSave(() -> intakeSaveCollision(root, stem, name),
                () -> {
                    try (OutputStream output = context.getContentResolver().openOutputStream(staged.getUri(), "wt")) {
                        if (output == null) throw new IOException("Cannot write the staged save");
                        output.write(contents);
                    }
                    if (!MessageDigest.isEqual(contents, readDocument(staged))) {
                        throw new IOException("Staged save failed verification");
                    }
                }, () -> {
                    if (!staged.renameTo(name)) {
                        throw new IOException("The storage provider cannot finish the staged save");
                    }
                    if (!name.equalsIgnoreCase(staged.getName())) {
                        throw new IOException("The storage provider changed the save filename");
                    }
                });
            return published ? staged : null;
        } finally {
            if (!published) staged.delete();
        }
    }

    private boolean intakeSaveCollision(DocumentFile root, String stem, String name) {
        for (DocumentFile child : root.listFiles()) {
            if (name.equalsIgnoreCase(child.getName())) return true;
        }
        return findSaves(root, SHARED).containsKey(stem);
    }

    private static final class SourceSave {
        final DocumentFile file;
        final String stem;
        final long modified;
        final String fingerprint;
        SourceSave(DocumentFile file, String stem, long modified, String fingerprint) {
            this.file = file;
            this.stem = stem;
            this.modified = modified;
            this.fingerprint = fingerprint;
        }
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private String digestRom(Uri uri, String name) throws Exception {
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IllegalStateException("Cannot read selected file");
            return GbaRomDigest.digest(input, name.toLowerCase(Locale.ROOT).endsWith(".zip"));
        }
    }

    private String digestRom(DocumentFile file) {
        try {
            String name = file.getName();
            if (name == null) return null;
            return digestRom(file.getUri(), name);
        } catch (Exception ignored) { return null; }
    }

    private static String romStem(String name) {
        return name.substring(0, name.lastIndexOf('.')).toLowerCase(Locale.ROOT);
    }

    private String digestRomNamed(DocumentFile folder, String name) {
        DocumentFile file = folder.findFile(name);
        return file == null ? null : digestRom(file);
    }

    private void copyRom(Uri sourceUri, DocumentFile destinationFolder, String name, String expectedDigest) throws Exception {
        try (InputStream input = context.getContentResolver().openInputStream(sourceUri)) {
            if (input == null) throw new IllegalStateException("ROM could not be opened for copying");
            copyRom(input, destinationFolder, name, expectedDigest);
        }
    }

    private void copyRom(InputStream input, DocumentFile destinationFolder, String name, String expectedDigest) throws Exception {
        String stagingName = "rom-shelf-" + UUID.randomUUID() + ".partial";
        DocumentFile created = destinationFolder.createFile("application/octet-stream", stagingName);
        if (created == null) throw new IllegalStateException("Could not stage ROM in the selected folder");
        try {
            ContentResolver resolver = context.getContentResolver();
            long total = 0;
            try (OutputStream out = resolver.openOutputStream(created.getUri(), "wt")) {
                if (out == null) throw new IllegalStateException("ROM could not be opened for copying");
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_ROM_FILE_BYTES) throw new IllegalArgumentException("ROM archive exceeds the 128 MiB import limit");
                    out.write(buffer, 0, count);
                }
                if (total == 0) throw new IllegalArgumentException("Selected ROM is empty");
                out.flush();
            }
            String copiedDigest = digestRom(created.getUri(), name);
            if (!expectedDigest.equals(copiedDigest)) throw new IllegalStateException("Copied ROM failed its content check");
            if (destinationFolder.findFile(name) != null) {
                throw new IllegalStateException("A file appeared at the selected ROM destination");
            }
            if (!created.renameTo(name)) {
                throw new IllegalStateException("The storage provider cannot finish the staged ROM import");
            }
            if (!name.equalsIgnoreCase(created.getName())) {
                throw new IllegalStateException("The storage provider changed the ROM filename");
            }
        } catch (Exception failure) {
            created.delete();
            throw failure;
        }
    }

    private static String safeRomName(String original) {
        String name = original.replaceAll("[/\\\\\\p{Cntrl}]", "_").trim();
        if (!name.matches("(?i).+\\.(gba|zip)$")) throw new IllegalArgumentException("Choose a .gba or .zip game");
        return name;
    }

    private static String uniqueRomName(DocumentFile root, String proposed, Set<String> names) {
        String lower = proposed.toLowerCase(Locale.ROOT);
        if (!names.contains(lower) && root.findFile(proposed) == null) return proposed;
        int dot = proposed.lastIndexOf('.');
        String base = dot > 0 ? proposed.substring(0, dot) : proposed;
        String extension = dot > 0 ? proposed.substring(dot) : "";
        for (int suffix = 2; suffix < 10000; suffix++) {
            String candidate = base + " (" + suffix + ")" + extension;
            if (!names.contains(candidate.toLowerCase(Locale.ROOT)) && root.findFile(candidate) == null) return candidate;
        }
        throw new IllegalStateException("Could not find an unused ROM filename");
    }

    private void collectRomNames(DocumentFile dir, Set<String> names, int depth, int[] count) {
        if (depth > 8 || count[0] > MAX_SCAN) return;
        for (DocumentFile item : dir.listFiles()) {
            if (++count[0] > MAX_SCAN) return;
            if (item.isDirectory()) collectRomNames(item, names, depth + 1, count);
            else if (item.isFile() && item.getName() != null && item.getName().matches("(?i).*\\.(gba|zip)$")) {
                names.add(item.getName().toLowerCase(Locale.ROOT));
            }
        }
    }

    private void collectRomHashes(DocumentFile dir, Set<String> hashes, int depth, int[] count) {
        if (depth > 8 || count[0] > MAX_SCAN) return;
        for (DocumentFile item : dir.listFiles()) {
            if (++count[0] > MAX_SCAN) return;
            if (item.isDirectory()) collectRomHashes(item, hashes, depth + 1, count);
            else if (item.isFile() && item.getName() != null && item.getName().matches("(?i).*\\.(gba|zip)$")) {
                String digest = digestRom(item);
                if (digest != null) hashes.add(digest);
            }
        }
    }

    private static String saveFileName(String original) {
        String safe = original.replaceAll("[/\\\\\\p{Cntrl}]", "_").trim();
        if (!safe.toLowerCase(Locale.ROOT).endsWith(".sav")) throw new IllegalArgumentException("Choose a .sav battery save");
        String stem = safe.substring(0, safe.length() - 4);
        if (stem.toLowerCase(Locale.ROOT).endsWith(".gba") || stem.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            stem = stem.substring(0, stem.lastIndexOf('.'));
        }
        if (stem.trim().isEmpty()) throw new IllegalArgumentException("Save filename has no game name");
        return stem + ".sav";
    }

    private String importedSaveKey(String destination, String stem) {
        return "imported_save_" + destination + "_" + hash(stem.toLowerCase(Locale.ROOT));
    }

    private long saveFileActivityTime(String destination, DocumentFile save) {
        if (save == null) return 0;
        long modified = Math.max(0, save.lastModified());
        Long imported = importedSourceActivityTime(destination, save);
        return imported == null ? modified : imported;
    }

    private Long importedSourceActivityTime(String destination, DocumentFile save) {
        String name = save.getName();
        if (name == null || !name.toLowerCase(Locale.ROOT).endsWith(".sav")) return null;
        String stem = name.substring(0, name.length() - 4).toLowerCase(Locale.ROOT);
        String[] parts = prefs.getString(importedSaveKey(destination, stem), "").split(":", -1);
        if (parts.length == 2) {
            try {
                long written = Long.parseLong(parts[0]);
                long sourceTime = Long.parseLong(parts[1]);
                if (sourceTime > 0 && Math.abs(Math.max(0, save.lastModified()) - written) <= 3000) return sourceTime;
            } catch (NumberFormatException ignored) { }
        }
        return null;
    }

    private void recordImportedSaveTime(String destination, String stem, long sourceTime, DocumentFile file) {
        long written = file == null ? 0 : Math.max(0, file.lastModified());
        prefs.edit().putString(importedSaveKey(destination, stem), written + ":" + Math.max(0, sourceTime)).apply();
    }

    private String romDigest(Game g) {
        try {
            try (InputStream raw = context.getContentResolver().openInputStream(g.rom.getUri())) {
                if (raw == null) return null;
                return GbaRomDigest.digest(raw, g.fileName.toLowerCase(Locale.ROOT).endsWith(".zip"));
            }
        } catch (Exception ignored) { return null; }
    }

    private String copiedKey(Game g, String destination) { return "copy_" + g.keyForSave() + "_" + destination; }
    private long originalActivityTime(Game g, String destination, DocumentFile save) {
        if (save == null) return 0;
        Long imported = importedSourceActivityTime(destination, save);
        if (imported != null) return imported;
        long modified = Math.max(0, save.lastModified());
        String data = prefs.getString(copiedKey(g, destination), "");
        String[] parts = data.split(":", -1);
        if (parts.length == 2) {
            try {
                long written = Long.parseLong(parts[0]);
                long prior = Long.parseLong(parts[1]);
                if (modified != 0 && Math.abs(modified - written) <= 3000) return prior;
            } catch (NumberFormatException ignored) { }
        }
        return saveFileActivityTime(destination, save);
    }

    private void recordCopiedTime(Game g, String destination, long sourceTime, DocumentFile f) {
        long timestamp = f == null ? 0 : f.lastModified();
        prefs.edit().putString(copiedKey(g, destination), timestamp + ":" + Math.max(0, sourceTime)).apply();
        if (f != null && f.getName() != null && f.getName().toLowerCase(Locale.ROOT).endsWith(".sav")) {
            recordImportedSaveTime(destination, f.getName().substring(0, f.getName().length() - 4), sourceTime, f);
        }
    }

    private void walkRoms(DocumentFile dir, List<Game> games, int depth, int[] count) {
        if (depth > 8 || count[0] > MAX_SCAN) return;
        for (DocumentFile item : dir.listFiles()) {
            if (++count[0] > MAX_SCAN) return;
            if (item.isDirectory()) walkRoms(item, games, depth + 1, count);
            else if (item.isFile() && item.getName() != null && item.getName().matches("(?i).*\\.(gba|zip)$")) {
                games.add(new Game(item));
            }
        }
    }

    private Map<String, DocumentFile> findSaves(DocumentFile root, String destination) {
        Map<String, DocumentFile> files = new HashMap<>();
        if (root != null) walkSaves(root, files, destination, 0, new int[] {0});
        return files;
    }

    private void walkSaves(DocumentFile dir, Map<String, DocumentFile> found, String destination, int depth, int[] count) {
        if (depth > 4 || count[0] > MAX_SCAN) return;
        for (DocumentFile file : dir.listFiles()) {
            if (++count[0] > MAX_SCAN) return;
            if (file.isDirectory()) walkSaves(file, found, destination, depth + 1, count);
            else {
                String name = file.getName();
                if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".sav")) {
                    String stem = name.substring(0, name.length() - 4).toLowerCase(Locale.ROOT);
                    DocumentFile previous = found.get(stem);
                    if (previous == null || saveFileActivityTime(destination, file) > saveFileActivityTime(destination, previous)) found.put(stem, file);
                }
            }
        }
    }

    DocumentFile findExactSave(Game game, String folderKey) {
        Map<String, DocumentFile> saves = findSaves(folder(folderKey), folderKey);
        DocumentFile newest = null;
        for (String stem : game.saveStems) {
            DocumentFile f = saves.get(stem.toLowerCase(Locale.ROOT));
            if (f != null && (newest == null || saveFileActivityTime(folderKey, f) > saveFileActivityTime(folderKey, newest))) newest = f;
        }
        return newest;
    }

    static String hash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format(Locale.US, "%02x", bytes[i] & 0xff));
            return sb.toString();
        } catch (Exception e) { return String.valueOf(value.hashCode()); }
    }

    private byte[] readDocument(DocumentFile file) throws Exception {
        if (file == null || !file.isFile()) throw new IllegalStateException("Save file not found");
        if (file.length() > MAX_SAVE_BYTES) throw new IllegalArgumentException("Save too large to transfer safely");
        ContentResolver resolver = context.getContentResolver();
        try (InputStream in = resolver.openInputStream(file.getUri()); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("Cannot read file");
            byte[] chunk = new byte[16 * 1024];
            int len;
            while ((len = in.read(chunk)) != -1) {
                out.write(chunk, 0, len);
                if (out.size() > MAX_SAVE_BYTES) throw new IllegalArgumentException("Save exceeds safety limit");
            }
            if (out.size() == 0) throw new IllegalStateException("Refusing to transfer an empty save");
            return out.toByteArray();
        }
    }

    private Path saveBackupDirectory() {
        return new File(context.getFilesDir(), "save-backups").toPath();
    }

    private static String saveBackupKey(Game game, String destinationKey) {
        return destinationKey + "_" + hash(game.stem.toLowerCase(Locale.ROOT));
    }

    private void recoverPendingSave(Game game, String destinationKey) throws Exception {
        Path backupDirectory = saveBackupDirectory();
        String journalKey = saveBackupKey(game, destinationKey);
        if (!SaveBackupJournal.hasPending(backupDirectory, journalKey)) return;
        DocumentFile root = folder(destinationKey);
        DocumentFile pendingTarget = findExactSave(game, destinationKey);
        if (root == null || pendingTarget == null) {
            throw new IOException("Relink the original save folder and check the destination save. Its pending backup was retained.");
        }
        Path localPath = localReplacementPath(root, pendingTarget);
        SaveBackupJournal.reconcile(backupDirectory, journalKey, localPath.toString(), readDocument(pendingTarget));
    }

    private DocumentFile writeSave(Game game, String destinationKey, DocumentFile selectedTarget,
            byte[] bytes) throws Exception {
        if (bytes.length == 0) throw new IllegalArgumentException("Save is empty");
        DocumentFile root = folder(destinationKey);
        if (root == null || !root.canWrite()) throw new IllegalStateException("Destination folder not writable");
        if (selectedTarget == null) {
            DocumentFile written = stageNewIntakeSave(root, game.stem.toLowerCase(Locale.ROOT),
                game.nameForSave(), bytes);
            if (written == null) throw new IOException("A save already occupies the destination. Review it before replacing.");
            return written;
        }

        Path target = localReplacementPath(root, selectedTarget);
        byte[] original = readDocument(selectedTarget);
        Path backupDirectory = saveBackupDirectory();
        String journalKey = saveBackupKey(game, destinationKey);
        AtomicSaveReplace.replace(target, original, bytes, snapshot ->
            SaveBackupJournal.retain(backupDirectory, journalKey, target.toString(), snapshot, bytes));
        try {
            if (SaveBackupJournal.hasPending(backupDirectory, journalKey)) {
                SaveBackupJournal.reconcile(backupDirectory, journalKey, target.toString(), readDocument(selectedTarget));
            }
        } catch (Exception recoveryPending) {
            throw new IOException("Save replaced. Its backup journal needs recovery before another replacement.",
                recoveryPending);
        }
        return selectedTarget;
    }

    private static Path localReplacementPath(DocumentFile root, DocumentFile file) throws IOException {
        String localAuthority = "com.android.externalstorage.documents";
        String unavailable = "This destination cannot safely replace an existing save. Choose a writable folder on internal shared storage.";
        Uri rootUri = root.getUri();
        Uri fileUri = file.getUri();
        if (!localAuthority.equals(rootUri.getAuthority()) || !localAuthority.equals(fileUri.getAuthority())
                || !file.isFile() || !file.canWrite()) {
            throw new IOException(unavailable);
        }
        try {
            Path volume = Environment.getExternalStorageDirectory().toPath().toRealPath();
            Path selectedDirectory = primaryDocumentPath(volume, DocumentsContract.getTreeDocumentId(rootUri));
            Path selectedFile = primaryDocumentPath(volume, DocumentsContract.getDocumentId(fileUri));
            if (!selectedFile.startsWith(selectedDirectory) || Files.isSymbolicLink(selectedFile)) {
                throw new IOException(unavailable);
            }
            Path actualDirectory = selectedDirectory.toRealPath();
            Path actualFile = selectedFile.toRealPath();
            if (!actualDirectory.startsWith(volume) || !actualFile.startsWith(actualDirectory)
                    || !Files.isRegularFile(actualFile, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isWritable(actualFile.getParent())
                    || !actualFile.getFileName().toString().equals(file.getName())) {
                throw new IOException(unavailable);
            }
            return actualFile;
        } catch (IllegalArgumentException | SecurityException | IOException cause) {
            throw new IOException(unavailable, cause);
        }
    }

    private static Path primaryDocumentPath(Path volume, String documentId) {
        if (!documentId.startsWith("primary:")) throw new IllegalArgumentException("Not primary storage");
        Path result = volume.resolve(documentId.substring("primary:".length())).normalize();
        if (!result.startsWith(volume)) throw new IllegalArgumentException("Outside primary storage");
        return result;
    }

    String transfer(Game game, String sourceKey, String destinationKey) throws Exception {
        synchronized (SAVE_REPLACEMENT_LOCK) {
            recoverPendingSave(game, destinationKey);
            return transferToDestination(game, sourceKey, destinationKey);
        }
    }

    private String transferToDestination(Game game, String sourceKey, String destinationKey) throws Exception {
        if (folder(sourceKey) == null || folder(destinationKey) == null) throw new IllegalStateException("Link both emulator save folders first");
        DocumentFile source = findExactSave(game, sourceKey);
        if (source == null) throw new IllegalStateException("Source .sav was not found");
        byte[] contents = readDocument(source);
        DocumentFile target = findExactSave(game, destinationKey);
        DocumentFile written = writeSave(game, destinationKey, target, contents);
        recordCopiedTime(game, destinationKey, source.lastModified(), written);
        return "Copied and verified " + contents.length + " bytes";
    }

    String exportSave(Game game, String sourceKey, Uri destination) throws Exception {
        DocumentFile source = findExactSave(game, sourceKey);
        if (source == null) throw new IllegalStateException("Source .sav was not found");
        byte[] contents = readDocument(source);
        try (OutputStream out = context.getContentResolver().openOutputStream(destination, "wt")) {
            if (out == null) throw new IllegalStateException("Could not open chosen export file");
            out.write(contents);
            out.flush();
        }
        return "Exported " + contents.length + " bytes to selected file";
    }

    String importSave(Game game, String destinationKey, Uri sourceUri) throws Exception {
        synchronized (SAVE_REPLACEMENT_LOCK) {
            recoverPendingSave(game, destinationKey);
            return importToDestination(game, destinationKey, sourceUri);
        }
    }

    private String importToDestination(Game game, String destinationKey, Uri sourceUri) throws Exception {
        DocumentFile provided = DocumentFile.fromSingleUri(context, sourceUri);
        if (provided == null || provided.getName() == null ||
            !provided.getName().toLowerCase(Locale.ROOT).endsWith(".sav")) {
            throw new IllegalArgumentException("Choose a .sav battery save, not a save state");
        }
        byte[] contents;
        try (InputStream in = context.getContentResolver().openInputStream(sourceUri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new IllegalStateException("Cannot read the selected save");
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                if (out.size() > MAX_SAVE_BYTES) throw new IllegalArgumentException("Save exceeds safety limit");
            }
            contents = out.toByteArray();
        }
        if (contents.length == 0) throw new IllegalArgumentException("Save is empty");
        DocumentFile existing = findExactSave(game, destinationKey);
        DocumentFile written = writeSave(game, destinationKey, existing, contents);
        recordCopiedTime(game, destinationKey, provided.lastModified(), written);
        return "Imported and verified " + contents.length + " bytes";
    }

    File newestBackup(Game game, String destinationKey) {
        synchronized (SAVE_REPLACEMENT_LOCK) {
            // Backup-menu discovery is best effort. Explicit restore checks recovery again
            // and reports any ambiguous pending replacement before changing save bytes.
            try { recoverPendingSave(game, destinationKey); }
            catch (Exception pending) { /* Keep the journal outside visible restore history. */ }
            return newestCommittedBackup(game, destinationKey);
        }
    }

    private File newestCommittedBackup(Game game, String destinationKey) {
        File dir = saveBackupDirectory().toFile();
        String normalized = "_" + destinationKey + "_" + hash(game.stem.toLowerCase(Locale.ROOT)) + ".sav";
        String legacy = "_" + destinationKey + "_" + hash(game.stem) + ".sav";
        File[] files = dir.listFiles((d, n) -> n.endsWith(normalized) || n.endsWith(legacy));
        if (files == null || files.length == 0) return null;
        File newest = files[0];
        for (File f : files) if (f.lastModified() > newest.lastModified()) newest = f;
        return newest;
    }

    String restore(Game game, String destinationKey) throws Exception {
        synchronized (SAVE_REPLACEMENT_LOCK) {
            recoverPendingSave(game, destinationKey);
            return restoreCommittedBackup(game, destinationKey);
        }
    }

    private String restoreCommittedBackup(Game game, String destinationKey) throws Exception {
        File backup = newestCommittedBackup(game, destinationKey);
        if (backup == null) throw new IllegalStateException("No backup available");
        byte[] restored;
        try (InputStream in = new FileInputStream(backup); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] bytes = new byte[8192]; int n;
            while ((n = in.read(bytes)) != -1) {
                out.write(bytes, 0, n);
                if (out.size() > MAX_SAVE_BYTES) throw new IllegalStateException("Backup too large");
            }
            restored = out.toByteArray();
        }
        DocumentFile existing = findExactSave(game, destinationKey);
        DocumentFile written = writeSave(game, destinationKey, existing, restored);
        recordCopiedTime(game, destinationKey, 0, written);
        return "Restored and verified " + restored.length + " bytes";
    }
}

package com.animus.romshelf;

final class ReleaseSave {
    private ReleaseSave() { }

    static boolean changed(String baseline, long baselineTime, String current, long currentTime) {
        if (baseline.isEmpty() || !current.matches("[0-9a-f]{64}")) return false;
        return !baseline.equals(current) || (baselineTime > 0 && currentTime > baselineTime);
    }
}

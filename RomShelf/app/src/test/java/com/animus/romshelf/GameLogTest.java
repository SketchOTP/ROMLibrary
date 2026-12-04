package com.animus.romshelf;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

public class GameLogTest {
    @Test public void onlyExplicitLowRatingsOnVisibleActiveGamesQualify() {
        assertTrue(GameLog.eligible("active", true, 1));
        assertTrue(GameLog.eligible("active", true, 2));
        for (int rating : new int[] {-1, 0, 3, 4, 5, 6}) {
            assertFalse(GameLog.eligible("active", true, rating));
        }
        assertFalse(GameLog.eligible("active", false, 1));
        assertFalse(GameLog.eligible("historical", true, 2));
        assertFalse(GameLog.eligible("removed", true, 2));
    }

    @Test public void statusPreservesKnownRemovalAndDistinguishesHistoricalEntries() {
        assertEquals("active", GameLog.status(true, false));
        assertEquals("active", GameLog.status(true, true));
        assertEquals("removed", GameLog.status(false, true));
        assertEquals("historical", GameLog.status(false, false));
    }

    @Test public void exactCandidatesKeepDuplicateBasenamesAndDifferentPayloadsDistinct() {
        assertNotEquals(GameLog.exactKey("gba", "Game.gba", "root/a/Game.gba", "hash"),
            GameLog.exactKey("gba", "Game.gba", "root/b/Game.gba", "hash"));
        assertNotEquals(GameLog.exactKey("gba", "Game.gba", "root/Game.gba", "old"),
            GameLog.exactKey("gba", "Game.gba", "root/Game.gba", "new"));
        assertNotEquals(GameLog.exactKey("kirin", "Game", "root/a", ""),
            GameLog.exactKey("kirin", "Game", "root/b", ""));
    }
}

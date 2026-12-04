package com.animus.romshelf;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import org.junit.Test;

public class CoverNamesTest {
    @Test public void exactNamesLeaveEditionAndPunctuationIntact() {
        assertEquals("pokémon (usa)", CoverNames.exact("  POKE\u0301MON (USA) "));
        assertFalse(CoverNames.exact("Game - Demo").equals(CoverNames.exact("Game Demo")));
    }

    @Test public void rawCoverHostAllowsOnlyTheOfficialGbaCoverDirectory() {
        String host = "https://raw.githubusercontent.com";
        String root = host + ArtworkUrlPolicy.GBA_COVER_PATH;
        assertTrue(ArtworkUrlPolicy.isAllowedImageUrl(root + "Summon%20Night%20%28USA%29.png"));
        assertFalse(ArtworkUrlPolicy.isAllowedImageUrl(root + "../README.png"));
        assertFalse(ArtworkUrlPolicy.isAllowedImageUrl(root + "nested%2Fname.png"));
        assertFalse(ArtworkUrlPolicy.isAllowedImageUrl(root + "%00name.png"));
        assertFalse(ArtworkUrlPolicy.isAllowedImageUrl(root + "name.png?token=example"));
        assertFalse(ArtworkUrlPolicy.isAllowedImageUrl(host + "/other/project/master/cover.png"));
    }

    @Test public void legacyExportSuffixesMatchOnlyUniqueTitles() {
        var index = new HashMap<String, Integer>();
        var ambiguous = new HashSet<String>();
        CoverNames.addUnique(index, ambiguous, "Example Adventure - 1234abcd.jpg", 1);
        assertEquals(Integer.valueOf(1), index.get("example adventure"));
        CoverNames.addUnique(index, ambiguous, "Example Adventure - 5678abcd.webp", 2);
        assertFalse(index.containsKey("example adventure"));
    }

    @Test public void ambiguousFilesNeverWinBasedOnDirectoryOrder() {
        var index = new HashMap<String, Integer>();
        var ambiguous = new HashSet<String>();
        CoverNames.addUnique(index, ambiguous, "Title.png", 1);
        assertEquals(Integer.valueOf(1), index.get("title"));
        CoverNames.addUnique(index, ambiguous, "title.webp", 2);
        CoverNames.addUnique(index, ambiguous, "TITLE.jpg", 3);
        assertFalse(index.containsKey("title"));
    }
}

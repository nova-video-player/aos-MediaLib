// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediacenter.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ISO639codesTest {

    // On older Android, even a preference stored as "he" can become "iw" via Locale.
    @Test
    public void hebrewFavoriteMatchesEmbeddedHebrewTrack() {
        assertTrue(ISO639codes.isFavoriteLanguageMatch("he", "heb"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("iw", "heb"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("he-IL", "heb"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("heb", "iw"));
        assertFalse(ISO639codes.isFavoriteLanguageMatch("iw", "eng"));
    }

    @Test
    public void indonesianAndYiddishAliasesMatchThreeLetterCodes() {
        assertTrue(ISO639codes.isFavoriteLanguageMatch("id", "ind"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("in", "ind"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("yi", "yid"));
        assertTrue(ISO639codes.isFavoriteLanguageMatch("ji", "yid"));
    }

    @Test
    public void iso3ToIso1KeepsTheFirstSystemLanguage() {
        for (String iso1 : java.util.Locale.getISOLanguages()) {
            String iso3 = java.util.Locale.forLanguageTag(iso1).getISO3Language();
            String expected = null;
            for (String candidate : java.util.Locale.getISOLanguages()) {
                if (java.util.Locale.forLanguageTag(candidate).getISO3Language().equals(iso3)) {
                    expected = candidate;
                    break;
                }
            }
            org.junit.Assert.assertEquals(iso3, expected, ISO639codes.convertISO6393ToISO6391(iso3));
        }
        org.junit.Assert.assertEquals("zzz", ISO639codes.convertISO6393ToISO6391("zzz"));
    }

    // Runs on the main thread for every track, several times per playback start.
    @Test(timeout = 5000)
    public void iso3ToIso1DoesNotScanAllLanguagesOnEveryCall() {
        for (int i = 0; i < 3_000_000; i++) {
            ISO639codes.convertISO6393ToISO6391("zul");
        }
    }
}

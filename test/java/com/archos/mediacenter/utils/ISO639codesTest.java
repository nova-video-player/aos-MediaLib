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
}

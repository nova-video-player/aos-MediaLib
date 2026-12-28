// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediascraper;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.Locale;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class ScraperLanguageTest {

    @Test
    public void usesModernLanguageCodesForSavedPreferences() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        preferences.edit().putString("favScraperLang", "iw").apply();
        assertEquals("he", Scraper.getLanguage(context));
        preferences.edit().putString("favScraperLang", "in").apply();
        assertEquals("id", Scraper.getLanguage(context));
        preferences.edit().putString("favScraperLang", "ji").apply();
        assertEquals("yi", Scraper.getLanguage(context));
    }

    @Test
    public void usesHebrewByDefaultAndPreservesExplicitRegionalPreferences() {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("he-IL"));
            assertEquals("he", Scraper.getLanguage(context));
            preferences.edit().putString("favScraperLang", "pt-br").apply();
            assertEquals("pt-br", Scraper.getLanguage(context));
            preferences.edit().putString("favScraperLang", "zh-tw").apply();
            assertEquals("zh-tw", Scraper.getLanguage(context));
        } finally {
            Locale.setDefault(original);
        }
    }
}

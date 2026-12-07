// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediascraper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Calendar;
import java.util.Date;

/** IMDb-style series run display, issue #2077. */
public class ShowYearRangeTest {

    private static Date date(int year) {
        Calendar cal = Calendar.getInstance();
        cal.clear();
        cal.set(year, Calendar.JUNE, 15);
        return cal.getTime();
    }

    @Test
    public void unknownPremiereShowsNothing() {
        assertEquals("", ShowTags.formatYearRange(null, date(2023), "Ended"));
        assertEquals("", ShowTags.formatYearRange(new Date(0), date(2023), "Ended"));
    }

    @Test
    public void unknownStatusShowsStartYearOnly() {
        assertEquals("2022", ShowTags.formatYearRange(date(2022), null, null));
        assertEquals("2022", ShowTags.formatYearRange(date(2022), date(2024), null));
        assertEquals("2022", ShowTags.formatYearRange(date(2022), date(2024), " "));
    }

    @Test
    public void endedShowsStartAndEndYears() {
        assertEquals("2018–2023", ShowTags.formatYearRange(date(2018), date(2023), "Ended"));
        assertEquals("2002–2003", ShowTags.formatYearRange(date(2002), date(2003), "Canceled"));
        assertEquals("2002–2003", ShowTags.formatYearRange(date(2002), date(2003), "Cancelled"));
    }

    @Test
    public void endedWithinOneYearOrWithoutEndDateShowsSingleYear() {
        assertEquals("2018", ShowTags.formatYearRange(date(2018), date(2018), "Ended"));
        assertEquals("2018", ShowTags.formatYearRange(date(2018), null, "Ended"));
    }

    @Test
    public void runningShowsOpenRange() {
        assertEquals("2022–", ShowTags.formatYearRange(date(2022), date(2025), "Returning Series"));
        assertEquals("2022–", ShowTags.formatYearRange(date(2022), null, "In Production"));
    }

    @Test
    public void preEpochPremiereIsKnown() {
        assertEquals("1966–1969", ShowTags.formatYearRange(date(1966), date(1969), "Ended"));
    }

    @Test
    public void endedStatusDetection() {
        assertTrue(ShowTags.isEndedStatus("Ended"));
        assertTrue(ShowTags.isEndedStatus(" canceled "));
        assertFalse(ShowTags.isEndedStatus("Returning Series"));
        assertFalse(ShowTags.isEndedStatus(null));
    }

    @Test
    public void tagsUseStoredValues() {
        ShowTags tags = new ShowTags();
        tags.setPremiered(date(2018));
        assertEquals("2018", tags.getYearRange());
        tags.setStatus("Ended");
        tags.setLastAirDate(date(2023));
        assertEquals("2018–2023", tags.getYearRange());
        tags.setStatus("");
        assertEquals("2018", tags.getYearRange());
    }
}

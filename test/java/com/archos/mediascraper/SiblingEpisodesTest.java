package com.archos.mediascraper;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class SiblingEpisodesTest {

    private static final String DIR = "smb://nas/series/";
    private static final String E01 = DIR + "@ADL-Drama.Sunshine.Through.The.Rain.S01E01.mkv";

    private static String key(String name) {
        return SiblingEpisodes.seriesKey(DIR + name);
    }

    @Test
    public void prefixedEpisodesShareAKey() {
        String first = SiblingEpisodes.seriesKey(E01);
        assertNotNull(first);
        assertEquals(first, key("@ADL-Drama.Sunshine.Through.The.Rain.S01E02.mkv"));
        assertEquals(first, key("@adl-drama.sunshine.through.the.rain.S01E12.mkv"));
    }

    @Test
    public void qualityTagsAreIgnored() {
        String first = SiblingEpisodes.seriesKey(E01);
        assertEquals(first, key("@ADL-Drama.Sunshine.Through.The.Rain.S01E02.1080p.WEB-DL.x265.mkv"));
        assertEquals(first, key("@ADL-Drama.Sunshine.Through.The.Rain.S01E03.[720p].DDP5.1.H.264.mp4"));
        assertEquals(key("@ADL_Drama-E09.Back.From.The.Brink.x264.1080p.mkv"),
                key("@ADL_Drama-E10.Back.From.The.Brink.HEVC.720p.mkv"));
    }

    @Test
    public void seriesUnderTheSamePrefixDoNot() {
        assertNotEquals(key("@ADL_Drama-E09.Back.From.The.Brink.x264.1080p.mkv"),
                key("@ADL_Drama-E10.Some.Other.Series.x264.1080p.mkv"));
    }

    @Test
    public void otherShowsFoldersSeasonsAndRemakesDoNot() {
        String first = SiblingEpisodes.seriesKey(E01);
        assertNotEquals(first, key("@ADL-Drama.Another.Show.S01E02.mkv"));
        assertNotEquals(first, key("@ADL-Drama.Sunshine.Through.The.Rain.S02E01.mkv"));
        assertNotEquals(first, SiblingEpisodes.seriesKey(
                DIR + "other/@ADL-Drama.Sunshine.Through.The.Rain.S01E02.mkv"));
        assertNotEquals(key("Doctor.Who.1963.S01E01.mkv"), key("Doctor.Who.2005.S01E02.mkv"));
    }

    @Test
    public void nonEpisodesHaveNoKey() {
        assertNull(key("Some.Movie.2019.1080p.mkv"));
        assertNull(SiblingEpisodes.seriesKey(null));
    }

    @Test
    public void folderArgsEscapeLikeWildcardsAndExcludeSubfolders() {
        assertArrayEquals(new String[] { "/a\\_b/100\\%/%", "/a\\_b/100\\%/%/%" },
                SiblingEpisodes.folderArgs("/a_b/100%/x.S01E01.mkv"));
    }
}

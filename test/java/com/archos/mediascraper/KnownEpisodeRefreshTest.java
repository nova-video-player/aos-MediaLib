// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0
package com.archos.mediascraper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;

import com.archos.mediaprovider.video.VideoOpenHelper;
import com.archos.mediascraper.xml.ShowScraper4;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class KnownEpisodeRefreshTest {
    private static final String DB_NAME = "known-episode-refresh.db";
    private VideoOpenHelper helper;
    private SQLiteDatabase db;
    private RecordingScraper scraper;

    @Before
    public void setUp() {
        helper = new VideoOpenHelper(RuntimeEnvironment.getApplication(), DB_NAME,
                VideoOpenHelper.getDatabaseVersion()) {};
        db = helper.getWritableDatabase();
        db.execSQL("INSERT INTO show(_id,name_show,s_online_id) VALUES(1,'One Show',42)");
        scraper = new RecordingScraper();
    }

    @After
    public void tearDown() {
        if (helper != null) helper.close();
        RuntimeEnvironment.getApplication().deleteDatabase(DB_NAME);
    }

    private void insertEpisode(int number) {
        db.execSQL("INSERT INTO files(_id,remote_id,_data,title,media_type) VALUES(?,?,?,?,3)",
                new Object[]{number, number, "smb://server/series/E" + number + ".mkv", "Episode " + number});
        db.execSQL("INSERT INTO episode(video_id,name_episode,season_episode,number_episode,show_episode,e_online_id)"
                + " VALUES(?,?,2,?,1,?)", new Object[]{number, "Episode " + number, number, 5000 + number});
    }

    private Cursor episodes() {
        return db.query(VideoOpenHelper.VIDEO_VIEW_NAME, AutoScrapeService.SCRAPER_ACTIVITY_COLS,
                null, null, null, null, "_id");
    }

    @Test
    public void rescrapeAllRequestsOneSeriesWithEachEpisodesOwnNumber() {
        for (int i = 1; i <= 20; i++) insertEpisode(i);
        try (Cursor rows = episodes()) {
            while (rows.moveToNext()) {
                ScrapeDetailResult result = AutoScrapeService.refreshKnownEpisode(rows, scraper, "pl", true);
                assertNotNull(result.tag);
                assertEquals(5001 + rows.getPosition(), result.tag.getOnlineId());
                assertEquals("Refreshed " + (rows.getPosition() + 1), result.tag.getTitle());
                assertEquals(42, scraper.lastSearch.getId());
                assertEquals("One Show", scraper.lastSearch.getOriginalTitle());
                assertEquals("2", scraper.lastSearch.getExtra().getString(ShowUtils.SEASON));
                assertEquals(String.valueOf(rows.getPosition() + 1),
                        scraper.lastSearch.getExtra().getString(ShowUtils.EPNUM));
                assertTrue(scraper.options.getBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA));
                assertEquals(2, scraper.options.getInt(Scraper.ITEM_REQUEST_SEASON));
                assertEquals(rows.getPosition() + 1, scraper.options.getInt(Scraper.ITEM_REQUEST_EPISODE));
            }
        }
        assertEquals(20, scraper.calls);
    }

    @Test
    public void invalidSeriesIdNeverFallsBackToEpisodeId() {
        insertEpisode(1);
        for (Long showId : new Long[]{null, 0L, -1L, 2147483648L}) {
            db.execSQL("UPDATE show SET s_online_id=?", new Object[]{showId});
            try (Cursor rows = episodes()) {
                assertTrue(rows.moveToFirst());
                assertMiss(rows, ScrapeStatus.NOT_FOUND);
            }
        }
        assertEquals(0, scraper.calls);
    }

    @Test
    public void failedLookupOrDifferentSeriesCannotReplaceExistingEpisode() {
        insertEpisode(1);
        try (Cursor rows = episodes()) {
            assertTrue(rows.moveToFirst());
            // TMDb show and season lookups also use ERROR_PARSER for transport failures.
            scraper.status = ScrapeStatus.ERROR_PARSER;
            assertMiss(rows, ScrapeStatus.ERROR_PARSER);
            scraper.status = ScrapeStatus.ERROR_NETWORK;
            assertMiss(rows, ScrapeStatus.ERROR_NETWORK);
            scraper.status = ScrapeStatus.NOT_FOUND;
            assertMiss(rows, ScrapeStatus.NOT_FOUND);
            scraper.status = ScrapeStatus.OKAY;
            scraper.placeholder = true;
            assertMiss(rows, ScrapeStatus.NOT_FOUND);
            scraper.placeholder = false;
            scraper.returnedShowId = 99;
            assertMiss(rows, ScrapeStatus.NOT_FOUND);
        }
    }

    private void assertMiss(Cursor rows, ScrapeStatus status) {
        ScrapeDetailResult result = AutoScrapeService.refreshKnownEpisode(rows, scraper, "pl", true);
        assertEquals(status, result.status);
        assertNull(result.tag);
    }

    private static class RecordingScraper extends ShowScraper4 {
        int calls;
        SearchResult lastSearch;
        Bundle options;
        int returnedShowId = 42;
        boolean placeholder;
        ScrapeStatus status = ScrapeStatus.OKAY;

        RecordingScraper() {
            super(RuntimeEnvironment.getApplication());
        }

        @Override
        protected ScrapeDetailResult getDetailsInternal(SearchResult search, Bundle request) {
            calls++;
            lastSearch = search;
            options = request;
            ShowTags show = new ShowTags();
            show.setTitle("One Show");
            show.setOnlineId(returnedShowId);
            EpisodeTags tags = new EpisodeTags(show, request.getInt(Scraper.ITEM_REQUEST_SEASON),
                    request.getInt(Scraper.ITEM_REQUEST_EPISODE));
            if (status == ScrapeStatus.OKAY && !placeholder) {
                tags.setOnlineId(5000 + tags.getEpisode());
                tags.setTitle("Refreshed " + tags.getEpisode());
            }
            return new ScrapeDetailResult(tags, false, null, status, null);
        }
    }
}

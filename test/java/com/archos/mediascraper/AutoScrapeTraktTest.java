// SPDX-License-Identifier: Apache-2.0
package com.archos.mediascraper;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;

import androidx.preference.PreferenceManager;

import com.archos.environment.ArchosUtils;
import com.archos.environment.NetworkState;
import com.archos.mediacenter.utils.trakt.Trakt;
import com.archos.mediacenter.utils.trakt.TraktService;
import com.archos.medialib.R;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediascraper.preprocess.SearchInfo;
import com.archos.mediascraper.xml.MovieScraper3;
import com.archos.mediascraper.xml.ShowScraper4;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getStaticField;
import static org.robolectric.util.ReflectionHelpers.setStaticField;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, shadows = {
        AutoScrapeTraktTest.ConnectedNetwork.class, AutoScrapeTraktTest.TestNfo.class,
        AutoScrapeTraktTest.TestScraper.class, AutoScrapeTraktTest.MovieRefresh.class,
        AutoScrapeTraktTest.ShowRefresh.class})
public class AutoScrapeTraktTest {
    private static final List<String> lookups = new ArrayList<>();
    private Application app;
    private AutoScrapeService service;
    private SQLiteDatabase db;

    @Before public void setUp() {
        lookups.clear();
        app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        setStaticField(VideoDb.class, "instance", null);
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        Robolectric.setupContentProvider(VideoProvider.class, ScraperStore.AUTHORITY);
        db = VideoDb.get(app);
        PreferenceManager.getDefaultSharedPreferences(app).edit()
                .putString(Trakt.KEY_TRAKT_ACCESS_TOKEN, "test-account")
                .putBoolean(app.getString(R.string.network_nfo_parse_prefkey), true)
                .putBoolean(app.getString(R.string.nfo_export_auto_prefkey), false).apply();
        service = Robolectric.buildService(AutoScrapeService.class).create().get();
    }

    @Test public void onlineMatchesRequestOneSyncAndAnEmptyRescanRequestsNone() throws Exception {
        addFile(71, "First");
        addFile(72, "Second");
        runScrape();
        assertSynced(2);
        runScrape();
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void nfoOnlyBatchRequestsSync() throws Exception {
        addFile(71, "Sidecar");
        runScrape();
        assertSynced(1);
    }

    @Test public void interruptBeforeSecondSaveStillSyncsFirstMatch() throws Exception {
        addFile(71, "First");
        addFile(72, "Interrupt");
        runScrape();
        assertSynced(1);
    }

    @Test public void alreadyAttemptedMissDoesNotRestartIncrementalScan() throws Exception {
        addFile(71, "Missing");
        // Keep this row eligible even after the scraper tries to mark it as not found.
        db.execSQL("CREATE TEMP TRIGGER keep_pending BEFORE UPDATE OF ArchosMediaScraper_id ON files "
                + "WHEN OLD._id=71 AND NEW.ArchosMediaScraper_id=-2 BEGIN SELECT RAISE(IGNORE); END");
        runScrape();
        assertEquals(0, DatabaseUtils.longForQuery(db, "SELECT ArchosMediaScraper_id FROM files WHERE _id=71", null));
        assertEquals(Collections.singletonList("Missing.mkv"), lookups);
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void failedSaveRetriesOnlyTheFailedFileAndStopsAtFourRounds() throws Exception {
        addFile(71, "First");
        addFile(72, "Unsaved");
        runScrape();
        assertEquals(Arrays.asList("First.mkv", "Unsaved.mkv", "Unsaved.mkv", "Unsaved.mkv", "Unsaved.mkv"), lookups);
        assertSynced(1);
    }

    @Test public void missingFileIsRetriedOnceOnlyOnExplicitRescrape() throws Exception {
        addFile(71, "Missing");
        runScrape();
        runScrape();
        assertEquals(Collections.singletonList("Missing.mkv"), lookups);
        service.startScraping(true, true);
        awaitWorker();
        assertEquals(Arrays.asList("Missing.mkv", "Missing.mkv"), lookups);
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test public void knownEpisodeMissAndMissingShowIdDoNotRestartRescrapeAll() throws Exception {
        addFile(71, "Film");
        addFile(72, "Pilot");
        addFile(73, "Special");
        db.execSQL("INSERT INTO movie(video_id,name_movie,m_online_id) VALUES(71,'Film',42)");
        db.execSQL("INSERT INTO show(_id,name_show,s_online_id) VALUES(1,'Series',55),(2,'Legacy',NULL)");
        db.execSQL("INSERT INTO episode(video_id,name_episode,season_episode,number_episode,show_episode,e_online_id)"
                + " VALUES(72,'Pilot',1,1,1,501),(73,'Special',0,1,2,502)");

        service.startScraping(true, false);
        awaitWorker();

        assertEquals(Arrays.asList("movie:42", "show:55"), lookups);
        assertEquals(2, AutoScrapeService.sNumberOfFilesNotScraped);
        assertEquals(2, DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM episode WHERE "
                + "(video_id=72 AND name_episode='Pilot' AND e_online_id=501) OR "
                + "(video_id=73 AND name_episode='Special' AND e_online_id=502)", null));
        assertSynced(1);
    }

    @Implements(value = MovieScraper3.class, isInAndroidSdk = false)
    public static class MovieRefresh {
        @Implementation protected ScrapeDetailResult getDetailsInternal(SearchResult search, Bundle options) {
            lookups.add("movie:" + search.getId());
            return new ScrapeDetailResult(movie("Film"), true, null, ScrapeStatus.OKAY, null);
        }
    }

    @Implements(value = ShowScraper4.class, isInAndroidSdk = false)
    public static class ShowRefresh {
        @Implementation protected ScrapeDetailResult getDetailsInternal(SearchResult search, Bundle options) {
            lookups.add("show:" + search.getId());
            return new ScrapeDetailResult(null, false, null, ScrapeStatus.NOT_FOUND, null);
        }
    }

    private void addFile(int id, String title) {
        db.execSQL("INSERT INTO files(_id,remote_id,_data,title,media_type,volume_hidden) VALUES(?,?,?,?,3,0)",
                new Object[]{id, id, "smb://test/share/" + title + ".mkv", title});
    }

    private void runScrape() throws InterruptedException {
        service.startScraping(false, false);
        awaitWorker();
    }

    private void awaitWorker() throws InterruptedException {
        AtomicReference<Thread> owner = getStaticField(AutoScrapeService.class, "sScrapeWorker");
        Thread worker = owner.get();
        if (worker != null) {
            worker.join(10000);
            assertFalse("Scrape worker did not finish", worker.isAlive());
        }
    }

    private void assertSynced(int savedMovies) {
        assertEquals(savedMovies, DatabaseUtils.queryNumEntries(db, "movie"));
        Intent sync = shadowOf(app).getNextStartedService();
        assertNotNull("Expected a post-scrape Trakt sync", sync);
        assertEquals(TraktService.class.getName(), sync.getComponent().getClassName());
        assertTrue(sync.getAction().endsWith(".SYNC"));
        int flags = sync.getIntExtra("flag_sync", 0);
        assertTrue((flags & TraktService.FLAG_SYNC_TO_DB_WATCHED) != 0);
        assertTrue((flags & TraktService.FLAG_SYNC_PROGRESS) != 0);
        assertNull(shadowOf(app).getNextStartedService());
    }

    private static MovieTags movie(String title) {
        MovieTags tags = new MovieTags();
        tags.setTitle(title);
        tags.setOnlineId(42);
        return tags;
    }

    @Implements(value = NetworkState.class, isInAndroidSdk = false)
    public static class ConnectedNetwork {
        @Implementation protected static boolean isLocalNetworkConnected(Context context) { return true; }
    }

    @Implements(value = NfoParser.class, isInAndroidSdk = false)
    public static class TestNfo {
        @Implementation protected static BaseTags getTagForFile(Uri uri, Context context) {
            return "Sidecar.mkv".equals(uri.getLastPathSegment()) ? movie("Sidecar") : null;
        }
    }

    @Implements(value = Scraper.class, isInAndroidSdk = false)
    public static class TestScraper {
        @Implementation protected ScrapeDetailResult getAutoDetails(SearchInfo info) {
            String name = info.getOriginalUri().getLastPathSegment();
            lookups.add(name);
            assertNotEquals("Sidecar.mkv", name);
            if ("Interrupt.mkv".equals(name)) Thread.currentThread().interrupt();
            if ("Missing.mkv".equals(name)) {
                return new ScrapeDetailResult(null, true, null, ScrapeStatus.NOT_FOUND, null);
            }
            MovieTags tags = movie(name);
            if ("Unsaved.mkv".equals(name)) {
                tags = new MovieTags() {
                    @Override public long save(Context context, long videoId) { return -1; }
                };
                tags.setTitle(name);
            }
            return new ScrapeDetailResult(tags, true, null, ScrapeStatus.OKAY, null);
        }
    }
}

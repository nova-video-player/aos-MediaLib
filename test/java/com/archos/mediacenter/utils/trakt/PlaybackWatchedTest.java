// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.trakt;

import android.app.Application;
import android.content.ContentResolver;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.archos.environment.ArchosUtils;
import com.archos.mediacenter.utils.introdb.IntroSegments;
import com.archos.mediacenter.utils.videodb.PlaybackWatched;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.VideoStore;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class PlaybackWatchedTest {
    private ContentResolver resolver;
    private VideoDbInfo file;

    @Before public void createFile() {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        org.robolectric.Robolectric.setupContentProvider(com.archos.mediaprovider.video.VideoProvider.class, VideoStore.AUTHORITY);
        resolver = app.getContentResolver();
        SQLiteDatabase db = VideoDb.get(app);
        db.delete("playback_watches", "file_id=71", null);
        db.delete("files", "_id=71", null);
        db.execSQL("INSERT INTO files(_id,remote_id,_data,media_type,volume_hidden,duration) "
                + "VALUES(71,71,'/movie.mp4',3,0,100000)");
        file = VideoDbInfo.fromId(resolver, 71);
        file.scraperMovieId = "42";
    }

    @Test public void usesFirstValidCreditsStartAndEpisodeOnlyOutroFallback() {
        IntroSegments segments = new IntroSegments();
        add(segments, IntroSegments.Type.OUTRO, 82_000);
        add(segments, IntroSegments.Type.PREVIEW, 70_000);
        add(segments, IntroSegments.Type.CREDITS, 100_000);
        add(segments, IntroSegments.Type.CREDITS, 0);
        assertEquals(0, PlaybackWatched.creditsStart(segments, false, 100_000));
        assertEquals(82_000, PlaybackWatched.creditsStart(segments, true, 100_000));
        add(segments, IntroSegments.Type.CREDITS, 98_000);
        add(segments, IntroSegments.Type.CREDITS, 96_000);
        assertEquals(96_000, PlaybackWatched.creditsStart(segments, true, 100_000));
    }

    private static void add(IntroSegments segments, IntroSegments.Type type, long start) {
        segments.add(type, new IntroSegments.Segment(start, null, 0, 0, "test"));
    }

    @Test public void boundaryIsInclusiveAndWorksOnEitherSideOfNinetyPercent() {
        assertFalse(PlaybackWatched.reached(83_999, 100_000, 84_000, false));
        assertTrue(PlaybackWatched.reached(84_000, 100_000, 84_000, false));
        assertFalse(PlaybackWatched.reached(92_000, 100_000, 96_000, false));
        assertTrue(PlaybackWatched.reached(96_000, -1, 96_000, false));
        assertFalse(PlaybackWatched.reached(89_999, 100_000, 0, false));
        assertTrue(PlaybackWatched.reached(90_000, 100_000, 0, false));
        assertFalse(PlaybackWatched.reached(1, 0, 0, false));
        assertTrue(PlaybackWatched.reached(-1, 0, 0, true));
        assertTrue(PlaybackWatched.reached(1_900_000_000, 2_000_000_000, 0, false));
    }

    @Test public void localOnlyWatchSurvivesReloadWithCreditsBookmark() {
        file.creditsStartMs = 84_000;
        assertTrue(PlaybackWatched.record(resolver, file, "view", 85_000, null));
        VideoDbInfo loaded = VideoDbInfo.fromId(resolver, file.id);
        assertEquals(1, loaded.traktSeen);
        assertEquals(85_000, loaded.resume);
        assertEquals(84_000, loaded.creditsStartMs);
        assertEquals(0, queued());
    }

    @Test public void queuesEachViewingOnceAndUnmarkCancelsOlderWrites() {
        file.creditsStartMs = 96_000;
        file.lastTimePlayed = 123;
        PlaybackWatched.saveProgress(resolver, file, 92, "account");
        VideoDbInfo loaded = VideoDbInfo.fromId(resolver, file.id);
        assertEquals(-92, loaded.traktResume);
        assertEquals(0, loaded.traktSeen);
        assertTrue(PlaybackWatched.record(resolver, file, "one", 96_250, "account"));
        assertTrue(PlaybackWatched.record(resolver, file, "one", 97_000, "account"));
        assertEquals(1, queued());
        assertTrue(PlaybackWatched.record(resolver, file, "two", 96_500, "account"));
        assertEquals(2, queued());
        assertFalse(PlaybackWatched.record(resolver, loaded, "stale", 98_000, "account"));
        assertEquals(2, queued());
        resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, PlaybackWatched.manualChange(false, true),
                "_id=71", null);
        assertFalse(PlaybackWatched.record(resolver, loaded, "old", 98_000, "account"));
        PlaybackWatched.saveProgress(resolver, loaded, 92, "account");
        assertEquals(0, queued());
        loaded = VideoDbInfo.fromId(resolver, file.id);
        assertEquals(-1, loaded.resume);
        assertEquals(0, loaded.traktResume);
        assertEquals(2, loaded.traktSeen);
        resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, PlaybackWatched.manualChange(true, true),
                "_id=71", null);
        loaded = VideoDbInfo.fromId(resolver, file.id);
        assertEquals(-2, loaded.resume);
        assertEquals(0, loaded.traktSeen);
    }

    @Test public void lostHistoryResponseIsReconciledBeforeRetryAndPreservesNewerBookmark() {
        file.creditsStartMs = 84_000;
        assertTrue(PlaybackWatched.record(resolver, file, "one", 84_300, "account"));
        Trakt transport = mock(Trakt.class);
        when(transport.postPlaybackWatch(any())).thenReturn(Trakt.Result.get(Trakt.Status.ERROR_NETWORK));
        assertEquals(Trakt.Status.SUCCESS, TraktService.uploadPlaybackWatches(resolver, transport, "another-account"));
        verifyNoInteractions(transport);
        assertEquals(Trakt.Status.ERROR_NETWORK, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        assertEquals(1, queued());
        android.content.ContentValues rewind = new android.content.ContentValues();
        rewind.put("bookmark", 10_000);
        resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, rewind, "_id=71", null);
        makeRetryDue();
        when(transport.clearWatchedPlayback(any())).thenReturn(Trakt.Status.SUCCESS);
        when(transport.findPlaybackWatch(any())).thenReturn(Trakt.Result.get(Trakt.Status.SUCCESS_ALREADY));
        assertEquals(Trakt.Status.SUCCESS, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        verify(transport, times(1)).postPlaybackWatch(any());
        assertEquals(0, queued());
        assertEquals(10_000, VideoDbInfo.fromId(resolver, 71).resume);
    }

    private void makeRetryDue() {
        android.content.ContentValues values = new android.content.ContentValues();
        values.put("retry_after", 0);
        resolver.update(PlaybackWatched.PENDING, values, "account=?", new String[]{"account"});
    }

    @Test public void failingWatchDoesNotStarveLaterRowsAndCleanupNeverRepostsHistory() {
        assertTrue(PlaybackWatched.record(resolver, file, "a", 90_000, "account"));
        assertTrue(PlaybackWatched.record(resolver, file, "b", 91_000, "account"));
        Trakt transport = mock(Trakt.class);
        when(transport.postPlaybackWatch(any())).thenReturn(Trakt.Result.get(Trakt.Status.ERROR), Trakt.Result.getSuccess());
        when(transport.clearWatchedPlayback(any())).thenReturn(Trakt.Status.ERROR_NETWORK, Trakt.Status.SUCCESS);
        assertEquals(Trakt.Status.ERROR_NETWORK, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        verify(transport, times(2)).postPlaybackWatch(any());
        assertEquals(2, queued());
        assertEquals(Trakt.Status.SUCCESS, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        verify(transport, never()).findPlaybackWatch(any());
        makeRetryDue();
        when(transport.findPlaybackWatch(any())).thenReturn(Trakt.Result.get(Trakt.Status.ERROR));
        assertEquals(Trakt.Status.ERROR, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        assertEquals(1, queued());
        verify(transport, times(2)).postPlaybackWatch(any());
    }

    @Test public void fallbackViewingPreservesProviderMarkerForTheSameCut() {
        android.content.ContentValues cached = new android.content.ContentValues();
        cached.put("provider_credits_ms", 84_000);
        cached.put("provider_duration_ms", 100_000);
        resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, cached, "_id=71", null);
        file = VideoDbInfo.fromId(resolver, 71);
        file.creditsStartMs = 0;
        assertTrue(PlaybackWatched.record(resolver, file, "disabled", 90_000, null));
        VideoDbInfo loaded = VideoDbInfo.fromId(resolver, 71);
        assertEquals(0, loaded.creditsStartMs);
        assertEquals(84_000, loaded.cachedCredits(100_000));
        assertEquals(0, loaded.cachedCredits(110_000));
    }

    @Test public void finishedViewingIsQueuedOnceAndCheckedAgainstHistory() {
        file.creditsStartMs = 84_000;
        file.lastTimePlayed = 1_000;
        assertTrue(PlaybackWatched.saveProgress(resolver, file, 92, "account"));
        assertFalse(PlaybackWatched.queueFinishedViewing(resolver, file, "account"));
        assertTrue(PlaybackWatched.saveProgress(resolver, file, 100, "account"));
        VideoDbInfo stale = VideoDbInfo.fromId(resolver, 71);
        stale.scraperMovieId = "42";
        assertTrue(PlaybackWatched.queueFinishedViewing(resolver, file, "account"));
        assertFalse(PlaybackWatched.queueFinishedViewing(resolver, stale, "account"));
        assertEquals(1, queued());
        VideoDbInfo loaded = VideoDbInfo.fromId(resolver, 71);
        assertEquals(0, loaded.traktResume);
        assertEquals(1, loaded.traktSeen);
        assertNull(loaded.resumeAccount);

        Trakt transport = mock(Trakt.class);
        when(transport.findPlaybackWatch(any())).thenReturn(Trakt.Result.get(Trakt.Status.SUCCESS_ALREADY));
        when(transport.clearWatchedPlayback(any())).thenReturn(Trakt.Status.SUCCESS);
        assertEquals(Trakt.Status.SUCCESS, TraktService.uploadPlaybackWatches(resolver, transport, "account"));
        verify(transport).findPlaybackWatch(argThat(item -> item.lastTimePlayed == 1_000));
        verify(transport, never()).postPlaybackWatch(any());
        assertEquals(0, queued());
    }

    @Test public void onlyHttp422IsAValidationError() {
        retrofit2.HttpException rejected = new retrofit2.HttpException(retrofit2.Response.error(422,
                okhttp3.ResponseBody.create("{}", okhttp3.MediaType.get("application/json"))));
        retrofit2.HttpException unavailable = new retrofit2.HttpException(retrofit2.Response.error(503,
                okhttp3.ResponseBody.create("{}", okhttp3.MediaType.get("application/json"))));
        assertTrue(Trakt.isValidationError(new Trakt.Result(Trakt.Status.ERROR, rejected, Trakt.Result.ObjectType.NULL)));
        assertFalse(Trakt.isValidationError(new Trakt.Result(Trakt.Status.ERROR, unavailable, Trakt.Result.ObjectType.NULL)));
        assertFalse(Trakt.isValidationError(Trakt.Result.getError()));
    }

    private int queued() {
        try (Cursor c = resolver.query(PlaybackWatched.PENDING, new String[]{"session"}, null, null, null)) {
            return c.getCount();
        }
    }
}

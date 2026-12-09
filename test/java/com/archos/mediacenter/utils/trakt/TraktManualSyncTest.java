// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.trakt;

import android.app.Application;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;

import androidx.preference.PreferenceManager;

import com.archos.environment.ArchosUtils;
import com.archos.environment.NetworkState;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediaprovider.video.VideoStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class TraktManualSyncTest {
    private Application app;
    private TraktService service;
    private SharedPreferences prefs;
    private SQLiteDatabase db;
    private final List<String> writes = new ArrayList<>();
    private final List<String> reads = new ArrayList<>();
    private String history = "[]";
    private String playback = "[]";
    private String firstPlaybackPage;
    private int playbackCode = 200;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        db = VideoDb.get(app);
        db.delete("files", "_id IN (71,72,73)", null);
        prefs = PreferenceManager.getDefaultSharedPreferences(app);
        prefs.edit().putString(Trakt.KEY_TRAKT_ACCESS_TOKEN, "test-account")
                .putLong(TraktService.PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS, 999999999L).apply();
        service = Robolectric.buildService(TraktService.class).create().get();
        NetworkState network = mock(NetworkState.class);
        when(network.isConnected()).thenReturn(true);
        setField(service, "mNetworkState", network);
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> {
                    Request r = chain.request();
                    String path = r.url().encodedPath();
                    String json = "{}";
                    int code = 201;
                    if (r.method().equals("GET")) {
                        String page = r.url().queryParameter("page");
                        reads.add(path + "/" + page);
                        assertNull(r.url().queryParameter("start_at"));
                        if (path.equals("/sync/history")) {
                            json = "1".equals(page) ? history : "[]";
                            code = 200;
                        } else {
                            assertEquals("/sync/playback", path);
                            if (r.url().queryParameter("end_at") != null) json = playback;
                            else if ("1".equals(page)) json = firstPlaybackPage == null ? playback : firstPlaybackPage;
                            else json = "2".equals(page) && firstPlaybackPage != null ? playback : "[]";
                            code = playbackCode;
                        }
                    } else if (r.method().equals("DELETE")) {
                        writes.add("DELETE " + path);
                        code = 204;
                    } else {
                        Buffer body = new Buffer();
                        r.body().writeTo(body);
                        writes.add(path + " " + body.readUtf8());
                    }
                    return new Response.Builder().request(r).protocol(Protocol.HTTP_1_1)
                            .code(code).message("Test response")
                            .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
                });
            }
        };
        client.accessToken("test-account");
        setField(service, "mTrakt", new Trakt(app, client));
    }

    @After public void tearDown() {
        service.onDestroy();
        db.delete("files", "_id IN (71,72,73)", null);
    }

    private void file(int id, boolean episode, int seen, int position, int percent) {
        db.execSQL("INSERT INTO files(_id,remote_id,_data,media_type,volume_hidden,duration,bookmark,"
                + "ArchosMediaScraper_type,Archos_traktSeen,Archos_traktResume,Archos_lastTimePlayed) "
                + "VALUES(?,?,?,3,0,100000,?,?,?,?,123)", new Object[]{id,id,"/file"+id,position,
                episode ? 12 : 11,seen,percent});
        if (episode) db.execSQL("INSERT INTO episode(video_id,e_online_id) VALUES(?,42)", new Object[]{id});
        else db.execSQL("INSERT INTO movie(video_id,m_online_id) VALUES(?,42)", new Object[]{id});
    }

    private Trakt.Status click(boolean upload) {
        return click(upload, () -> {});
    }

    private Trakt.Status click(boolean upload, Runnable beforeDispatch) {
        AtomicReference<Trakt.Status> outcome = new AtomicReference<>();
        TraktService.Client settings = new TraktService.Client(app,
                bundle -> outcome.set((Trakt.Status) bundle.getSerializable("status")), false);
        if (upload) settings.forcePush(); else settings.forcePull();
        Intent intent = shadowOf(app).getNextStartedService();
        assertNotNull(intent);
        beforeDispatch.run();
        Handler worker = getField(service, "mBackgroundHandler");
        int what = getStaticField(TraktService.class, "MSG_INTENT");
        worker.dispatchMessage(Message.obtain(worker, what, 1, 0, intent));
        shadowOf(Looper.getMainLooper()).idle();
        return outcome.get();
    }

    @Test public void uploadRestoresSyncedMovieHistoryAndEpisodeBookmarkEvenWithAutoSyncOff() {
        file(71, false, 1, -2, 99);
        file(72, true, 0, 40000, 40);
        assertEquals(Trakt.Status.SUCCESS, click(true));
        assertEquals(2, writes.size());
        assertTrue(writes.stream().anyMatch(s -> s.startsWith("/sync/history ") && s.contains("movies")));
        assertTrue(writes.stream().anyMatch(s -> s.startsWith("/scrobble/pause ") && s.contains("episode") && s.contains("40")));
        history = "[{\"watched_at\":\"2026-01-01T10:00:00Z\",\"movie\":{\"ids\":{\"tmdb\":42}}}]";
        playback = "[{\"progress\":40,\"paused_at\":\"2026-01-01T10:00:01Z\",\"episode\":{\"ids\":{\"tmdb\":42}}}]";
        writes.clear();
        assertEquals(Trakt.Status.SUCCESS, click(true));
        assertTrue(writes.isEmpty());
    }

    @Test public void importReadsEveryPageAndRestoresOlderBookmarkWithoutUploading() {
        file(71, false, 0, 81000, 81);
        file(72, true, 0, 0, 0);
        firstPlaybackPage = "[" + String.join(",", Collections.nCopies(200, "{}")) + "]";
        playback = "[{\"progress\":42,\"paused_at\":\"1970-01-01T00:01:00Z\",\"movie\":{\"ids\":{\"tmdb\":42}}}]";
        history = "[{\"watched_at\":\"1970-01-01T00:00:50Z\",\"episode\":{\"ids\":{\"tmdb\":42}}}]";
        assertEquals(Trakt.Status.SUCCESS, click(false));
        assertTrue(reads.contains("/sync/playback/2"));
        assertTrue(writes.isEmpty());
        assertEquals(42000, VideoDbInfo.fromId(app.getContentResolver(), 71).resume);
        assertEquals(1, VideoDbInfo.fromId(app.getContentResolver(), 72).traktSeen);
    }

    @Test public void completedWatchClearsOnlyAnOlderRemoteBookmark() {
        file(71, false, 1, -2, 99);
        history = "[{\"watched_at\":\"1970-01-01T00:02:00Z\",\"movie\":{\"ids\":{\"tmdb\":42}}}]";
        playback = "[{\"id\":7,\"progress\":40,\"paused_at\":\"1970-01-01T00:01:00Z\",\"movie\":{\"ids\":{\"tmdb\":42}}}]";
        assertEquals(Trakt.Status.SUCCESS, click(true));
        assertEquals(Collections.singletonList("DELETE /sync/playback/7"), writes);
        writes.clear();
        playback = playback.replace("00:01:00", "00:03:00");
        assertEquals(Trakt.Status.SUCCESS, click(true));
        assertTrue(writes.isEmpty());
    }

    @Test public void failedReadReturnsErrorWithoutApplyingPartialHistory() {
        file(71, false, 0, 0, 0);
        history = "[{\"watched_at\":\"2026-01-01T00:00:50Z\",\"movie\":{\"ids\":{\"tmdb\":42}}}]";
        playbackCode = 404;
        assertEquals(Trakt.Status.ERROR, click(false));
        assertEquals(0, VideoDbInfo.fromId(app.getContentResolver(), 71).traktSeen);
        assertTrue(writes.isEmpty());
    }

    @Test public void requestQueuedByPreviousLoginDoesNotWriteToReplacementAccount() {
        assertEquals(Trakt.Status.ERROR_AUTH, click(true, () -> {
            Trakt.wipePreferences(prefs, false);
            prefs.edit().putString(Trakt.KEY_TRAKT_ACCESS_TOKEN, "replacement").apply();
        }));
        assertTrue(reads.isEmpty());
        assertTrue(writes.isEmpty());
    }

    @Test public void emptyImportPreservesLocalOnlyProgressAndLeavesOtherRetriesAlone() {
        file(71, false, 0, 40000, -40);
        Trakt.setFlagSyncPreference(prefs, TraktService.FLAG_SYNC_PROGRESS);
        assertEquals(Trakt.Status.SUCCESS, click(false));
        VideoDbInfo file = VideoDbInfo.fromId(app.getContentResolver(), 71);
        assertEquals(40000, file.resume);
        assertEquals(-40, file.traktResume);
        assertEquals(TraktService.FLAG_SYNC_PROGRESS, Trakt.getFlagSyncPreference(prefs));
        assertTrue(writes.isEmpty());
    }

    @Test public void signedOutRequestDoesNotStartTransfer() {
        prefs.edit().remove(Trakt.KEY_TRAKT_ACCESS_TOKEN).apply();
        setField(service, "mTrakt", null);
        assertEquals(Trakt.Status.ERROR_AUTH, click(true));
        assertEquals(Trakt.Status.ERROR_AUTH, click(false));
        assertTrue(reads.isEmpty());
        assertTrue(writes.isEmpty());
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.trakt;

import android.app.Application;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;

import androidx.preference.PreferenceManager;

import com.archos.environment.ArchosUtils;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediaprovider.video.VideoStore;
import com.uwetrottmann.trakt5.entities.MovieIds;
import com.uwetrottmann.trakt5.entities.PlaybackResponse;
import com.uwetrottmann.trakt5.entities.SyncMovie;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.threeten.bp.OffsetDateTime;

import java.util.Collections;
import java.util.List;
import retrofit2.Call;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.robolectric.util.ReflectionHelpers.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class TraktResumeScanTest {
    @Test public void durationRepairRetriesOldBookmarkUntilFetchedThenSkipsUnchangedLibrary() {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        SQLiteDatabase db = VideoDb.get(app);
        db.execSQL("INSERT INTO files(_id,remote_id,_data,media_type,volume_hidden,duration) "
                + "VALUES(71,71,'/movie.mp4',3,0,0)");
        db.execSQL("INSERT INTO movie(video_id,m_online_id) VALUES(71,42)");
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(app);
        prefs.edit().putLong(TraktService.PREFERENCE_TRAKT_LAST_ACTIVITY_MOVIE_PAUSED, 100)
                .putLong(TraktService.PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS, 200).apply();

        PlaybackResponse bookmark = new PlaybackResponse();
        bookmark.movie = new SyncMovie();
        bookmark.movie.ids = MovieIds.tmdb(42);
        bookmark.progress = 40.0;
        bookmark.paused_at = OffsetDateTime.parse("1970-01-01T00:01:40Z");
        List<PlaybackResponse> history = Collections.singletonList(bookmark);
        Trakt.MyTraktV2 client = mock(Trakt.MyTraktV2.class, RETURNS_DEEP_STUBS);
        Call<List<PlaybackResponse>> full = client.sync().playback(null, null, null, Trakt.PLAYBACK_HISTORY_SIZE);
        Trakt trakt = spy(new Trakt(app, client));
        doReturn(history, null, history).when(trakt).exec(full);
        doReturn(Trakt.Result.getSuccess()).when(trakt).getWatchedStatus();
        TraktService service = Robolectric.buildService(TraktService.class).get();
        setField(service, "mTrakt", trakt);
        setField(service, "mPreferences", prefs);

        TraktService.onNewVideo(app);
        callInstanceMethod(service, "syncPlaybackStatusHybrid");
        assertTrue(VideoDbInfo.fromId(app.getContentResolver(), 71).resume <= 0);

        db.execSQL("UPDATE files SET duration=100000 WHERE _id=71");
        TraktService.onNewVideo(app);
        assertEquals(Trakt.Status.ERROR, callInstanceMethod(service, "syncPlaybackStatusHybrid"));
        assertTrue(VideoDbInfo.fromId(app.getContentResolver(), 71).resume <= 0);
        callInstanceMethod(service, "syncPlaybackStatusHybrid");
        assertEquals(40000, VideoDbInfo.fromId(app.getContentResolver(), 71).resume);
        callInstanceMethod(service, "syncPlaybackStatusHybrid");
        verify(trakt, times(3)).exec(full);
    }
}

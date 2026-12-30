// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediacenter.utils.trakt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.util.ReflectionHelpers.callInstanceMethod;
import static org.robolectric.util.ReflectionHelpers.setField;

import android.app.Application;
import android.content.ContentResolver;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import androidx.preference.PreferenceManager;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ListTables;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediaprovider.video.VideoStore.List.SyncStatus;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Runs the list sync with the real provider against a Trakt server holding one list. */
@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class TraktListSyncTest {
    private static final long TRAKT_LIST_ID = 500;
    private static final int MOVIE_ID = 100;

    private ContentResolver resolver;
    private SQLiteDatabase db;
    private TraktService service;
    private Uri list;
    private long listId;

    private boolean listOnline = true;
    private boolean movieOnline = true;
    private boolean rejectWrites;
    private int unavailableResponses;
    /** What the user does while a write request is in progress. */
    private Runnable duringWrite;
    private final List<String> writes = new ArrayList<>();

    @Before
    public void setUp() {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        resolver = app.getContentResolver();
        db = VideoDb.get(app);
        clearLists();
        PreferenceManager.getDefaultSharedPreferences(app).edit()
                .putString(Trakt.KEY_TRAKT_ACCESS_TOKEN, "test-account").apply();
        service = Robolectric.buildService(TraktService.class).create().get();
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override
            protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> respond(chain.request()));
            }
        };
        client.accessToken("test-account");
        setField(service, "mTrakt", new Trakt(app, client));

        list = resolver.insert(VideoStore.List.LIST_CONTENT_URI, new VideoStore.List.ListObj(
                "List", TRAKT_LIST_ID, SyncStatus.STATUS_OK).toContentValues());
        listId = Long.parseLong(list.getLastPathSegment());
    }

    @After
    public void tearDown() {
        service.onDestroy();
        clearLists();
    }

    private void clearLists() {
        db.delete(ListTables.VIDEO_LIST_TABLE, null, null);
        db.delete(ListTables.LIST_TABLE, null, null);
    }

    private Response respond(Request request) {
        String path = request.url().encodedPath();
        String listPath = "/users/me/lists/" + TRAKT_LIST_ID;
        int code = 200;
        String json;
        if (request.method().equals("GET")) {
            if (path.equals("/users/me/lists")) {
                json = listOnline ? "[{\"name\":\"List\",\"ids\":{\"trakt\":500}}]" : "[]";
            } else {
                assertEquals(listPath + "/items", path);
                json = movieOnline
                        ? "[{\"type\":\"movie\",\"movie\":{\"title\":\"m\",\"ids\":{\"tmdb\":100}}}]" : "[]";
            }
        } else {
            writes.add(request.method() + " " + path);
            if (duringWrite != null) {
                duringWrite.run();
                duringWrite = null;
            }
            if (unavailableResponses > 0) {
                unavailableResponses--;
                code = 503;
                json = "{}";
            } else if (rejectWrites) {
                code = 422;
                json = "{}";
            } else if (request.method().equals("DELETE")) {
                assertEquals(listPath, path);
                code = listOnline ? 204 : 404;
                listOnline = false;
                json = "";
            } else if (path.equals(listPath + "/items/remove")) {
                movieOnline = false;
                json = "{\"deleted\":{\"movies\":1,\"episodes\":0}}";
            } else if (path.equals("/users/me/lists")) {
                listOnline = true;
                json = "{\"name\":\"List\",\"ids\":{\"trakt\":500}}";
            } else {
                assertEquals(listPath + "/items", path);
                movieOnline = true;
                json = "{\"added\":{\"movies\":1,\"episodes\":0}}";
            }
        }
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("Test response")
                .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
    }

    private void sync() {
        callInstanceMethod(service, "syncLists");
    }

    private void putMovie(int status) {
        resolver.insert(list, new VideoStore.VideoList.VideoItem(-1, MOVIE_ID, -1, status)
                .toContentValues());
    }

    private void removeMovie() {
        VideoStore.VideoList.VideoItem removed = new VideoStore.VideoList.VideoItem(
                -1, MOVIE_ID, -1, SyncStatus.STATUS_DELETED);
        resolver.update(list, removed.toContentValues(), removed.getDBWhereString(),
                removed.getDBWhereArgs());
    }

    /** Sync status of the only row, or -1 when there is none. */
    private int status(Uri uri) {
        try (Cursor c = resolver.query(uri, new String[] { VideoStore.List.Columns.SYNC_STATUS },
                null, null, null)) {
            assertTrue(c.getCount() <= 1);
            return c.moveToFirst() ? c.getInt(0) : -1;
        }
    }

    @Test
    public void rejectedRemovalIsKeptAndRetried() {
        putMovie(SyncStatus.STATUS_DELETED);
        rejectWrites = true;
        sync();
        assertEquals(SyncStatus.STATUS_DELETED, status(list));

        rejectWrites = false;
        sync();
        assertFalse(movieOnline);
        assertEquals(-1, status(list));
        sync();
        assertEquals(-1, status(list));
    }

    @Test
    public void readdedVideoIsNotUploadedAgainAfterRemovalOnTrakt() {
        putMovie(SyncStatus.STATUS_NOT_SYNC);
        sync();
        assertEquals(SyncStatus.STATUS_OK, status(list));

        movieOnline = false;
        sync();
        assertEquals(-1, status(list));
        assertTrue(writes.toString(), writes.isEmpty());
    }

    @Test
    public void newVideoIsUploaded() {
        movieOnline = false;
        putMovie(SyncStatus.STATUS_NOT_SYNC);
        sync();
        assertTrue(movieOnline);
        assertEquals(SyncStatus.STATUS_OK, status(list));
    }

    @Test
    public void deletedSyncedListIsDeletedOnTrakt() {
        VideoStore.List.delete(resolver, listId);
        assertEquals(SyncStatus.STATUS_DELETED, status(VideoStore.List.LIST_CONTENT_URI));

        rejectWrites = true;
        sync();
        assertEquals(SyncStatus.STATUS_DELETED, status(VideoStore.List.LIST_CONTENT_URI));
        assertEquals("contents of a deleted list are not synced", -1, status(list));

        rejectWrites = false;
        sync();
        assertFalse(listOnline);
        assertEquals(-1, status(VideoStore.List.LIST_CONTENT_URI));
    }

    @Test
    public void videoReaddedDuringItsRemovalIsKept() {
        putMovie(SyncStatus.STATUS_DELETED);
        duringWrite = () -> putMovie(SyncStatus.STATUS_NOT_SYNC);
        sync();
        assertEquals(SyncStatus.STATUS_NOT_SYNC, status(list));

        sync();
        assertTrue(movieOnline);
        assertEquals(SyncStatus.STATUS_OK, status(list));
    }

    @Test
    public void videoRemovedDuringItsUploadIsRemovedOnTrakt() {
        movieOnline = false;
        putMovie(SyncStatus.STATUS_NOT_SYNC);
        duringWrite = this::removeMovie;
        sync();
        assertEquals(SyncStatus.STATUS_DELETED, status(list));

        sync();
        assertFalse(movieOnline);
        assertEquals(-1, status(list));
    }

    @Test
    public void videoAddedAndRemovedBeforeItsImportIsRemovedOnTrakt() {
        // another video is uploading, the one on Trakt is not imported yet
        resolver.insert(list, new VideoStore.VideoList.VideoItem(-1, MOVIE_ID + 1, -1,
                SyncStatus.STATUS_NOT_SYNC).toContentValues());
        duringWrite = () -> {
            putMovie(SyncStatus.STATUS_NOT_SYNC);
            removeMovie();
        };
        sync();
        try (Cursor c = resolver.query(list, new String[] { VideoStore.List.Columns.SYNC_STATUS },
                VideoStore.VideoList.Columns.M_ONLINE_ID + " = " + MOVIE_ID, null, null)) {
            assertTrue(c.moveToFirst());
            assertEquals(SyncStatus.STATUS_DELETED, c.getInt(0));
        }

        sync();
        assertFalse(movieOnline);
    }

    @Test
    public void listDeletedDuringItsCreationIsDeletedOnTrakt() {
        clearLists();
        listOnline = false;
        Uri local = resolver.insert(VideoStore.List.LIST_CONTENT_URI, new VideoStore.List.ListObj(
                "List", -1, SyncStatus.STATUS_NOT_SYNC).toContentValues());
        duringWrite = () -> VideoStore.List.delete(resolver,
                Long.parseLong(local.getLastPathSegment()));
        sync();
        assertTrue(listOnline);
        assertEquals(SyncStatus.STATUS_DELETED, status(VideoStore.List.LIST_CONTENT_URI));

        sync();
        assertFalse(listOnline);
        assertEquals(-1, status(VideoStore.List.LIST_CONTENT_URI));
    }

    @Test
    public void deletionFindingNoListAfterARetrySucceeds() {
        VideoStore.List.delete(resolver, listId);
        // the first request is processed although its response is an error
        unavailableResponses = 1;
        duringWrite = () -> listOnline = false;
        sync();
        assertEquals(2, writes.size());
        assertEquals(-1, status(VideoStore.List.LIST_CONTENT_URI));
    }

    @Test
    public void deletedLocalListIsRemovedImmediately() {
        clearLists();
        Uri local = resolver.insert(VideoStore.List.LIST_CONTENT_URI, new VideoStore.List.ListObj(
                "Local", -1, SyncStatus.STATUS_NOT_SYNC).toContentValues());
        VideoStore.List.delete(resolver, Long.parseLong(local.getLastPathSegment()));
        assertEquals(-1, status(VideoStore.List.LIST_CONTENT_URI));
    }
}

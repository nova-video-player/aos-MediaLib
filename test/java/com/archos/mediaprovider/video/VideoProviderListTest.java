// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import android.content.ContentResolver;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import com.archos.mediaprovider.DbHolder;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class VideoProviderListTest {

    private SQLiteDatabase database;
    private VideoProvider provider;

    @Before
    public void setUp() throws Exception {
        database = SQLiteDatabase.create(null);
        ListTables.upgradeTo(database, 0);
        DbHolder holder = mock(DbHolder.class);
        when(holder.get()).thenReturn(database);
        provider = new VideoProvider();
        setField("mDbHolder", holder);
        setField("mCr", mock(ContentResolver.class));
    }

    @After
    public void tearDown() {
        database.close();
    }

    @Test
    public void listQueryReturnsEveryVideoOfThatListOnly() {
        Uri first = insertList("first");
        Uri second = insertList("second");
        insertMovie(first, 100);
        insertMovie(first, 101);
        insertMovie(second, 200);

        assertMovies(first, 100, 101);
        assertMovies(second, 200);
    }

    @Test
    public void listQueryReportsRemovedVideoAsDeleted() {
        insertList("first");
        Uri second = insertList("second");
        insertMovie(second, 200);
        VideoStore.VideoList.VideoItem removed = new VideoStore.VideoList.VideoItem(
                -1, 200, -1, VideoStore.List.SyncStatus.STATUS_DELETED);
        assertEquals(1, provider.update(second, removed.toContentValues(),
                removed.getDBWhereString(), removed.getDBWhereArgs()));

        try (Cursor cursor = query(second)) {
            assertTrue(cursor.moveToFirst());
            assertEquals(VideoStore.List.SyncStatus.STATUS_DELETED, cursor.getInt(
                    cursor.getColumnIndexOrThrow(VideoStore.List.Columns.SYNC_STATUS)));
        }
    }

    private Uri insertList(String title) {
        return provider.insert(VideoStore.List.LIST_CONTENT_URI, new VideoStore.List.ListObj(
                title, -1, VideoStore.List.SyncStatus.STATUS_NOT_SYNC).toContentValues());
    }

    private void insertMovie(Uri list, int movieId) {
        provider.insert(list, new VideoStore.VideoList.VideoItem(
                -1, movieId, -1, VideoStore.List.SyncStatus.STATUS_NOT_SYNC).toContentValues());
    }

    private Cursor query(Uri list) {
        return provider.query(list, VideoStore.VideoList.Columns.COLUMNS, null, null,
                VideoStore.VideoList.Columns.M_ONLINE_ID);
    }

    private void assertMovies(Uri list, int... movieIds) {
        try (Cursor cursor = query(list)) {
            assertEquals(movieIds.length, cursor.getCount());
            int column = cursor.getColumnIndexOrThrow(VideoStore.VideoList.Columns.M_ONLINE_ID);
            for (int movieId : movieIds) {
                assertTrue(cursor.moveToNext());
                assertEquals(movieId, cursor.getInt(column));
            }
        }
    }

    private void setField(String name, Object value) throws Exception {
        Field field = VideoProvider.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(provider, value);
    }
}

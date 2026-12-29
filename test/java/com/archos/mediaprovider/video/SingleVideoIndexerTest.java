// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.Looper;
import android.provider.MediaStore;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VolumeState;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.io.File;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class SingleVideoIndexerTest {
    private final PlaybackScanGate gate = new PlaybackScanGate();
    private Application app;
    private ContentResolver cr;
    private File selected;

    @Before
    public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        cr = app.getContentResolver();
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        Media media = Robolectric.setupContentProvider(Media.class, MediaStore.AUTHORITY);
        File folder = new File(Environment.getExternalStorageDirectory(), "Movies");
        assertTrue(folder.mkdirs() || folder.isDirectory());
        selected = File.createTempFile("Selected", ".mkv", folder);
        media.path = selected.getPath();
        gate.playbackStarted();
    }

    @After
    public void tearDown() {
        resumeScans();
        cr.delete(VideoStoreInternal.FILES_IMPORT, "_data LIKE ?", new String[]{selected.getParent() + "/%"});
        ArchosUtils.setGlobalContext(null);
    }

    private void resumeScans() {
        gate.playbackStopped();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
    }

    private long index(boolean manual) throws Exception {
        AtomicLong result = new AtomicLong(-2);
        SingleVideoIndexer.request(app, Uri.fromFile(selected), manual, result::set);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (result.get() == -2 && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(5);
        }
        return result.get();
    }

    @Test
    public void selectedFileIsVisibleDuringPlaybackAndLowerIdsImportWhenResumed() throws Exception {
        assertEquals(80, index(false));
        assertEquals(80, index(true));
        assertTrue(PlaybackScanGate.isPaused());
        assertEquals(80, SingleVideoIndexer.findVideo(cr, selected.getPath()));
        resumeScans();

        String root = Environment.getExternalStorageDirectory().getPath();
        VideoStoreImportImpl.ReconciliationSnapshot snapshot = VideoStoreImportImpl.loadMountedStorageSnapshot(
                cr, Collections.singletonList(new VideoStoreImportImpl.StorageLocation(
                        root, VolumeState.STORAGE_ID_PRIMARY_VOLUME, true)));
        VideoStoreImportImpl importer = new VideoStoreImportImpl(app);
        try {
            assertEquals(1, importer.copySnapshotData(cr, snapshot));
            try (Cursor rows = cr.query(VideoStoreInternal.FILES_IMPORT, new String[]{"_id"},
                    "_id IN (20,80)", null, "_id")) {
                assertEquals(2, rows.getCount());
            }
        } finally {
            importer.destroy();
        }
    }

    @Test
    public void automaticIndexHonorsNomediaAndManualRequestCanRetry() throws Exception {
        File marker = new File(selected.getParentFile(), ".nomedia");
        assertTrue(marker.createNewFile());
        try {
            assertEquals(-1, index(false));
            assertEquals(80, index(true));
        } finally {
            marker.delete();
        }
    }

    public static class Media extends ContentProvider {
        String path;

        @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String order) {
            MatrixCursor c = new MatrixCursor(projection);
            if (args.length > 1) add(c, 20, new File(path).getParent() + "/Earlier.mkv");
            add(c, 80, path);
            return c;
        }

        private void add(MatrixCursor c, int id, String path) {
            c.newRow().add("_id", id).add("_data", path).add("_display_name", new File(path).getName())
                    .add("_size", 123456L).add("date_modified", 100L);
        }

        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new AssertionError(); }
        @Override public int delete(Uri uri, String where, String[] args) { throw new AssertionError(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new AssertionError(); }
    }
}

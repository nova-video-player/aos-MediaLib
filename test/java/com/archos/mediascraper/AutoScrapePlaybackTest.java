// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediascraper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Looper;
import android.provider.BaseColumns;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.video.PlaybackScanGate;
import com.archos.mediaprovider.video.VideoStore;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkCapabilities;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class AutoScrapePlaybackTest {
    @Test
    public void playbackMidScrapeClosesCursorAndResumesAfterLastProcessedFile() throws Exception {
        ArchosUtils.setGlobalContext(RuntimeEnvironment.getApplication());
        Files files = Robolectric.setupContentProvider(Files.class, VideoStore.AUTHORITY);
        ServiceController<AutoScrapeService> controller =
                Robolectric.buildService(AutoScrapeService.class).create();
        try {
            ConnectivityManager network = controller.get().getSystemService(ConnectivityManager.class);
            NetworkCapabilities wifi = ShadowNetworkCapabilities.newInstance();
            Shadows.shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI);
            Shadows.shadowOf(network).setNetworkCapabilities(network.getActiveNetwork(), wifi);
            controller.get().startScraping(false, false);
            assertTrue("first window closed", files.firstWindowClosed.await(10, TimeUnit.SECONDS));
            assertTrue(PlaybackScanGate.isPaused());
            assertEquals(Collections.singletonList(7), files.processed);
            assertEquals(Collections.singletonList(-1), files.windows);

            files.gate.playbackStopped();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            files.worker.join(10_000);
            assertFalse(files.worker.isAlive());
            assertEquals(Arrays.asList(7, 23, 41), files.processed);
            assertEquals(Arrays.asList(-1, 7, 41), files.windows);
        } finally {
            controller.destroy();
            files.gate.playbackStopped();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            ArchosUtils.setGlobalContext(null);
        }
    }

    public static class Files extends ContentProvider {
        final PlaybackScanGate gate = new PlaybackScanGate();
        final CountDownLatch firstWindowClosed = new CountDownLatch(1);
        final List<Integer> processed = new ArrayList<>();
        final List<Integer> windows = new ArrayList<>();
        Thread worker;

        @Override
        public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
            boolean window = uri.getQueryParameter("limit") != null;
            int after = window ? Integer.parseInt(args[1]) : -1;
            if (window) windows.add(after);
            MatrixCursor cursor = new MatrixCursor(columns) {
                @Override public void close() {
                    super.close();
                    if (window && after == -1) firstWindowClosed.countDown();
                }
            };
            // Keep completed rows visible so restarting at the beginning would repeat a write.
            // VTS files take the deterministic not-found path without an online lookup.
            for (int id : new int[]{7, 23, 41}) {
                if (id <= after) continue;
                cursor.newRow().add(BaseColumns._ID, id)
                        .add(VideoStore.MediaColumns.DATA, "file:///Movies/VTS_" + id + ".vob")
                        .add(VideoStore.MediaColumns.TITLE, "VTS_" + id)
                        .add(VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID, 0);
            }
            return cursor;
        }

        @Override
        public int update(Uri uri, ContentValues values, String selection, String[] args) {
            processed.add(Integer.parseInt(args[0]));
            if (processed.size() == 1) {
                worker = Thread.currentThread();
                gate.playbackStarted();
            }
            return 1;
        }

        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return null; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new AssertionError(); }
        @Override public int delete(Uri uri, String where, String[] args) { throw new AssertionError(); }
    }
}

// Copyright 2026 Courville Software
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Looper;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleRegistry;
import androidx.lifecycle.ProcessLifecycleOwner;

import com.archos.environment.ArchosUtils;
import com.archos.filecorelibrary.MetaFile2;
import com.archos.filecorelibrary.RawLister;
import com.archos.filecorelibrary.sftp.SFTPSession;
import com.archos.filecorelibrary.sshj.SshjUtils;
import com.archos.mediacenter.filecoreextension.upnp2.MetaFileFactoryWithUpnp;
import com.archos.mediaprovider.ArchosMediaIntent;
import com.archos.mediaprovider.NetworkScanner;
import com.archos.mediascraper.AutoScrapeService;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.SftpATTRS;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class NetworkScannerServiceVideoTest {

    @Before
    public void setUp() {
        AutoScrapeService.resetNetworkScanCount();
    }

    @After
    public void tearDown() {
        AutoScrapeService.resetNetworkScanCount();
    }

    @Test
    public void foregroundSftpRefreshStartsAfterPreviousScannerWasDestroyed() {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        LifecycleRegistry process = (LifecycleRegistry) ProcessLifecycleOwner.get().getLifecycle();
        process.setCurrentState(Lifecycle.State.STARTED);
        try {
            requestSftpScan(app, "sftp://server/Movies/");
            Robolectric.buildService(NetworkScannerServiceVideo.class).create().destroy();
            requestSftpScan(app, "sftp://server/Shows/");
            long batch = AutoScrapeService.startNetworkScanBatch(1);
            Intent refresh = new Intent(ArchosMediaIntent.ACTION_VIDEO_SCANNER_SCAN_FILE, Uri.parse("sftp://server/Shows/"))
                    .putExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, batch);
            new VideoStoreImportReceiver().onReceive(app, refresh);
            Intent started = nextStart(app, NetworkScannerServiceVideo.class);
            assertEquals(batch, started.getLongExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, -1));
        } finally {
            process.setCurrentState(Lifecycle.State.CREATED);
            ArchosUtils.setGlobalContext(null);
        }
    }

    private static void requestSftpScan(Application app, String path) {
        Uri uri = Uri.parse(path);
        NetworkScanner.scanVideos(app, uri);
        List<Intent> broadcasts = Shadows.shadowOf(app).getBroadcastIntents();
        new VideoStoreImportReceiver().onReceive(app, broadcasts.get(broadcasts.size() - 1));
        assertEquals(uri, nextStart(app, NetworkScannerServiceVideo.class).getData());
    }

    private static Intent nextStart(Application app, Class<?> service) {
        Intent started;
        do {
            started = Shadows.shadowOf(app).getNextStartedService();
            assertNotNull(service.getSimpleName() + " was not started", started);
        } while (!service.getName().equals(started.getComponent().getClassName()));
        return started;
    }

    @Test
    public void sftpListingIndexesVideoAndRequestsScrape() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        SshjUtils.getInstance(app);
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        ServiceController<NetworkScannerServiceVideo> controller =
                Robolectric.buildService(NetworkScannerServiceVideo.class).create();
        Uri root = Uri.parse("sftp://server/Movies/");
        try (MockedStatic<SFTPSession> sessions = mockStatic(SFTPSession.class)) {
            // Fake only the transport. Exercise URI resolution, SFTPRawLister and the provider.
            SFTPSession session = mock(SFTPSession.class);
            sessions.when(SFTPSession::getInstance).thenReturn(session);
            ChannelSftp channel = mock(ChannelSftp.class);
            when(session.getSFTPChannel(root)).thenReturn(channel);
            SftpATTRS directory = mock(SftpATTRS.class);
            when(directory.isDir()).thenReturn(true);
            when(channel.stat(root.getPath())).thenReturn(directory);
            ChannelSftp.LsEntry movie = mock(ChannelSftp.LsEntry.class);
            when(movie.getFilename()).thenReturn("Film.mkv");
            SftpATTRS file = mock(SftpATTRS.class);
            when(file.getSize()).thenReturn(100_000_000L);
            when(movie.getAttrs()).thenReturn(file);
            when(channel.ls(root.getPath())).thenReturn(new Vector<>(Collections.singletonList(movie)));

            controller.get().doScan(root, AutoScrapeService.STANDALONE_SCAN_BATCH_ID);

            verify(channel).ls(root.getPath());
            try (Cursor rows = app.getContentResolver().query(VideoStoreInternal.FILES_SCANNED,
                    new String[]{"_id"}, "_data=?", new String[]{root + "Film.mkv"}, null)) {
                assertEquals(1, rows.getCount());
            }
            assertTrue(nextStart(app, AutoScrapeService.class).getBooleanExtra("FORCE_AFTER_NETWORK_SCAN", false));
        } finally {
            LoaderUtils.clearPostScanScrapePending(app);
            controller.destroy();
            ArchosUtils.setGlobalContext(null);
        }
    }

    @Test
    public void unindexableRefreshMemberReleasesItsSlotAndPreservesEarlierSuccess() {
        Application app = RuntimeEnvironment.getApplication();
        LifecycleRegistry process = (LifecycleRegistry) ProcessLifecycleOwner.get().getLifecycle();
        process.setCurrentState(Lifecycle.State.STARTED);
        try {
            long batch = AutoScrapeService.startNetworkScanBatch(2);
            AutoScrapeService.completeNetworkScan(batch, false, true);
            Intent scan = new Intent(ArchosMediaIntent.ACTION_VIDEO_SCANNER_SCAN_FILE, Uri.parse("sftp://server"))
                    .putExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, batch);
            new VideoStoreImportReceiver().onReceive(app, scan);
            assertEquals(0, AutoScrapeService.getNetworkScanCount());
            assertTrue(nextStart(app, AutoScrapeService.class).getBooleanExtra("FORCE_AFTER_NETWORK_SCAN", false));
        } finally {
            LoaderUtils.clearPostScanScrapePending(app);
            process.setCurrentState(Lifecycle.State.CREATED);
        }
    }

    @Test
    public void backgroundRefreshCannotLeaveAnUnstartedBatchPending() {
        Application app = RuntimeEnvironment.getApplication();
        LifecycleRegistry process = (LifecycleRegistry) ProcessLifecycleOwner.get().getLifecycle();
        process.setCurrentState(Lifecycle.State.CREATED);
        long batch = AutoScrapeService.startNetworkScanBatch(1);
        Intent scan = new Intent(ArchosMediaIntent.ACTION_VIDEO_SCANNER_SCAN_FILE, Uri.parse("sftp://server/Movies/"))
                .putExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, batch);
        new VideoStoreImportReceiver().onReceive(app, scan);
        assertNull(Shadows.shadowOf(app).getNextStartedService());
        assertEquals(0, AutoScrapeService.getNetworkScanCount());
    }

    @Test
    public void duplicateQueuedRequestReleasesItsBatchSlot() throws Exception {
        NetworkScannerServiceVideo service = new NetworkScannerServiceVideo();
        Uri uri = Uri.parse("smb://server/share");
        queuedRequests(service).put(uri.toString(), new Object());
        long batchId = AutoScrapeService.startNetworkScanBatch(1);
        Intent intent = new Intent(ArchosMediaIntent.ACTION_VIDEO_SCANNER_SCAN_FILE, uri)
                .putExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, batchId);

        service.onStartCommand(intent, 0, 1);

        assertEquals(0, AutoScrapeService.getNetworkScanCount());
    }

    @Test
    public void uncheckedScanFailureStillCompletesBatch() {
        RuntimeException failure = new RuntimeException("injected scan failure");
        NetworkScannerServiceVideo service = new NetworkScannerServiceVideo() {
            @Override
            ScanResult performScan(Uri what) {
                throw failure;
            }
        };
        long batchId = AutoScrapeService.startNetworkScanBatch(1);

        try {
            service.doScan(Uri.parse("smb://server/share"), batchId);
            fail("Expected the injected scan failure");
        } catch (RuntimeException actual) {
            assertSame(failure, actual);
        }

        assertEquals(0, AutoScrapeService.getNetworkScanCount());
    }

    @Test
    public void missingFolderHandleCompletesAsUnresolved() {
        Uri uri = Uri.parse("smb://router/share/Movies/");
        MetaFile2 missing = mock(MetaFile2.class);
        when(missing.getUri()).thenReturn(uri);
        try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
            factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(uri)).thenReturn(missing);
            NetworkScannerServiceVideo.ScanResult result = new NetworkScannerServiceVideo().performScan(uri);
            assertFalse(result.resolved);
            assertFalse(result.hadDbError);
        }
    }

    @Test
    public void nullListingPreservesIndexedSubtreeUntilSuccessfulEmptyListing() throws Exception {
        Uri rootUri = Uri.parse("smb://router/share/");
        MetaFile2 root = mockDirectory(rootUri);
        MetaFile2 movies = mockDirectory(Uri.withAppendedPath(rootUri, "Movies"));
        when(root.getRawListerInstance().getFileList()).thenReturn(Collections.singletonList(movies));
        when(movies.getRawListerInstance().getFileList()).thenReturn(null).thenReturn(Collections.emptyList());

        ArchosUtils.setGlobalContext(RuntimeEnvironment.getApplication());
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        ServiceController<NetworkScannerServiceVideo> controller = Robolectric.buildService(NetworkScannerServiceVideo.class).create();
        try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
            factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(rootUri)).thenReturn(root);
            ContentResolver resolver = controller.get().getContentResolver();
            ContentValues row = new ContentValues();
            row.put("_data", "smb://router/share/Movies/film.mkv");
            Uri original = resolver.insert(VideoStoreInternal.FILES_SCANNED, row);
            row.put("_data", "smb://router/share/removed.mkv");
            resolver.insert(VideoStoreInternal.FILES_SCANNED, row);

            controller.get().performScan(rootUri);
            try (Cursor rows = resolver.query(VideoStoreInternal.FILES_SCANNED, new String[]{"_id"}, null, null, null)) {
                assertEquals(1, rows.getCount());
                rows.moveToFirst();
                assertEquals(android.content.ContentUris.parseId(original), rows.getLong(0));
            }
            controller.get().performScan(rootUri);
            try (Cursor rows = resolver.query(VideoStoreInternal.FILES_SCANNED, new String[]{"_id"}, null, null, null)) {
                assertEquals(0, rows.getCount());
            }
        } finally {
            controller.destroy();
            ArchosUtils.setGlobalContext(null);
        }
    }

    @Test
    public void playbackPausesNetworkTraversalWithoutFinishingBatchOrDeletingUnvisitedRows() throws Exception {
        verifyPausedTraversal(false);
    }

    @Test
    public void shutdownDuringPlaybackAbortsTraversalWithoutReconcilingPartialListing() throws Exception {
        verifyPausedTraversal(true);
    }

    private void verifyPausedTraversal(boolean shutdown) throws Exception {
        PlaybackScanGate gate = new PlaybackScanGate();
        Uri uri = Uri.parse("smb://router/share/");
        MetaFile2 root = mockDirectory(uri);
        MetaFile2 child = mockDirectory(Uri.withAppendedPath(uri, "Movies"));
        when(root.getRawListerInstance().getFileList()).thenAnswer(call -> {
            gate.playbackStarted();
            return Collections.singletonList(child);
        });
        when(child.getRawListerInstance().getFileList()).thenReturn(Collections.emptyList());
        ArchosUtils.setGlobalContext(RuntimeEnvironment.getApplication());
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        ServiceController<NetworkScannerServiceVideo> controller =
                Robolectric.buildService(NetworkScannerServiceVideo.class).create();
        NetworkScannerServiceVideo service = controller.get();
        ContentResolver resolver = service.getContentResolver();
        ContentValues row = new ContentValues();
        row.put("_data", "smb://router/share/Movies/stale.mkv");
        resolver.insert(VideoStoreInternal.FILES_SCANNED, row);
        CountDownLatch paused = new CountDownLatch(1);
        WifiManager.WifiLock lock = mock(WifiManager.WifiLock.class);
        service.wifiLock = lock;
        doAnswer(call -> { paused.countDown(); return null; }).when(lock).release();
        long batch = AutoScrapeService.startNetworkScanBatch(1);
        FutureTask<Void> scan = new FutureTask<>(() -> {
            try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
                factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(uri)).thenReturn(root);
                service.doScan(uri, batch);
            }
            return null;
        });
        new Thread(scan).start();
        try {
            assertTrue(paused.await(10, TimeUnit.SECONDS));
            assertEquals(1, AutoScrapeService.getNetworkScanCount());
            verify(child.getRawListerInstance(), never()).getFileList();
            assertEquals(1, indexedRows(resolver));
            if (shutdown) {
                controller.destroy();
            } else {
                gate.playbackStopped();
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            }
            scan.get(10, TimeUnit.SECONDS);
            assertEquals(0, AutoScrapeService.getNetworkScanCount());
            verify(root.getRawListerInstance()).getFileList();
            verify(child.getRawListerInstance(), times(shutdown ? 0 : 1)).getFileList();
            verify(lock, times(shutdown ? 1 : 2)).acquire();
            verify(lock, times(shutdown ? 1 : 2)).release();
            assertEquals(shutdown ? 1 : 0, indexedRows(resolver));
        } finally {
            gate.playbackStopped();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            if (!shutdown) controller.destroy();
            ArchosUtils.setGlobalContext(null);
        }
    }

    private int indexedRows(ContentResolver resolver) {
        try (Cursor rows = resolver.query(VideoStoreInternal.FILES_SCANNED, new String[]{"_id"},
                null, null, null)) {
            return rows.getCount();
        }
    }

    private static MetaFile2 mockDirectory(Uri uri) {
        MetaFile2 dir = mock(MetaFile2.class);
        RawLister lister = mock(RawLister.class);
        when(dir.getUri()).thenReturn(uri);
        when(dir.getName()).thenReturn(uri.getLastPathSegment());
        when(dir.isDirectory()).thenReturn(true);
        when(dir.getRawListerInstance()).thenReturn(lister);
        return dir;
    }

    @Test
    public void updateScanNotificationPostsNotification() {
        NetworkScannerServiceVideo service = org.robolectric.Robolectric.buildService(NetworkScannerServiceVideo.class).create().get();
        service.updateScanNotification("smb://server/share/folder", 25);
        android.app.NotificationManager nm = (android.app.NotificationManager) service.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
        android.app.Notification notif = org.robolectric.Shadows.shadowOf(nm).getNotification(NetworkScannerServiceVideo.NOTIFICATION_ID);
        org.junit.Assert.assertNotNull(notif);
        org.junit.Assert.assertTrue(notif.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString().contains("25"));
    }

    @Test
    public void updateDeleteNotificationPostsNotification() {
        NetworkScannerServiceVideo service = org.robolectric.Robolectric.buildService(NetworkScannerServiceVideo.class).create().get();
        service.updateDeleteNotification("smb://server/share/folder", 50);
        android.app.NotificationManager nm = (android.app.NotificationManager) service.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
        android.app.Notification notif = org.robolectric.Shadows.shadowOf(nm).getNotification(NetworkScannerServiceVideo.NOTIFICATION_ID);
        org.junit.Assert.assertNotNull(notif);
        org.junit.Assert.assertTrue(notif.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString().contains("50"));
    }

    @Test
    public void videoStoreImportServiceUpdateDeleteNotificationPostsNotification() {
        VideoStoreImportService service = org.robolectric.Robolectric.buildService(VideoStoreImportService.class).create().get();
        service.updateDeleteNotification(12, "/sdcard/Movies/test.mp4");
        android.app.NotificationManager nm = (android.app.NotificationManager) service.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
        android.app.Notification notif = org.robolectric.Shadows.shadowOf(nm).getNotification(VideoStoreImportService.NOTIFICATION_ID);
        org.junit.Assert.assertNotNull(notif);
        org.junit.Assert.assertTrue(notif.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString().contains("12"));
    }

    @Test
    public void formatNotificationBodySplitsShareAndSubdir() {
        String[] lines = NetworkScannerServiceVideo.formatNotificationBody(
                "smb://server/share",
                "smb://server/share/Movies/Action"
        );
        assertEquals("smb://server/share", lines[0]);
        assertEquals("/Movies/Action", lines[1]);

        String[] rootLines = NetworkScannerServiceVideo.formatNotificationBody(
                "smb://server/share",
                "smb://server/share"
        );
        assertEquals("smb://server/share", rootLines[0]);
        assertEquals("/", rootLines[1]);
    }

    @Test
    public void formatNotificationBodyPreservesPortNumbers() {
        String[] lines = NetworkScannerServiceVideo.formatNotificationBody(
                "upnp://192.168.1.50:50001/v/Media",
                "upnp://192.168.1.50:50001/v/Media/Movies"
        );
        assertEquals("upnp://192.168.1.50:50001/v/Media", lines[0]);
        assertEquals("/Movies", lines[1]);
    }

    @SuppressWarnings("unchecked")
    private static ConcurrentHashMap<String, Object> queuedRequests(
            NetworkScannerServiceVideo service) throws Exception {
        Field field = NetworkScannerServiceVideo.class.getDeclaredField("mScanRequests");
        field.setAccessible(true);
        return (ConcurrentHashMap<String, Object>) field.get(service);
    }
}

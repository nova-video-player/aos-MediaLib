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
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.ServiceConnection;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.provider.MediaStore;

import com.archos.environment.ArchosUtils;
import com.archos.medialib.IMediaMetadataRetriever;
import com.archos.medialib.MediaMetadata;
import com.archos.mediaprovider.ImportState;
import com.archos.mediaprovider.MediaRetrieverServiceClient;
import com.archos.mediaprovider.ThreadGate;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.VolumeState;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowEnvironment;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {Config.OLDEST_SDK, 28, 33})
public class VideoStoreImportNotificationTest {
    private ServiceController<VideoStoreImportService> controller;
    private VideoStoreImportService service;
    private VideoStoreImportImpl importer;
    private ContentResolver resolver;
    private MediaRetrieverServiceClient retriever;
    private NotificationManager notifications;

    @Before
    public void setUp() throws Exception {
        controller = Robolectric.buildService(VideoStoreImportService.class).create();
        service = controller.get();
        importer = ReflectionHelpers.getField(service, "mImporter");
        MediaRetrieverServiceClient original = ReflectionHelpers.getField(importer, "mMediaRetrieverServiceClient");
        original.unbindAndDestroy();
        retriever = mock(MediaRetrieverServiceClient.class);
        ReflectionHelpers.setField(importer, "mMediaRetrieverServiceClient", retriever);
        resolver = mock(ContentResolver.class);
        when(resolver.applyBatch(eq(VideoStore.AUTHORITY), any()))
                .thenReturn(new ContentProviderResult[]{new ContentProviderResult(1)});
        notifications = (NotificationManager) service.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    @After
    public void tearDown() {
        controller.destroy();
        ImportState.VIDEO.setDirty(false);
        ImportState.VIDEO.setRemainingCount(0);
        ImportState.VIDEO.setState(ImportState.State.IDLE);
    }

    @Test
    public void screenshotIsClassifiedWithoutVideoRetrievalOrNotification() throws Exception {
        MatrixCursor cursor = scanCursor();
        cursor.addRow(new Object[] {42L, "/storage/emulated/0/Pictures/Screenshots/test.png", 0, 0});

        scan(cursor);

        assertNull(notification());
        verifyNoInteractions(retriever);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<ArrayList<ContentProviderOperation>> operations =
                ArgumentCaptor.forClass(ArrayList.class);
        verify(resolver).applyBatch(eq(VideoStore.AUTHORITY), operations.capture());
        assertEquals(1, operations.getValue().size());
        ContentValues values = operations.getValue().get(0).resolveValueBackReferences(
                null, 0);
        assertEquals("image/png", values.getAsString(MediaStore.MediaColumns.MIME_TYPE));
        assertEquals(Integer.valueOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE),
                values.getAsInteger(MediaStore.Files.FileColumns.MEDIA_TYPE));
        assertTrue(values.getAsLong(VideoStoreInternal.FILES_EXTRA_COLUMN_SCAN_STATE) > 0);
        assertTrue(cursor.isClosed());
    }

    @Test
    public void videoProgressIsRemovedOnCompletionWhileServiceStaysAlive() throws Exception {
        MatrixCursor cursor = scanCursor();
        cursor.addRow(new Object[] {43L, "/storage/emulated/0/Movies/test.mp4", 1, 0});

        scan(cursor);

        assertNotNull(notification());
        assertEquals("file:///storage/emulated/0/Movies/test.mp4",
                notification().extras.getString(Notification.EXTRA_TEXT));
        verify(retriever).getMetadata(eq("/storage/emulated/0/Movies/test.mp4"),
                any(), any());
        finishWork();
        assertNull(notification());
        assertTrue(service.mHandler.getLooper().getThread().isAlive());
    }

    @Test
    public void emptyScanStillClearsPreviouslyPostedProgress() throws Exception {
        service.updateScanNotification(0, "file:///storage/emulated/0/Pictures/test.png");
        assertNotNull(notification());

        scan(scanCursor());
        finishWork();

        assertNull(notification());
        verifyNoInteractions(resolver, retriever);
    }

    @Test
    public void nullCursorDoesNotPreventCompletion() throws Exception {
        service.updateScanNotification(0, "test.mp4");

        scan(null);
        finishWork();

        assertNull(notification());
        verifyNoInteractions(resolver, retriever);
    }

    @Test
    public void cleanupProgressIsAlsoRemovedOnCompletion() {
        service.updateDeleteNotification(1, "/storage/emulated/0/Movies/removed.mp4");
        assertNotNull(notification());

        finishWork();

        assertNull(notification());
    }

    @Test
    @Config(sdk = 33)
    public void scanRequestsTraktOnlyWhenItSuppliesAMissingDuration() throws Exception {
        String path = "/storage/emulated/0/Movies/test.mp4";
        MediaMetadata metadata = mock(MediaMetadata.class);
        when(metadata.has(IMediaMetadataRetriever.METADATA_KEY_DURATION)).thenReturn(true);
        when(metadata.getString(IMediaMetadataRetriever.METADATA_KEY_DURATION)).thenReturn("100000");
        when(retriever.getMetadata(eq(path), any(), any())).thenReturn(metadata);
        MatrixCursor missing = scanCursor();
        missing.addRow(new Object[] {43L, path, 1, 0});
        assertTrue(scan(missing));
        MatrixCursor known = scanCursor();
        known.addRow(new Object[] {43L, path, 1, 100000});
        assertFalse(scan(known));
    }

    @Test
    @Config(sdk = 28)
    public void cleanupDuringImportPreservesPendingRemount() {
        Shadows.shadowOf(service.getApplication()).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        ReflectionHelpers.setStaticField(VideoStoreImportService.class, "isForeground", true);
        VideoStoreImportImpl worker = mock(VideoStoreImportImpl.class);
        ReflectionHelpers.setField(service, "mImporter", worker);
        doAnswer(call -> {
            service.onStop(null);
            return null;
        }).when(worker).doFullImport();
        ImportState.VIDEO.setDirty(true);
        try {
            service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));
            verify(worker).interruptImport();
            verify(worker).destroy();
            assertTrue(ImportState.VIDEO.isDirty());
        } finally {
            ImportState.VIDEO.setDirty(false);
        }
    }

    private void prepareImport() {
        Shadows.shadowOf(service.getApplication()).grantPermissions(Build.VERSION.SDK_INT >= 33
                ? android.Manifest.permission.READ_MEDIA_VIDEO : android.Manifest.permission.READ_EXTERNAL_STORAGE);
        ShadowEnvironment.setExternalStorageState(Environment.MEDIA_MOUNTED);
        ReflectionHelpers.setStaticField(VideoStoreImportService.class, "isForeground", true);
        ReflectionHelpers.setField(importer, "mCr", resolver);
        ReflectionHelpers.setField(importer, "mImportPathsInitialized", true);
        ImportState.VIDEO.setDirty(false);
    }

    @Test
    @Config(sdk = 33)
    public void unchangedImportDrainsVobQueueAndProtectsUnselectedCollectionArtwork() throws IOException {
        prepareImport();
        SQLiteDatabase db = VideoDb.get(service);
        File poster = File.createTempFile("alternative", ".jpg", service.getCacheDir());
        db.execSQL("INSERT INTO movie_collection(m_coll_id,m_coll_name) VALUES(10,'Saga')");
        db.execSQL("INSERT INTO movie_collection_posters(m_coll_id,m_coll_po_large_file)"
                + " VALUES(10,?)", new Object[]{poster.getPath()});
        db.execSQL("INSERT INTO delete_files(name) VALUES(?)", new Object[]{poster.getPath()});
        db.execSQL("INSERT INTO vob_insert(name) VALUES(NULL),('invalid''bucket')");
        service.processDeleteFileAndVobCallback(false);
        assertEquals(0, DatabaseUtils.queryNumEntries(db, "vob_insert"));
        assertEquals(0, DatabaseUtils.queryNumEntries(db, "delete_files"));
        assertTrue(poster.isFile());
    }

    private MatrixCursor mediaRows(int size) {
        MatrixCursor cursor = new MatrixCursor(new String[]{"_id", "_data"});
        for (int i = 0; i < size; i++) cursor.addRow(new Object[]{i + 1L, null});
        return cursor;
    }

    @Test
    @Config(sdk = 33)
    public void queuedIncrementalRetriesDirtyImportInFullAndClearsItOnSuccess() {
        prepareImport();
        ImportState.VIDEO.setDirty(true);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(mediaRows(0));
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenReturn(mediaRows(0));
        ArchosUtils.setGlobalContext(service.getApplication());
        try {
            service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_INCR));
            verify(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                    any(), eq("_id"), any(CancellationSignal.class));
            assertFalse(ImportState.VIDEO.isDirty());
            service.onStop(null);
            assertFalse(ImportState.VIDEO.isDirty());
        } finally {
            ArchosUtils.setGlobalContext(null);
        }
    }

    private void startImportOnTestLooper() {
        prepareImport();
        service.mHandler = new Handler(Looper.getMainLooper(), service);
        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));
    }

    private void advanceSeconds(int seconds) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    private void verifyCountAttempts(int attempts) {
        verify(resolver, times(attempts)).query(eq(MediaStore.Files.getContentUri("external")),
                any(), any(), any(), eq("_id"), any(CancellationSignal.class));
    }

    @Test
    @Config(sdk = 33)
    public void transientFailureRecoversInSameSessionAndResetsBackoff() {
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(null, mediaRows(0), null);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenReturn(mediaRows(0));
        ArchosUtils.setGlobalContext(service.getApplication());
        try {
            startImportOnTestLooper();
            assertTrue(ImportState.VIDEO.isDirty());
            advanceSeconds(4);
            verifyCountAttempts(1);
            advanceSeconds(1);
            verifyCountAttempts(2);
            assertFalse(ImportState.VIDEO.isDirty());
            service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));
            advanceSeconds(5);
            verifyCountAttempts(4);
        } finally {
            ArchosUtils.setGlobalContext(null);
        }
    }

    @Test
    @Config(sdk = 33)
    public void repeatedFailuresBackOffThenWaitForMediaStoreChange() {
        startImportOnTestLooper();
        ContentObserver observer = ReflectionHelpers.getField(service, "mContentObserver");
        int attempts = 1;
        for (int delay : new int[]{5, 15, 60}) {
            observer.onChange(false);
            advanceSeconds(delay - 1);
            verifyCountAttempts(attempts);
            advanceSeconds(1);
            verifyCountAttempts(++attempts);
        }
        advanceSeconds(300);
        verifyCountAttempts(4);
        assertTrue(ImportState.VIDEO.isDirty());
        observer.onChange(false);
        observer.onChange(false);
        advanceSeconds(59);
        verifyCountAttempts(4);
        advanceSeconds(1);
        verifyCountAttempts(5);
        advanceSeconds(300);
        verifyCountAttempts(5);
    }

    @Test
    @Config(sdk = 33)
    public void remountRestoresExhaustedRetriesButScannerFinishedDoesNot() {
        startImportOnTestLooper();
        service.watchVolumes(new VolumeState(service));
        advanceSeconds(300);
        verifyCountAttempts(4);

        Uri drive = Uri.parse("file:///storage/1234-5678");
        service.onStartCommand(new Intent(Intent.ACTION_MEDIA_SCANNER_FINISHED, drive), 0, 1);
        advanceSeconds(300);
        verifyCountAttempts(5);

        service.sendBroadcast(new Intent(Intent.ACTION_MEDIA_EJECT, drive));
        service.sendBroadcast(new Intent(Intent.ACTION_MEDIA_MOUNTED, drive));
        advanceSeconds(1);
        verifyCountAttempts(6);
        int attempts = 6;
        for (int delay : new int[]{5, 15, 60}) {
            advanceSeconds(delay - 1);
            verifyCountAttempts(attempts);
            advanceSeconds(1);
            verifyCountAttempts(++attempts);
        }
        advanceSeconds(300);
        verifyCountAttempts(9);
    }

    @Test
    @Config(sdk = 33)
    public void stopWithRetryPendingLeavesRecoveryToNextService() {
        startImportOnTestLooper();
        ContentObserver observer = ReflectionHelpers.getField(service, "mContentObserver");
        service.onStop(null);
        observer.onChange(false);
        assertFalse(service.mHandler.hasMessages(VideoStoreImportService.MESSAGE_IMPORT_FULL));
        assertFalse(service.mHandler.hasMessages(VideoStoreImportService.MESSAGE_IMPORT_INCR));
        assertTrue(ImportState.VIDEO.isDirty());
    }

    @Test
    @Config(sdk = 33)
    public void stopDuringIncrementalSnapshotKeepsCleanWatermark() {
        prepareImport();
        when(resolver.query(eq(VideoStoreInternal.FILES_IMPORT), any(), any(Bundle.class), isNull()))
                .thenAnswer(call -> mediaRows(0));
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenAnswer(call -> {
            service.onStop(null);
            return null;
        });
        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_INCR));
        verify(retriever).unbindAndDestroy();
        assertFalse(ImportState.VIDEO.isDirty());
    }

    @Test
    @Config(sdk = 33)
    public void stopDuringIncrementalCopyRequiresFullImport() {
        prepareImport();
        MatrixCursor page = new MatrixCursor(new String[]{"_id", "_data"});
        page.addRow(new Object[]{500L, Environment.getExternalStorageDirectory() + "/Movies/High.mkv"});
        when(resolver.query(eq(VideoStoreInternal.FILES_IMPORT), any(), any(Bundle.class), isNull()))
                .thenAnswer(call -> mediaRows(0));
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenReturn(page);
        when(resolver.bulkInsert(eq(VideoStoreInternal.FILES_IMPORT), any())).thenAnswer(call -> {
            service.onStop(null);
            return 1;
        });
        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_INCR));
        verify(resolver).bulkInsert(eq(VideoStoreInternal.FILES_IMPORT), any());
        assertTrue(ImportState.VIDEO.isDirty());
    }

    @Test
    @Config(sdk = 33)
    public void missingCountIsNotAnEmptyLibrary() {
        prepareImport();
        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));
        verify(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class));
        verify(resolver, never()).query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class));
        assertTrue(ImportState.VIDEO.isDirty());
    }

    @Test
    @Config(sdk = 33)
    public void nullCopyPageStopsBeforeQueryingVisibleIds() {
        prepareImport();
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(mediaRows(1));

        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));

        ArgumentCaptor<Bundle> page = ArgumentCaptor.forClass(Bundle.class);
        verify(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(),
                page.capture(), any(CancellationSignal.class));
        assertNotNull(page.getValue().getString(ContentResolver.QUERY_ARG_SQL_SELECTION));
        assertTrue(ImportState.VIDEO.isDirty());
        verifyNoInteractions(retriever);
    }

    @Test
    @Config(sdk = 28)
    public void shortLegacyCopyPageRequiresFullRetry() {
        prepareImport();
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(mediaRows(2));
        MatrixCursor page = mediaRows(1);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id ASC LIMIT 0,2"), any(CancellationSignal.class))).thenReturn(page);

        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));

        assertTrue(page.isClosed());
        assertTrue(ImportState.VIDEO.isDirty());
        verify(resolver, never()).bulkInsert(any(), any());
    }

    @Test
    @Config(sdk = 28)
    public void failedSecondVisiblePageDoesNotHideFilesUsingPartialIds() {
        prepareImport();
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(mediaRows(0));
        MatrixCursor page = mediaRows(2500);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id LIMIT 2500 OFFSET 0"), any(CancellationSignal.class))).thenReturn(page);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id LIMIT 2500 OFFSET 2500"), any(CancellationSignal.class)))
                .thenThrow(new IllegalStateException("MediaProvider unavailable"));

        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL));

        assertTrue(page.isClosed());
        verify(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id LIMIT 2500 OFFSET 2500"), any(CancellationSignal.class));
        assertTrue(ImportState.VIDEO.isDirty());
        verify(resolver, never()).update(any(), any(), any(), any());
        verifyNoInteractions(retriever);
    }

    @Test
    @Config(sdk = 33)
    public void incompleteIncrementalSnapshotRequiresFullRetryWithoutPagedFallback() {
        prepareImport();
        when(resolver.query(eq(VideoStoreInternal.FILES_IMPORT), any(), any(Bundle.class), isNull()))
                .thenAnswer(call -> mediaRows(0));

        service.handleMessage(Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_INCR));

        verify(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class));
        verify(resolver, never()).query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class));
        assertTrue(ImportState.VIDEO.isDirty());
    }

    @Test
    @Config(sdk = 33)
    public void copyPagesAndVisibleIdsShareTheImportCancellationSignal() {
        prepareImport();
        Cursor count = mock(Cursor.class);
        when(count.getCount()).thenReturn(2501);
        ArgumentCaptor<CancellationSignal> signal = ArgumentCaptor.forClass(CancellationSignal.class);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), signal.capture())).thenReturn(count);
        List<Bundle> pages = new ArrayList<>();
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenAnswer(call -> {
            assertEquals(signal.getValue(), call.getArgument(3));
            pages.add(call.getArgument(2));
            if (pages.size() == 3) {
                importer.interruptImport();
                signal.getValue().throwIfCanceled();
            }
            return mediaRows(pages.get(pages.size() - 1).getInt(ContentResolver.QUERY_ARG_LIMIT));
        });

        importer.doFullImport();

        verify(count).close();
        assertEquals(3, pages.size());
        assertEquals(2500, pages.get(0).getInt(ContentResolver.QUERY_ARG_LIMIT));
        assertEquals(0, pages.get(0).getInt(ContentResolver.QUERY_ARG_OFFSET, -1));
        assertEquals(2500, pages.get(1).getInt(ContentResolver.QUERY_ARG_OFFSET));
        assertEquals(1, pages.get(1).getInt(ContentResolver.QUERY_ARG_LIMIT));
        assertNull(pages.get(2).getString(ContentResolver.QUERY_ARG_SQL_SELECTION));
        assertTrue(signal.getValue().isCanceled());
    }

    @Test
    @Config(sdk = 28)
    public void stoppingServiceCancelsBlockedMediaStoreQuery() throws Exception {
        prepareImport();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenAnswer(call -> {
            CancellationSignal signal = call.getArgument(5);
            signal.setOnCancelListener(cancelled::countDown);
            started.countDown();
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            signal.throwIfCanceled();
            throw new AssertionError("query was not cancelled");
        });

        FutureTask<Boolean> work = new FutureTask<>(() -> service.handleMessage(
                Message.obtain(service.mHandler, VideoStoreImportService.MESSAGE_IMPORT_FULL)));
        service.mHandler.post(work);
        try {
            assertTrue("MediaStore query not started", started.await(5, TimeUnit.SECONDS));
            service.onStop(null);
            work.get(5, TimeUnit.SECONDS);
            assertTrue(ImportState.VIDEO.isDirty());
            verify(resolver, never()).applyBatch(any(), any());
        } finally {
            importer.interruptImport();
            ImportState.VIDEO.setDirty(false);
        }
    }

    @Test
    @Config(sdk = 28)
    public void lateServiceCallbacksLeaveDestroyedRetrieverClosed() {
        MediaRetrieverServiceClient client = new MediaRetrieverServiceClient(service);
        ServiceConnection connection = ReflectionHelpers.getField(client, "mConnection");
        ThreadGate gate = ReflectionHelpers.getField(client, "mThreadGate");
        assertEquals(ThreadGate.CLOSED, gate.getState());
        client.unbindAndDestroy();
        connection.onServiceConnected(null, mock(IBinder.class));
        connection.onServiceDisconnected(null);
        assertEquals(ThreadGate.BROKEN, gate.getState());
        assertNull(ReflectionHelpers.getField(client, "mDelegate"));
    }

    @Test
    @Config(sdk = 33)
    public void playbackClosesMetadataPageAndResumesAfterLastSavedId() throws Exception {
        PlaybackScanGate gate = new PlaybackScanGate();
        MatrixCursor first = scanCursor();
        first.addRow(new Object[]{11L, "/first.mp4", 1, 1000});
        first.addRow(new Object[]{42L, "/next.mp4", 1, 1000});
        MatrixCursor next = scanCursor();
        next.addRow(new Object[]{42L, "/next.mp4", 1, 1000});
        List<String> queries = stubPages(first, next);
        when(retriever.getMetadata(eq("/first.mp4"), any(), any())).thenAnswer(call -> {
            gate.playbackStarted();
            return null;
        });
        CountDownLatch saved = new CountDownLatch(1);
        when(resolver.applyBatch(eq(VideoStore.AUTHORITY), any())).thenAnswer(call -> {
            saved.countDown();
            return new ContentProviderResult[]{new ContentProviderResult(1)};
        });
        FutureTask<Void> scan = new FutureTask<>(() -> {
            importer.doScan(resolver, service, mock(Blacklist.class));
            return null;
        });
        service.mHandler.post(scan);
        try {
            assertTrue(saved.await(5, TimeUnit.SECONDS));
            assertTrue(first.isClosed());
            verify(retriever, never()).getMetadata(eq("/next.mp4"), any(), any());
            gate.playbackStopped();
            advanceSeconds(2);
            gate.playbackStarted();
            advanceSeconds(5);
            assertTrue(PlaybackScanGate.isPaused());
            assertFalse(scan.isDone());
            gate.playbackStopped();
            advanceSeconds(3);
            scan.get(5, TimeUnit.SECONDS);
            assertEquals(Arrays.asList("-1", "11"), queries);
            verify(retriever).getMetadata(eq("/next.mp4"), any(), any());
            verify(resolver, times(2)).applyBatch(eq(VideoStore.AUTHORITY), any());
        } finally {
            importer.interruptImport();
            gate.playbackStopped();
            advanceSeconds(3);
        }
    }

    @Test
    @Config(sdk = 33)
    public void playbackBetweenCountAndCopyKeepsTheSameFullImport() throws Exception {
        prepareImport();
        PlaybackScanGate gate = new PlaybackScanGate();
        CountDownLatch counted = new CountDownLatch(1);
        Cursor count = mock(Cursor.class);
        when(count.getCount()).thenReturn(1);
        doAnswer(call -> {
            gate.playbackStarted();
            counted.countDown();
            return null;
        }).when(count).close();
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(), any(),
                any(), eq("_id"), any(CancellationSignal.class))).thenReturn(count);
        when(resolver.query(eq(MediaStore.Files.getContentUri("external")), any(),
                any(Bundle.class), any(CancellationSignal.class))).thenReturn(mediaRows(1), mediaRows(1));
        FutureTask<Void> task = new FutureTask<>(() -> {
            importer.doFullImport();
            return null;
        });
        service.mHandler.post(task);
        try {
            assertTrue(counted.await(5, TimeUnit.SECONDS));
            verify(resolver, never()).query(eq(MediaStore.Files.getContentUri("external")), any(),
                    any(Bundle.class), any(CancellationSignal.class));
            gate.playbackStopped();
            advanceSeconds(3);
            task.get(5, TimeUnit.SECONDS);
            verifyCountAttempts(1);
            verify(resolver).bulkInsert(eq(VideoStoreInternal.FILES_IMPORT), any());
            verify(resolver, times(2)).query(eq(MediaStore.Files.getContentUri("external")), any(),
                    any(Bundle.class), any(CancellationSignal.class));
        } finally {
            importer.interruptImport();
            gate.playbackStopped();
            advanceSeconds(3);
        }
    }

    @Test
    @Config(sdk = 33)
    public void cleanupWakesPausedImportWithoutStartingMediaStoreQuery() throws Exception {
        PlaybackScanGate gate = new PlaybackScanGate();
        gate.playbackStarted();
        CountDownLatch entered = new CountDownLatch(1);
        FutureTask<Void> task = new FutureTask<>(() -> {
            entered.countDown();
            importer.doFullImport();
            return null;
        });
        prepareImport();
        service.mHandler.post(task);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            service.onStop(null);
            task.get(5, TimeUnit.SECONDS);
            verifyNoInteractions(resolver);
            assertTrue(PlaybackScanGate.isPaused());
        } finally {
            gate.playbackStopped();
            advanceSeconds(3);
        }
    }

    @Test
    public void unboundRetrieverStopsFullWindowAndKeepsEarlierUpdates() throws Exception {
        MatrixCursor page = scanCursor();
        page.addRow(new Object[]{1L, "/image.png", 0, 0});
        page.addRow(new Object[]{2L, "/movie.mp4", 1, 0});
        fillWindow(page);
        List<String> queries = stubPages(page);
        when(retriever.getMetadata(any(), any(), any())).thenThrow(
                new MediaRetrieverServiceClient.ServiceManagementException("Unbound from Service."));

        importer.doScan(resolver, service, mock(Blacklist.class));

        assertEquals(Collections.singletonList("-1"), queries);
        assertTrue(page.isClosed());
        verify(retriever).getMetadata(eq("/movie.mp4"), any(), any());
        verify(resolver).applyBatch(eq(VideoStore.AUTHORITY),
                argThat(operations -> operations.size() == 1));
    }

    @Test
    public void cancelledImporterStaysStoppedAfterReplacementStarts() throws Exception {
        importer.interruptImport();
        VideoStoreImportImpl replacement = new VideoStoreImportImpl(service);
        try {
            List<String> queries = stubPages(scanCursor());
            replacement.doScan(resolver, service, mock(Blacklist.class));
            importer.doFullImport();
            importer.doScan(resolver, service, mock(Blacklist.class));
            assertEquals(Collections.singletonList("-1"), queries);
            verifyNoInteractions(retriever);
            verify(resolver, never()).applyBatch(any(), any());
        } finally {
            replacement.destroy();
        }
    }

    @Test
    public void fullWindowAdvancesPastLastProcessedIdEvenWhenProviderIgnoresLimit() throws Exception {
        MatrixCursor page = scanCursor();
        fillWindow(page);
        page.addRow(new Object[]{9000L, "/next.png", 0, 0});
        MatrixCursor next = scanCursor();
        next.addRow(new Object[]{9000L, "/next.png", 0, 0});
        List<String> queries = stubPages(page, next);

        importer.doScan(resolver, service, mock(Blacklist.class));

        assertEquals(Arrays.asList("-1", "5000"), queries);
        verify(resolver, times(2)).applyBatch(eq(VideoStore.AUTHORITY), any());
        assertTrue(page.isClosed());
        assertTrue(next.isClosed());
    }

    @Test
    public void failedOrEmptyUpdateStopsPaging() throws Exception {
        MatrixCursor first = scanCursor();
        MatrixCursor second = scanCursor();
        fillWindow(first);
        fillWindow(second);
        List<String> queries = stubPages(first, second);
        when(resolver.applyBatch(eq(VideoStore.AUTHORITY), any()))
                .thenThrow(new OperationApplicationException("failed batch"))
                .thenReturn(new ContentProviderResult[]{new ContentProviderResult(0)});

        importer.doScan(resolver, service, mock(Blacklist.class));
        assertEquals(Collections.singletonList("-1"), queries);
        importer.doScan(resolver, service, mock(Blacklist.class));
        assertEquals(Arrays.asList("-1", "-1"), queries);
        verify(resolver, times(2)).applyBatch(eq(VideoStore.AUTHORITY), any());
    }

    private void fillWindow(MatrixCursor page) {
        while (page.getCount() < 2500) {
            page.addRow(new Object[]{2L * (page.getCount() + 1), "/image.png", 0, 0});
        }
    }

    private List<String> stubPages(MatrixCursor... pages) {
        List<String> queries = new ArrayList<>();
        Answer<Cursor> answer = invocation -> {
            int index = queries.size();
            assertTrue("unexpected query after scan stopped", index < pages.length);
            String[] args;
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
                Bundle bundle = invocation.getArgument(2);
                args = bundle.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS);
            } else {
                args = invocation.getArgument(3);
            }
            queries.add(args[0]);
            return pages[index];
        };
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) {
            when(resolver.query(eq(VideoStoreInternal.FILES), any(), any(Bundle.class), isNull()))
                    .thenAnswer(answer);
        } else {
            when(resolver.query(eq(VideoStoreInternal.FILES), any(), any(), any(), any()))
                    .thenAnswer(answer);
        }
        return queries;
    }

    private MatrixCursor scanCursor() {
        return new MatrixCursor(new String[] {"_id", "_data", "ArchosMediaScraper_id", "duration"});
    }

    private boolean scan(Cursor cursor) {
        return importer.handleScanCursor(cursor, resolver, service, mock(Blacklist.class)).syncTrakt;
    }

    private void finishWork() {
        int kill = ReflectionHelpers.getStaticField(VideoStoreImportService.class, "MESSAGE_KILL");
        int keepAlive = ReflectionHelpers.getStaticField(VideoStoreImportService.class, "DONT_KILL_SELF");
        service.handleMessage(Message.obtain(service.mHandler, kill, keepAlive, 0));
    }

    private Notification notification() {
        return Shadows.shadowOf(notifications).getNotification(VideoStoreImportService.NOTIFICATION_ID);
    }
}

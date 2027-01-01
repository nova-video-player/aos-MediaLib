// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0
package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Looper;

import com.archos.environment.ArchosUtils;
import com.archos.filecorelibrary.MetaFile2;
import com.archos.filecorelibrary.RawLister;
import com.archos.mediacenter.filecoreextension.upnp2.MetaFileFactoryWithUpnp;
import com.archos.mediascraper.AutoScrapeService;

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

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class NetworkScanReconciliationTest {
    private static final Uri SOURCE = Uri.parse("smb://server/mmc/");
    private static final Uri DESTINATION = Uri.parse("smb://server/Harddisk/");
    private static final String PATH = SOURCE + "Movie.mkv";
    private ServiceController<NetworkScannerServiceVideo> controller;
    private ContentResolver resolver;

    @Before
    public void setUp() {
        ArchosUtils.setGlobalContext(RuntimeEnvironment.getApplication());
        Robolectric.setupContentProvider(VideoProvider.class, VideoStore.AUTHORITY);
        controller = Robolectric.buildService(NetworkScannerServiceVideo.class).create();
        resolver = controller.get().getContentResolver();
        controller.get().onStart(null);
    }

    @After
    public void tearDown() {
        AutoScrapeService.resetNetworkScanCount();
        resolver.delete(VideoStoreInternal.FILES_SCANNED, "_data LIKE ?", new String[]{"smb://server/%"});
        controller.destroy();
        ArchosUtils.setGlobalContext(null);
    }

    @Test
    public void selectedFileCanBeIndexedDuringPlaybackWithoutTouchingSiblings() throws Exception {
        Uri selected = Uri.parse("sftp://server/Movies/Film.mkv");
        String sibling = selected + ".backup.mkv";
        insertRow(75, sibling);
        PlaybackScanGate gate = new PlaybackScanGate();
        gate.playbackStarted();
        MetaFile2 movie = movieAt(selected).get(0);
        try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
            factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(selected)).thenReturn(movie);
            NetworkScannerServiceVideo.indexSingleVideo(resolver, selected);
            long id = SingleVideoIndexer.findVideo(resolver, selected.toString());
            assertTrue(id > 0);
            assertTrue(SingleVideoIndexer.findVideo(resolver, sibling) > 0);
            verify(movie, never()).getRawListerInstance();
            assertTrue(PlaybackScanGate.isPaused());

            // A paused folder may already have queued the same path for insertion.
            ContentValues queued = new ContentValues();
            queued.put("_data", selected.toString());
            queued.put("media_type", 3);
            resolver.bulkInsert(VideoStoreInternal.FILES_SCANNED, new ContentValues[]{queued});
            assertEquals(id, SingleVideoIndexer.findVideo(resolver, selected.toString()));
            try (Cursor c = resolver.query(VideoStoreInternal.FILES_SCANNED, new String[]{"_id"},
                    "_data=?", new String[]{selected.toString()}, null)) {
                assertEquals(1, c.getCount());
            }
        } finally {
            gate.playbackStopped();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            resolver.delete(VideoStoreInternal.FILES_SCANNED, "_data LIKE ?", new String[]{"sftp://server/%"});
        }
    }

    @Test
    public void singleVideoRequestNeverTraversesDirectory() throws Exception {
        MetaFile2 directory = mock(MetaFile2.class);
        when(directory.isDirectory()).thenReturn(true);
        try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
            factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(SOURCE)).thenReturn(directory);
            NetworkScannerServiceVideo.indexSingleVideo(resolver, SOURCE);
            verify(directory, never()).getRawListerInstance();
            assertEquals(0, count(VideoStoreInternal.FILES_SCANNED));
        }
    }

    @Test
    public void backgroundScanReconcilesBothSharesWithoutReinsertingExistingPaths() throws Exception {
        scan(SOURCE, movie(SOURCE));
        AutoScrapeService.startNetworkScanBatch(2);
        controller.get().onStop(null);
        scan(SOURCE, movie(SOURCE));
        assertEquals(1, count(VideoStoreInternal.FILES_SCANNED));

        scan(DESTINATION, movie(DESTINATION));
        scan(SOURCE, Collections.emptyList());
        assertEquals(1, count(VideoStoreInternal.FILES_SCANNED));
        try (Cursor rows = resolver.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_data"}, null, null, null)) {
            assertEquals(1, rows.getCount());
            assertTrue(rows.moveToFirst());
            assertEquals(DESTINATION + "Movie.mkv", rows.getString(0));
        }
    }

    @Test
    public void backgroundScanLinksSubtitleToItsMovie() throws Exception {
        AutoScrapeService.startNetworkScanBatch(1);
        controller.get().onStop(null);
        MetaFile2 sub = mock(MetaFile2.class);
        when(sub.isFile()).thenReturn(true);
        when(sub.getName()).thenReturn("Movie.pl.srt");
        when(sub.getExtension()).thenReturn("srt");
        when(sub.getUri()).thenReturn(Uri.withAppendedPath(SOURCE, "Movie.pl.srt"));
        scan(SOURCE, Arrays.asList(movie(SOURCE).get(0), sub));
        try (Cursor rows = resolver.query(VideoStore.Subtitle.CONTENT_URI, new String[]{"video_id", "lang"},
                null, null, null)) {
            assertEquals(1, rows.getCount());
            assertTrue(rows.moveToFirst());
            assertEquals("pl", rows.getString(1));
            try (Cursor movie = resolver.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                    new String[]{"_id"}, "_data=?", new String[]{PATH}, null)) {
                assertTrue(movie.moveToFirst());
                assertEquals(movie.getLong(0), rows.getLong(0));
            }
        }
    }

    @Test
    public void existingFileKeepsItsLibraryOwnerAndMetadataRegardlessOfIdOrder() throws Exception {
        insertDuplicates();
        verifyOwnerSurvives(PATH, PATH);
    }

    @Test
    public void encodedOwnerSurvivesDecodedScanDuplicate() throws Exception {
        verifyMixedPaths("One%20Movie.mkv", "One Movie.mkv", false);
    }

    @Test
    public void decodedOwnerSurvivesEncodedScanDuplicate() throws Exception {
        verifyMixedPaths("One Movie.mkv", "One%20Movie.mkv", false);
    }

    @Test
    public void encodedOwnerSurvivesSeparatelyIndexedEmptyCopy() throws Exception {
        verifyMixedPaths("One%20Movie.mkv", "One Movie.mkv", true);
    }

    @Test
    public void bothListedSpellingsKeepTheirOwnIdsAndBookmarksInEitherOrder() throws Exception {
        MetaFile2 escaped = movieAt(Uri.parse(SOURCE + "One%20Movie.mkv")).get(0);
        MetaFile2 spaced = movieAt(Uri.parse(SOURCE + "One Movie.mkv")).get(0);
        scan(SOURCE, Arrays.asList(spaced, escaped));
        long escapedId = videoIdWithBookmark(escaped, 0);
        long spacedId = videoIdWithBookmark(spaced, 0);
        ContentValues bookmark = new ContentValues();
        bookmark.put("Archos_bookmark", 3456);
        assertEquals(1, resolver.update(VideoStoreInternal.FILES, bookmark, "_data=?",
                new String[]{escaped.getUri().toString()}));

        for (List<MetaFile2> listing : Arrays.asList(
                Arrays.asList(spaced, escaped), Arrays.asList(escaped, spaced))) {
            scan(SOURCE, listing);
            assertEquals(2, count(VideoStoreInternal.FILES_SCANNED));
            assertEquals(2, count(VideoStore.Video.Media.EXTERNAL_CONTENT_URI));
            assertEquals(escapedId, videoIdWithBookmark(escaped, 3456));
            assertEquals(spacedId, videoIdWithBookmark(spaced, 0));
        }
    }

    @Test
    public void newlyListedSpellingDoesNotReuseAnotherListedFilesRow() throws Exception {
        MetaFile2 escaped = movieAt(Uri.parse(SOURCE + "One%20Movie.mkv")).get(0);
        MetaFile2 spaced = movieAt(Uri.parse(SOURCE + "One Movie.mkv")).get(0);
        scan(SOURCE, Collections.singletonList(escaped));
        long escapedId = videoIdWithBookmark(escaped, 0);
        scan(SOURCE, Arrays.asList(spaced, escaped));
        assertEquals(2, count(VideoStoreInternal.FILES_SCANNED));
        assertEquals(escapedId, videoIdWithBookmark(escaped, 0));
        assertNotEquals(escapedId, videoIdWithBookmark(spaced, 0));
    }

    @Test
    public void twoListedSpellingsCannotClaimTheSameAbsentRow() throws Exception {
        MetaFile2 escaped = movieAt(Uri.parse(SOURCE + "One%20Movie.mkv")).get(0);
        MetaFile2 spaced = movieAt(Uri.parse(SOURCE + "One Movie.mkv")).get(0);
        insertRow(100, SOURCE + "%4Fne%20Movie.mkv");
        insertRow(101, escaped.getUri().toString());
        insertRow(102, spaced.getUri().toString());
        scan(SOURCE, Arrays.asList(escaped, spaced));
        assertEquals(2, count(VideoStoreInternal.FILES_SCANNED));
        assertEquals(101 + VideoOpenHelper.SCANNED_ID_OFFSET, videoIdWithBookmark(escaped, 0));
        assertEquals(102 + VideoOpenHelper.SCANNED_ID_OFFSET, videoIdWithBookmark(spaced, 0));
    }

    private long videoIdWithBookmark(MetaFile2 file, long bookmark) {
        try (Cursor rows = resolver.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id", "Archos_bookmark"}, "_data=?", new String[]{file.getUri().toString()}, null)) {
            assertEquals(1, rows.getCount());
            assertTrue(rows.moveToFirst());
            assertEquals(bookmark, rows.getLong(1));
            return rows.getLong(0);
        }
    }

    @Test
    public void listedFileWithOnlyEmptyDuplicateRowsIsReindexedOnce() throws Exception {
        insertDuplicates();
        assertEquals(1, resolver.delete(VideoStoreInternal.FILES_SCANNED, "_id=102", null));
        assertEquals(0, count(VideoStore.Video.Media.EXTERNAL_CONTENT_URI));
        scan(SOURCE, movie(SOURCE));
        scan(SOURCE, movie(SOURCE));
        assertEquals(1, count(VideoStoreInternal.FILES_SCANNED));
        assertEquals(1, count(VideoStore.Video.Media.EXTERNAL_CONTENT_URI));
    }

    private void verifyMixedPaths(String stored, String listed, boolean linkedCopy) throws Exception {
        if (linkedCopy) {
            insertRow(102, SOURCE + stored);
            insertRow(101, SOURCE + listed);
        } else {
            // A duplicate insert leaves files._data null. Re-encode the owner only.
            insertRow(102, SOURCE + listed);
            insertRow(101, SOURCE + listed);
            ContentValues path = new ContentValues();
            path.put("_data", SOURCE + stored);
            assertEquals(1, resolver.update(VideoStoreInternal.FILES_SCANNED, path, "_id=102", null));
        }
        verifyOwnerSurvives(SOURCE + stored, SOURCE + listed);
    }

    private void verifyOwnerSurvives(String stored, String listed) throws Exception {
        long videoId = 102 + VideoOpenHelper.SCANNED_ID_OFFSET;
        ContentValues bookmark = new ContentValues();
        bookmark.put("Archos_bookmark", 3456);
        assertEquals(1, resolver.update(VideoStoreInternal.FILES, bookmark, "_data=?", new String[]{stored}));
        ContentValues movie = new ContentValues();
        movie.put("video_id", videoId);
        movie.put("name_movie", "Movie");
        movie.put("m_online_id", 42);
        assertNotNull(resolver.insert(VideoStoreInternal.getRawUri("movie"), movie));

        scan(SOURCE, movieAt(Uri.parse(listed)));
        assertEquals(1, count(VideoStoreInternal.FILES_SCANNED));
        try (Cursor rows = resolver.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id", "Archos_bookmark", "m_online_id"}, "_data=?", new String[]{listed}, null)) {
            assertTrue(rows.moveToFirst());
            assertEquals(videoId, rows.getLong(0));
            assertEquals(3456, rows.getLong(1));
            assertEquals(42, rows.getLong(2));
        }
    }

    @Test
    public void listingFailureProtectsAllDuplicatesThenOneSuccessfulScanClearsThem() throws Exception {
        insertDuplicates();
        scan(SOURCE, null);
        assertEquals(3, count(VideoStoreInternal.FILES_SCANNED));
        assertEquals(1, count(VideoStore.Video.Media.EXTERNAL_CONTENT_URI));
        scan(SOURCE, Collections.emptyList());
        assertEquals(0, count(VideoStoreInternal.FILES_SCANNED));
        assertEquals(0, count(VideoStore.Video.Media.EXTERNAL_CONTENT_URI));
    }

    private void insertDuplicates() {
        // The first insert owns files._data. Neither min nor max ID selects it.
        for (int id : new int[]{102, 101, 103}) {
            insertRow(id, PATH);
        }
    }

    private void insertRow(int id, String path) {
        ContentValues row = new ContentValues();
        row.put("_id", id);
        row.put("_data", path);
        row.put("media_type", 3);
        assertNotNull(resolver.insert(VideoStoreInternal.FILES_SCANNED, row));
    }

    private int count(Uri uri) {
        try (Cursor rows = resolver.query(uri, new String[]{"_id"}, null, null, null)) {
            return rows.getCount();
        }
    }

    private static List<MetaFile2> movie(Uri root) {
        return movieAt(Uri.withAppendedPath(root, "Movie.mkv"));
    }

    private static List<MetaFile2> movieAt(Uri uri) {
        MetaFile2 file = mock(MetaFile2.class);
        when(file.isFile()).thenReturn(true);
        when(file.getExtension()).thenReturn("mkv");
        when(file.getName()).thenReturn(uri.getLastPathSegment());
        when(file.getUri()).thenReturn(uri);
        return Collections.singletonList(file);
    }

    private void scan(Uri uri, List<MetaFile2> files) throws Exception {
        MetaFile2 dir = mock(MetaFile2.class);
        RawLister lister = mock(RawLister.class);
        when(dir.getUri()).thenReturn(uri);
        when(dir.getName()).thenReturn(uri.getLastPathSegment());
        when(dir.isDirectory()).thenReturn(true);
        when(dir.getRawListerInstance()).thenReturn(lister);
        when(lister.getFileList()).thenReturn(files);
        try (MockedStatic<MetaFileFactoryWithUpnp> factory = mockStatic(MetaFileFactoryWithUpnp.class)) {
            factory.when(() -> MetaFileFactoryWithUpnp.getMetaFileForUrl(uri)).thenReturn(dir);
            assertTrue(controller.get().performScan(uri).resolved);
        }
    }
}

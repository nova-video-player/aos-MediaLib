// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediaprovider.video;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;

import com.archos.filecorelibrary.FileUtils;
import com.archos.mediacenter.filecoreextension.UriUtils;
import com.archos.mediascraper.AutoScrapeService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongConsumer;

/** Index a selected video independently of the background library workers. */
public final class SingleVideoIndexer {
    private static final Logger log = LoggerFactory.getLogger(SingleVideoIndexer.class);
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final String BY_PATH = "_data=?";

    private SingleVideoIndexer() {}

    /** Reports the library ID (or -1) on the main thread. Manual searches supply their own metadata. */
    public static void request(Context context, Uri uri, boolean manual, LongConsumer done) {
        Context app = context.getApplicationContext();
        worker.execute(() -> index(app, uri, manual, done, true));
    }

    private static void index(Context app, Uri uri, boolean manual, LongConsumer done, boolean allowScan) {
        long id = -1;
        try {
            if (UriUtils.isIndexable(uri)) {
                ContentResolver cr = app.getContentResolver();
                String path = FileUtils.getMediaDbPath(uri);
                id = findVideo(cr, path);
                if (id < 0 && (manual || (!Blacklist.getInstance(app).isBlacklistedManual(uri)
                        && !VideoStoreImportImpl.isNoMediaPath(uri)))) {
                    if (NetworkScannerServiceVideo.willBeScanned(uri)) {
                        NetworkScannerServiceVideo.indexSingleVideo(cr, uri);
                    } else if (new File(path).isFile() && !VideoStoreImportImpl.indexSingleVideo(cr, path)
                            && allowScan) {
                        // Android may not have assigned an ID yet. Retry only this file.
                        MediaScannerConnection.scanFile(app, new String[]{path}, null, (file, scanned) ->
                                worker.execute(() -> index(app, uri, manual, done, false)));
                        return;
                    }
                    id = findVideo(cr, path);
                    if (id > 0 && !manual && AutoScrapeService.isEnable(app)) {
                        AutoScrapeService.startService(app);
                    }
                }
                if (id > 0 && manual) {
                    ContentValues visible = new ContentValues();
                    String hidden = VideoStore.Video.VideoColumns.ARCHOS_HIDDEN_BY_USER;
                    visible.put(hidden, 0);
                    cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, visible,
                            "_id=? AND " + hidden + "=1", new String[]{Long.toString(id)});
                }
            }
        } catch (Exception e) {
            log.warn("Could not index selected video", e);
        }
        if (done != null) {
            long result = id;
            new Handler(Looper.getMainLooper()).post(() -> done.accept(result));
        }
    }

    static long findVideo(ContentResolver cr, String path) {
        try (Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[]{"_id"}, BY_PATH, new String[]{path}, null)) {
            return c != null && c.moveToFirst() ? c.getLong(0) : -1;
        }
    }

    static void insertIfMissing(ContentResolver cr, Uri table, ContentValues row)
            throws RemoteException, OperationApplicationException {
        // A folder scan may have inserted the video while the server was responding.
        // Never replace a different local file when MediaStore has reused an ID.
        String path = row.getAsString("_data");
        String id = row.getAsString("_id");
        ArrayList<ContentProviderOperation> operations = new ArrayList<>();
        operations.add(ContentProviderOperation.newAssertQuery(table)
                .withSelection(id == null ? BY_PATH : "_data=? OR _id=?",
                        id == null ? new String[]{path} : new String[]{path, id})
                .withExpectedCount(0).build());
        operations.add(ContentProviderOperation.newInsert(table).withValues(row).build());
        try {
            cr.applyBatch(VideoStore.AUTHORITY, operations);
        } catch (OperationApplicationException conflict) {
            try (Cursor c = cr.query(table, new String[]{"_id"}, BY_PATH, new String[]{path}, null)) {
                if (c == null || !c.moveToFirst() || (id != null && !id.equals(c.getString(0)))) throw conflict;
            }
        }
    }
}

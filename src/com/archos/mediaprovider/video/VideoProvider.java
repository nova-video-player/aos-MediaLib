// Copyright 2017 Archos SA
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

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.SharedPreferences;
import android.content.UriMatcher;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteQueryBuilder;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Binder;
import android.os.SystemClock;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;

import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleOwner;
import androidx.preference.PreferenceManager;
import android.provider.BaseColumns;
import android.text.TextUtils;

import com.archos.environment.ArchosUtils;
import com.archos.filecorelibrary.FileEditor;
import com.archos.filecorelibrary.FileUtils;
import com.archos.mediacenter.filecoreextension.upnp2.FileEditorFactoryWithUpnp;
import com.archos.mediacenter.filecoreextension.upnp2.UpnpServiceManager;
import com.archos.medialib.IMediaMetadataRetriever;
import com.archos.medialib.MediaFactory;
import com.archos.mediaprovider.ArchosMediaCommon;
import com.archos.mediaprovider.DbHolder;
import com.archos.mediaprovider.IMediaThumbnailService;
import com.archos.mediaprovider.MediaThumbnailService;
import com.archos.environment.NetworkState;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.VideoStore.MediaColumns;
import com.archos.mediaprovider.video.VideoStore.Video;
import com.archos.mediaprovider.video.VideoStore.Files.FileColumns;
import com.archos.mediaprovider.video.VideoStore.Video.VideoColumns;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

import io.sentry.SentryLevel;

public class VideoProvider extends ContentProvider implements DefaultLifecycleObserver {
    private static final Logger log = LoggerFactory.getLogger(VideoProvider.class);

    //private final static boolean SKIP_THUMBNAILS = false;

    private static volatile boolean isForeground = true;

    private DbHolder mDbHolder;
    private Handler mThumbHandler;
    private VobHandler mVobHandler;
    private ScraperProvider mScraperProvider;

    private OnSharedPreferenceChangeListener mPreferencechChangeListener;

    private NetworkState networkState = null;
    private PropertyChangeListener propertyChangeListener = null;
    private boolean mNetworkStateListenerAdded = false;

    private static final int IMAGE_THUMB = 2;
    // yes max retry of 5 is not enough I saw it fail and succeed at 7...
    private static final int THUMB_TRY_MAX = 10    ;
    private ContentResolver mCr;

    // Throttle notifyChange(ALL_CONTENT_URI) only for writes originating on the import handler
    // thread (MESSAGE_IMPORT_FULL). The heavy import writes in VideoStoreImportImpl and BulkInserter
    // are synchronous on that thread, so the ThreadLocal marker applies to the noisy bulkInsert,
    // applyBatch, and direct update/delete paths. Writes from other threads (player, bookmarks,
    // watched state, VobHandler's own HandlerThread) are never throttled.
    // VideoStoreImportService fires one final unconditional notification after doImport().
    private static final ThreadLocal<Boolean> sIsImportThread = new ThreadLocal<>();
    private static final AtomicLong sLastContentNotifyMs = new AtomicLong(0);
    private static final long IMPORT_NOTIFY_THROTTLE_MS = 10000;

    /**
     * Called by VideoStoreImportService on the import handler thread around the full doImport()
     * body. Setting true marks the current thread and seeds the throttle window so the very first
     * import write is also deferred. Setting false clears the mark and resets the timestamp.
     */
    public static void setImportInProgress(boolean inProgress) {
        if (inProgress) {
            sIsImportThread.set(Boolean.TRUE);
            sLastContentNotifyMs.set(SystemClock.elapsedRealtime());
        } else {
            sIsImportThread.remove();
            sLastContentNotifyMs.set(0);
        }
    }

    private void notifyAllContentUri() {
        if (Boolean.TRUE.equals(sIsImportThread.get())) {
            long now = SystemClock.elapsedRealtime();
            long last = sLastContentNotifyMs.get();
            if (now - last < IMPORT_NOTIFY_THROTTLE_MS) {
                return;
            }
            // Only one thread wins the CAS; others see the updated timestamp and skip.
            if (!sLastContentNotifyMs.compareAndSet(last, now)) {
                return;
            }
        }
        mCr.notifyChange(VideoStore.ALL_CONTENT_URI, null);
    }

    private static final int LIGHT_INDEX_STORAGE_MIN_ID = ArchosMediaCommon.LIGHT_INDEX_MIN_STORAGE_ID;

    private static final String LIGHT_INDEX_STORAGE_QUERY = "SELECT " + BaseColumns._ID +
            " FROM files WHERE " + BaseColumns._ID + "=?";// AND storage_id<" + LIGHT_INDEX_STORAGE_MIN_ID;

    /** place for (video) image thumbs */
    private String mImageThumbFolder;

    private static final String IMAGE_THUMB_FOLDER_NAME = "image_thumbs";
    public static final String PREFERENCE_CREATE_REMOTE_THUMBS = "pref_create_remote_thumbs";

    public VideoProvider() { }

    @Override
    public boolean onCreate() {
        if (log.isDebugEnabled()) log.debug("onCreate");
        final Context context = getContext();

        ProcessLifecycleOwner.get().getLifecycle().addObserver(this);

        mImageThumbFolder = context.getDir(IMAGE_THUMB_FOLDER_NAME, Context.MODE_PRIVATE).getPath();

        mVobHandler = new VobHandler(context);
        mDbHolder = VideoDb.getHolder(context);

        mCr = context.getContentResolver();
        // implementation that handles scraper requests
        mScraperProvider = new ScraperProvider(context, mDbHolder);
        mPreferencechChangeListener =  new OnSharedPreferenceChangeListener() {
            
            @Override
            public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
                if ("vpn_mobile".equals(key)) {
                    RemoteStateService.start(context);
                }
            }
        };
        PreferenceManager.getDefaultSharedPreferences(context).registerOnSharedPreferenceChangeListener(mPreferencechChangeListener);

        // handles NetworkState changes
        try {
            networkState = NetworkState.instance(context);
        } catch (Exception e) {
            log.error("Exception caught during NetworkState initialization", e);
            return false;
        }
        if (propertyChangeListener == null)
            propertyChangeListener = new PropertyChangeListener() {
                @Override
                public void propertyChange(PropertyChangeEvent evt) {
                    if (evt.getOldValue() != evt.getNewValue()) {
                        if (log.isTraceEnabled()) log.trace("NetworkState for {} changed:{} -> {}", evt.getPropertyName(), evt.getOldValue(), evt.getNewValue());
                        RemoteStateService.start(context);
                    }
                }
            };

        HandlerThread ht = new HandlerThread("thumbs thread", Process.THREAD_PRIORITY_BACKGROUND);
        ht.start();
        mThumbHandler = new Handler(ht.getLooper()) {
            private static final int HDD_MEDIAPROVIDER_TIMEOUT = 25;
            private static final int HDD_MEDIAPROVIDER_DELAY = (HDD_MEDIAPROVIDER_TIMEOUT + 2) * 1000;

            @Override
            public void handleMessage(Message msg) {
                if (msg.what == IMAGE_THUMB) {
                    synchronized (mMediaThumbQueue) {
                        mCurrentThumbRequest = mMediaThumbQueue.poll();
                    }
                    if (mCurrentThumbRequest == null) {
                        log.warn("Have message but no request?");
                    } else {
                        try {
                            // In the past "uri needs to be encoded to check if file exists : fixes thumbnail creation with non ascii names".
                            // However this breaks thumbs generation on smb:// when dealing with file names with spaces that are turned into %20 making the file not found.
                            // Limit uri encoding to upnp.
                            //FileEditor editor;
                            //if (mCurrentThumbRequest.mPath.startsWith("upnp"))
                            //    editor = FileEditorFactoryWithUpnp.getFileEditorForUrl(FileUtils.encodeUri(Uri.parse(mCurrentThumbRequest.mPath)), null);
                            //else
                            //    editor = FileEditorFactoryWithUpnp.getFileEditorForUrl(Uri.parse(mCurrentThumbRequest.mPath), null);
                            //log.debug("{} does file exists ? {}", mCurrentThumbRequest.mPath, String.valueOf(editor.exists()));

                            //if (editor.exists()) {
                                if (log.isDebugEnabled()) log.debug("mCurrentThumbRequest");
                                mCurrentThumbRequest.execute();
                            //} else {
                            //    // original file hasn't been stored yet
                            //    synchronized (mMediaThumbQueue) {
                            //        log.warn("original file hasn't been stored yet: {}", mCurrentThumbRequest.mPath);
                            //    }
                            //}
                        } catch (IOException ex) {
                            log.error("handleMessage: caught IOException",ex);
                        } catch (UnsupportedOperationException ex) {
                            // This could happen if we unplug the sd card during insert/update/delete
                            // See getDatabaseForUri.
                            log.error("handleMessage: caught UnsupportedOperationException", ex);
                        } catch (OutOfMemoryError err) {
                            /*
                             * Note: Catching Errors is in most cases considered
                             * bad practice. However, in this case it is
                             * motivated by the fact that corrupt or very large
                             * images may cause a huge allocation to be
                             * requested and denied. The bitmap handling API in
                             * Android offers no other way to guard against
                             * these problems than by catching OutOfMemoryError.
                             */
                            log.error("handleMessage: caught OutOfMemoryError", err);
                        } finally {
                            synchronized (mCurrentThumbRequest) {
                                mCurrentThumbRequest.mState = MediaThumbRequest.State.DONE;
                                mCurrentThumbRequest.notifyAll();
                            }
                        }
                    }
                }
            }
        };
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projectionIn, String selection, String[] selectionArgs,
            String sort) {
        return query(uri, projectionIn, selection, selectionArgs, sort, null);
    }

    @Override
    public Cursor query(Uri uri, String[] projectionIn, String selection, String[] selectionArgs,
            String sort, CancellationSignal cancellationSignal) {
        if (log.isDebugEnabled()) log.debug("QUERY {}, selection={}, selectionArgs={}, sort={}", uri, selection, Arrays.toString(selectionArgs), sort);
        int table = URI_MATCHER.match(uri);

        // let ScraperProvider handle that
        if (ScraperProvider.handles(table))
            return mScraperProvider.query(uri, projectionIn, selection, selectionArgs, sort, cancellationSignal);

        SQLiteDatabase db = mDbHolder.get();

        // forward raw query requests to .rawQuery using selection as sql string
        if (table == RAWQUERY) {
            Cursor c = db.rawQuery(selection, selectionArgs, cancellationSignal);
            if (c != null) {
                // notify for any change in the db
                c.setNotificationUri(mCr, VideoStore.ALL_CONTENT_URI);
            }
            return c;
        }

        boolean distinct = uri.getQueryParameter("distinct") != null;
        String limit = uri.getQueryParameter("limit");
        String groupby = uri.getQueryParameter("group");
        String having = uri.getQueryParameter("having");

        // query our custom files tables directly
        if (table == RAW) {
            String tableName = FileUtils.getName(uri);
            return db.query(distinct, tableName, projectionIn, selection, selectionArgs, groupby, having, sort, limit, cancellationSignal);
        }

        List<String> prependArgs = new ArrayList<String>();

        SQLiteQueryBuilder qb = new SQLiteQueryBuilder();
        qb.setDistinct(distinct);
        boolean hasThumbnailId = false;

        switch (table) {
            case FILES_ID:
                qb.appendWhere("_id=?");
                prependArgs.add(FileUtils.getName(uri));
                //$FALL-THROUGH$
            case FILES:
                qb.setTables(VideoOpenHelper.FILES_TABLE_NAME);
                break;
            case VIDEO_MEDIA_ID:
                qb.appendWhere("_id=?");
                prependArgs.add(FileUtils.getName(uri));
                //$FALL-THROUGH$
            case VIDEO_MEDIA:
                qb.setTables(VideoOpenHelper.VIDEO_VIEW_NAME);
                break;
            case VIDEO_LIST: {
                qb.setTables(ListTables.VIDEO_LIST_TABLE);
                qb.appendWhere(VideoStore.VideoList.Columns.LIST_ID+"=?");
                prependArgs.add(FileUtils.getName(uri));
                break;
            }
            case LIST:{
                qb.setTables(ListTables.LIST_TABLE);
                break;
            }
            case VIDEO_THUMBNAILS_ID:
                hasThumbnailId = true;
                //$FALL-THROUGH$
            case VIDEO_THUMBNAILS:
                if (!queryThumbnail(qb, uri, VideoOpenHelper.VIDEOTHUMBNAIL_TABLE_NAME, "video_id", hasThumbnailId)) {
                    return null;
                }
                break;
            case ARCHOS_SMB_SERVER_ID:
                qb.appendWhere("_id=?");
                prependArgs.add(uri.getPathSegments().get(2));
                //$FALL-THROUGH$
            case ARCHOS_SMB_SERVER:
                qb.setTables(VideoOpenHelper.SMB_SERVER_TABLE_NAME);
                break;
            case SUBS_MEDIA_ID:
                qb.appendWhere("_id=?");
                prependArgs.add(FileUtils.getName(uri));
                //$FALL-THROUGH$
            case SUBS_MEDIA:
                qb.setTables(VideoOpenHelper.SUBTITLES_TABLE_NAME);
                break;
            case SUBS_MEDIA_VIDEO_ID:
                qb.appendWhere("video_id=?");
                prependArgs.add(FileUtils.getName(uri));
                qb.setTables(VideoOpenHelper.SUBTITLES_TABLE_NAME);
                break;
            default:
                throw new IllegalStateException("Unknown Uri : " + uri);
        }

        // TOFIX: seen on sentry, projectionIn can be null, let's initialize it to empty array
        if (projectionIn == null) {
            projectionIn = new String[] {};
        }

        Cursor c = qb.query(db, projectionIn, selection,
                combine(prependArgs, selectionArgs), groupby, having, sort, limit, cancellationSignal);

        if (c != null) {
            c.setNotificationUri(mCr, uri);
        }
        return c;
    }

    private static String[] combine(List<String> prepend, String[] userArgs) {
        int presize = prepend.size();
        if (presize == 0) {
            return userArgs;
        }

        int usersize = (userArgs != null) ? userArgs.length : 0;
        String [] combined = new String[presize + usersize];
        for (int i = 0; i < presize; i++) {
            combined[i] = prepend.get(i);
        }
        for (int i = 0; i < usersize; i++) {
            combined[presize + i] = userArgs[i];
        }
        return combined;
    }

    private static final String[] MIME_TYPE_PROJECTION = new String[] {
        BaseColumns._ID, // 0
        MediaColumns.MIME_TYPE, // 1
    };
    @Override
    public String getType(Uri url) {
        if (log.isDebugEnabled()) log.debug("getType{}", url);

        // determine match
        int match = URI_MATCHER.match(url);

        // let ScraperProvider handle what it can
        if (ScraperProvider.handles(match))
            return mScraperProvider.getType(url);

        // return what we can
        switch (match) {
            case VIDEO_MEDIA_ID:
            case FILES_ID:
                Cursor c = null;
                try {
                    c = query(url, MIME_TYPE_PROJECTION, null, null, null);
                    if (c != null && c.getCount() == 1) {
                        c.moveToFirst();
                        String mimeType = c.getString(1);
                        return mimeType;
                    }
                } finally {
                    if (c != null) {
                        c.close();
                    }
                }
                break;

            case VIDEO_MEDIA:
                return Video.Media.CONTENT_TYPE;
        }
        throw new IllegalStateException("Unknown URL : " + url);
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        if (log.isDebugEnabled()) log.debug("INSRT {} PID:{} TID:{}, values={}", uri, Process.myPid(), Process.myTid(), values);
        int match = URI_MATCHER.match(uri);

        // let ScraperProvider handle that
        if (ScraperProvider.handles(match))
            return mScraperProvider.insert(uri, values);

        SQLiteDatabase db = mDbHolder.get();

        // insert into our custom files tables.
        if (match == RAW) {
            String table = FileUtils.getName(uri);
            long rowId = db.insert(table, null, values);
            if (rowId > 0) {
                Uri result = ContentUris.withAppendedId(uri, rowId);
                if (!db.inTransaction()) {
                    notifyAllContentUri();
                }
                return result;
            }
            return null;
        }
        long rowId = -1;
        Uri newUri = null;
        switch (match) {
            case VIDEO_THUMBNAILS: {
                ContentValues newValues = ensureFile(values, ".jpg", mImageThumbFolder);
                rowId = db.insert(VideoOpenHelper.VIDEOTHUMBNAIL_TABLE_NAME, "_id", newValues);
                if (rowId > 0) {
                    newUri = ContentUris.withAppendedId(VideoStore.Video.Thumbnails.
                            getContentUri(uri.getPathSegments().get(0)), rowId);
                }
                break;
            }
            case ARCHOS_SMB_SERVER: {
                rowId = db.insert(VideoOpenHelper.SMB_SERVER_TABLE_NAME, BaseColumns._ID, values);
                if (rowId > 0) {
                    newUri = VideoStore.SmbServer.getContentUri(rowId);
                }
                break;
            }
            case SUBS_MEDIA: {
                rowId = db.insert(VideoOpenHelper.SUBTITLES_TABLE_NAME, BaseColumns._ID, values);
                if (rowId > 0) {
                    newUri = VideoStore.Subtitle.getContentUri(rowId);
                }
                break;
            }
            case VIDEO_LIST: {
                int listId = Integer.valueOf(FileUtils.getName(uri));
                values.put(VideoStore.VideoList.Columns.LIST_ID,listId);
                // an entry imported from Trakt is already synced: it must not overwrite a pending local change
                Integer syncStatus = values.getAsInteger(VideoStore.List.Columns.SYNC_STATUS);
                boolean isImport = syncStatus != null && syncStatus == VideoStore.List.SyncStatus.STATUS_OK;
                db.insertWithOnConflict(ListTables.VIDEO_LIST_TABLE, null, values,
                        isImport ? SQLiteDatabase.CONFLICT_IGNORE : SQLiteDatabase.CONFLICT_REPLACE);
                newUri = uri;
                notifyAllContentUri();
                break;
            }
            case LIST:{
                rowId = db.insert(ListTables.LIST_TABLE, null, values);
                if (rowId > 0) {
                    newUri = VideoStore.List.getListUri(rowId);
                }
                notifyAllContentUri();
                break;
            }
            default:
                throw new IllegalStateException("Unknown Uri : " + uri);
        }
        if (newUri != null && !db.inTransaction()) {
            mCr.notifyChange(newUri, null);
        }
        return newUri;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {

        ParcelFileDescriptor pfd = null;
        int match = URI_MATCHER.match(uri);

        // let scraper handle it's part
        if (ScraperProvider.handles(match))
            return mScraperProvider.openFile(uri, mode);

        try {
            pfd = openFileHelper(uri, mode);
        } catch (FileNotFoundException ex) {
            if (mode.contains("w")) {
                // if the file couldn't be created, we shouldn't extract album art
                throw ex;
            }

            if (pfd == null) {
                throw ex;
            }
        }
        return pfd;
    }

    private static ContentValues ensureFile(ContentValues initialValues,
            String preferredExtension, String directoryName) {
        ContentValues values;
        String file = initialValues.getAsString(VideoStore.MediaColumns.DATA);
        if (TextUtils.isEmpty(file)) {
            file = generateFileName(preferredExtension, directoryName);
            values = new ContentValues(initialValues);
            values.put(VideoStore.MediaColumns.DATA, file);
        } else {
            values = initialValues;
        }

        if (!ensureFileExists(file)) {
            throw new IllegalStateException("Unable to create new file: " + file);
        }
        return values;
    }

    private static boolean ensureFileExists(String path) {
        File file = new File(path);
        if (file.exists()) {
            return true;
        }
        // we will not attempt to create the first directory in the path
        // (for example, do not create /sdcard if the SD card is not mounted)
        int secondSlash = path.indexOf('/', 1);
        if (secondSlash < 1) return false;
        String directoryPath = path.substring(0, secondSlash);
        File directory = new File(directoryPath);
        if (!directory.exists())
            return false;
        // it's possible that we cannot create the directory
        if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
            log.error("ensureFileExists: could not create {}", file.getParent());
            return false;
        }
        try {
            boolean ret = file.createNewFile();
            // file needs  to be world readable, enforce that here.
            if (ret)
                file.setReadable(true, false);
            return ret;
        } catch(IOException ioe) {
            log.error("ensureFileExists: File creation failed (IOException)", ioe);
        }
        return false;
    }

    private static String generateFileName(String preferredExtension, String directoryName) {
        // create a random file
        String name = String.valueOf(System.currentTimeMillis());
        return directoryName + "/" + name + preferredExtension;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        if (log.isDebugEnabled()) log.debug("DELTE {}, selection={}, selectionArgs={}", uri, selection, Arrays.toString(selectionArgs));
        int match = URI_MATCHER.match(uri);

        // let ScraperProvider handle that
        if (ScraperProvider.handles(match))
            return mScraperProvider.delete(uri, selection, selectionArgs);

        SQLiteDatabase db = mDbHolder.get();

        switch (match) {
            case UriMatcher.NO_MATCH:
            case FILES:
            case FILES_ID:
            case VIDEO_MEDIA:
            case VIDEO_MEDIA_ID:
                // those must be deleted in Android's db and the result imported
                throw new IllegalStateException("delete not supported, has to be done via Android's MediaStore");
            case RAW:
                String tableName = FileUtils.getName(uri);
                int result = db.delete(tableName, selection, selectionArgs);
                if (result > 0 && !db.inTransaction()) {
                    notifyAllContentUri();
                }
                return result;
            case VIDEO_LIST:
                selection+= " AND "+ VideoStore.VideoList.Columns.LIST_ID+" = ?";
                List<String> whereArgs = new ArrayList<String>(Arrays.asList(selectionArgs));
                whereArgs.add(FileUtils.getName(uri));
                result = db.delete(ListTables.VIDEO_LIST_TABLE, selection, whereArgs.toArray(new String[0]));
                notifyAllContentUri();
                return result;
            case LIST:
                result = db.delete(ListTables.LIST_TABLE, selection, selectionArgs);
                notifyAllContentUri();
                return result;
        }

        // the rest uses the usual way as in Android
        int count;

        GetTableAndWhereOutParameter tableAndWhere = sGetTableAndWhereParam.get();
        getTableAndWhere(uri, match, selection, tableAndWhere);

        count = db.delete(tableAndWhere.table, tableAndWhere.where, selectionArgs);
        if (count > 0 && !db.inTransaction())
            notifyAllContentUri();
        return count;
    }

    @Override
    public int update(Uri uri, ContentValues initialValues, String userWhere,
            String[] whereArgs) {
        if (log.isDebugEnabled()) log.debug("UPDTE {}, userWhere={}, whereArgs={}, initialValues={}", uri, userWhere, Arrays.toString(whereArgs), initialValues);
        int count;
        // log.trace("update for uri={}, initValues={}", uri, initialValues);
        int match = URI_MATCHER.match(uri);

        // let ScraperProvider handle that
        if (ScraperProvider.handles(match))
            return mScraperProvider.update(uri, initialValues, userWhere, whereArgs);

        SQLiteDatabase db = mDbHolder.get();

        switch (match) {
            case RAW: {
                String tableName = FileUtils.getName(uri);
                if (VideoOpenHelper.FILES_TABLE_NAME.equals(tableName)) {
                    sanitizeImportedFileUpdate(initialValues);
                }
                int result = db.update(tableName, initialValues, userWhere, whereArgs);
                if (result > 0 && !db.inTransaction()) {
                    notifyAllContentUri();
                }
                return result;
            }
            case VIDEO_LIST: {
                userWhere+= " AND "+ VideoStore.VideoList.Columns.LIST_ID+" = ?";
                List<String> whereArgs2 = new ArrayList<String>(Arrays.asList(whereArgs));
                whereArgs2.add(FileUtils.getName(uri));
                int result = db.update(ListTables.VIDEO_LIST_TABLE, initialValues, userWhere, whereArgs2.toArray(new String[0]));
                notifyAllContentUri();
                return result;
            }
            case LIST: {
                int result = db.update(ListTables.LIST_TABLE, initialValues, userWhere, whereArgs);
                notifyAllContentUri();
                return result;
            }
            case VIDEO_MEDIA:
            case VIDEO_MEDIA_ID:
            case VIDEO_THUMBNAILS:
            case VIDEO_THUMBNAILS_ID:
            case ARCHOS_SMB_SERVER:
            case ARCHOS_SMB_SERVER_ID:
                break; // continue below
            default:
                throw new IllegalStateException("can't update Uri" + uri);
        }

        GetTableAndWhereOutParameter tableAndWhere = sGetTableAndWhereParam.get();
        getTableAndWhere(uri, match, userWhere, tableAndWhere);
        String table = tableAndWhere.table;
        String where = tableAndWhere.where;

            switch (match) {
                case VIDEO_MEDIA:
                case VIDEO_MEDIA_ID:
                {
                    ContentValues values = new ContentValues(initialValues);
                    // Don't allow imported stuff to be updated.
                    valuesRemove(values, BaseColumns._ID);
                    valuesRemove(values, MediaColumns.DATA);
                    valuesRemove(values, MediaColumns.DISPLAY_NAME);
                    valuesRemove(values, MediaColumns.SIZE);
                    valuesRemove(values, MediaColumns.DATE_ADDED);
                    valuesRemove(values, MediaColumns.DATE_MODIFIED);
                    valuesRemove(values, VideoColumns.BUCKET_ID);
                    valuesRemove(values, VideoColumns.BUCKET_DISPLAY_NAME);
                    valuesRemove(values, VideoStore.Files.FileColumns.FORMAT);
                    valuesRemove(values, VideoStore.Files.FileColumns.PARENT);
                    valuesRemove(values, VideoStore.Files.FileColumns.STORAGE_ID);
                    if (values.size() < 1) {
                        log.error("no more Values, aborting update.");
                        return 0;
                    }
                    count = db.update(table, values, where, whereArgs);
                }
                break;
                default:
                    count = db.update(table, initialValues, where, whereArgs);
                    break;
            }
        // in a transaction, the code that began the transaction should be taking
        // care of notifications once it ends the transaction successfully
        if (count > 0 && !db.inTransaction()) {
            mCr.notifyChange(uri, null);
        }
        return count;
    }

    static class PipeByteWriter implements PipeDataWriter<byte[]> {
        @Override
        public void writeDataToPipe(ParcelFileDescriptor output, Uri uri, String mimeType, Bundle opts, byte[] args) {
            FileOutputStream fout = new FileOutputStream(output.getFileDescriptor());
            try {
                fout.write(args);
            } catch (IOException e) {
                log.error("PipeByteWriter: caught IOException", e);
            } finally {
                try {
                    fout.close();
                } catch (IOException e) {
                    // ignored
                }
            }
        }
    }

    private static void valuesRemove(ContentValues cv, String what) {
        if (cv.containsKey(what)) {
            log.error("Removing: {} since that is not supported.", what);
            cv.remove(what);
        }
    }

    static void sanitizeImportedFileUpdate(ContentValues values) {
        sanitizeImportedFileUpdate(values, Binder.getCallingUid() == Process.myUid());
    }

    static void sanitizeImportedFileUpdate(ContentValues values, boolean callerIsSelf) {
        boolean reconcileImportedId = callerIsSelf && values.containsKey(
                VideoStoreInternal.KEY_IMPORT_RECONCILE_ID);
        boolean reconcileImportedPath = reconcileImportedId || callerIsSelf && values.containsKey(
                VideoStoreInternal.KEY_IMPORT_RECONCILE_PATH);
        values.remove(VideoStoreInternal.KEY_IMPORT_RECONCILE_ID);
        values.remove(VideoStoreInternal.KEY_IMPORT_RECONCILE_PATH);
        values.remove(VideoStoreInternal.KEY_SCANNER);
        if (!reconcileImportedId) {
            values.remove(BaseColumns._ID);
        }
        if (!reconcileImportedPath) {
            values.remove(MediaColumns.DATA);
        }
    }

    private static final class GetTableAndWhereOutParameter {
        public GetTableAndWhereOutParameter() { /* empty */ }
        public String table;
        public String where;
    }

    static final ThreadLocal<GetTableAndWhereOutParameter> sGetTableAndWhereParam
            = new ThreadLocal<VideoProvider.GetTableAndWhereOutParameter>() {
        @Override
        protected GetTableAndWhereOutParameter initialValue() {
            return new GetTableAndWhereOutParameter();
        }
    };

    private static void getTableAndWhere(Uri uri, int match, String userWhere,
            GetTableAndWhereOutParameter out) {
        String where = null;
        switch (match) {
            case VIDEO_MEDIA:
                out.table = VideoOpenHelper.FILES_TABLE_NAME;
                where = FileColumns.MEDIA_TYPE + "=" + FileColumns.MEDIA_TYPE_VIDEO;
                break;

            case VIDEO_MEDIA_ID:
                out.table = VideoOpenHelper.FILES_TABLE_NAME;
                where = "_id=" + FileUtils.getName(uri);
                break;

            case VIDEO_THUMBNAILS_ID:
                where = "_id=" + FileUtils.getName(uri);
                //$FALL-THROUGH$
            case VIDEO_THUMBNAILS:
                out.table = VideoOpenHelper.VIDEOTHUMBNAIL_TABLE_NAME;
                break;

            case ARCHOS_SMB_SERVER_ID:
                where = "_id=" + FileUtils.getName(uri);
                //$FALL-THROUGH$
            case ARCHOS_SMB_SERVER:
                out.table = VideoOpenHelper.SMB_SERVER_TABLE_NAME;
                break;


            case FILES_ID:
            //case MTP_OBJECTS_ID:
                where = "_id=" + uri.getPathSegments().get(2);
                //$FALL-THROUGH$
            case FILES:
            //case MTP_OBJECTS:
                out.table = VideoOpenHelper.FILES_TABLE_NAME;
                break;

            default:
                throw new UnsupportedOperationException(
                        "Unknown or unsupported URL: " + uri.toString());
        }

        // Add in the user requested WHERE clause, if needed
        if (!TextUtils.isEmpty(userWhere)) {
            if (!TextUtils.isEmpty(where)) {
                out.where = where + " AND (" + userWhere + ")";
            } else {
                out.where = userWhere;
            }
        } else {
            out.where = where;
        }
    }

    // The lock of mMediaThumbQueue protects both mMediaThumbQueue and mCurrentThumbRequest.
    protected volatile MediaThumbRequest mCurrentThumbRequest = null;
    protected final PriorityQueue<MediaThumbRequest> mMediaThumbQueue =
            new PriorityQueue<MediaThumbRequest>(MediaThumbRequest.PRIORITY_NORMAL,
                    MediaThumbRequest.getComparator());

    private boolean queryThumbnail(SQLiteQueryBuilder qb, Uri uri, String table,
            String column, boolean hasThumbnailId) {
        qb.setTables(table);
        if (hasThumbnailId) {
            // For uri dispatched to this method, the 4th path segment is always
            // the thumbnail id.
            qb.appendWhere("_id = " + uri.getPathSegments().get(3));
            // client already knows which thumbnail it wants, bypass it.
            return true;
        }
        String origId = uri.getQueryParameter("orig_id");
        // We can't query ready_flag unless we know original id
        if (origId == null) {
            // this could be thumbnail query for other purpose, bypass it.
            return true;
        }

        boolean needBlocking = "1".equals(uri.getQueryParameter("blocking"));
        boolean cancelRequest = "1".equals(uri.getQueryParameter("cancel"));
        Uri origUri = uri.buildUpon().encodedPath(
                uri.getPath().replaceFirst("thumbnails", "media"))
                .appendPath(origId).clearQuery().build();

        if (needBlocking && !waitForThumbnailReady(origUri)) {
            log.warn("original media doesn't exist or it's canceled.");
            return false;
        } else if (cancelRequest) {
            String groupId = uri.getQueryParameter("group_id");
            boolean isVideo = "video".equals(uri.getPathSegments().get(1));
            int pid = Binder.getCallingPid();
            long id = -1;
            long gid = -1;

            try {
                id = Long.parseLong(origId);
                gid = Long.parseLong(groupId);
            } catch (NumberFormatException ex) {
                // invalid cancel request
                return false;
            }

            synchronized (mMediaThumbQueue) {
                if (mCurrentThumbRequest != null &&
                        matchThumbRequest(mCurrentThumbRequest, pid, id, gid, isVideo)) {
                    synchronized (mCurrentThumbRequest) {
                        mCurrentThumbRequest.mState = MediaThumbRequest.State.CANCEL;
                        mCurrentThumbRequest.notifyAll();
                    }
                }
                for (MediaThumbRequest mtq : mMediaThumbQueue) {
                    if (matchThumbRequest(mtq, pid, id, gid, isVideo)) {
                        synchronized (mtq) {
                            mtq.mState = MediaThumbRequest.State.CANCEL;
                            mtq.notifyAll();
                        }

                        mMediaThumbQueue.remove(mtq);
                    }
                }
            }
        }

        if (origId != null) {
            qb.appendWhere(column + " = " + origId);
        }
        return true;
    }
    /**
     * This method blocks until thumbnail is ready.
     *
     * @param thumbUri
     * @return
     */
    private boolean waitForThumbnailReady(Uri origUri) {
        if (log.isDebugEnabled()) log.debug("waitForThumbnailReady");

        String origId = FileUtils.getName(origUri);
        Cursor c = query(origUri, new String[] { BaseColumns._ID, MediaColumns.DATA,
                VideoColumns.MINI_THUMB_MAGIC, VideoColumns.ARCHOS_THUMB_TRY}, null, null, null);
        if (log.isDebugEnabled()) log.debug("is cursor null ? {}", String.valueOf(c==null));
        if (c == null) return false;

        boolean result = false;

        if (c.moveToFirst()) {

            long id = c.getLong(0);
            String path = c.getString(1);
            if (log.isDebugEnabled()) log.debug("trying to create thumb for {}", path);

            long magic = c.getLong(2);
            int nbTry = c.getInt(3);
            if (magic != 0 && !hasThumbnailEntry(id)) {
                if (log.isDebugEnabled()) log.debug("mini_thumb_magic set but thumbnail entry missing for {}, resetting to regenerate", path);
                ContentValues resetValues = new ContentValues();
                resetValues.put(VideoColumns.MINI_THUMB_MAGIC, 0);
                resetValues.put(VideoColumns.ARCHOS_THUMB_TRY, 0);
                mDbHolder.get().update(VideoOpenHelper.FILES_TABLE_NAME, resetValues, "_id=?", new String[]{origId});
                magic = 0;
                nbTry = 0;
            }
            if (magic == 0 &&  nbTry >= THUMB_TRY_MAX|| !FileUtils.isLocal(Uri.parse(path))&&!PreferenceManager.getDefaultSharedPreferences(getContext()).getBoolean(PREFERENCE_CREATE_REMOTE_THUMBS, false)) {
                // thumbnail creation failed more than one time: abort.
                if (log.isDebugEnabled()) log.debug("thumbnail creation failed more than {} times: abort. ", THUMB_TRY_MAX);

                c.close();
                return false;
            }

            MediaThumbRequest req = null;
            if (magic == 0) {
                req = requestMediaThumbnail(path, id, origUri,
                        MediaThumbRequest.PRIORITY_HIGH);
            } else {
                if (log.isDebugEnabled()) log.debug("Don't need to generate, we have a magic number {}", String.valueOf(magic));
                c.close();
                return true;
            }

            if (req == null) {
                c.close();
                return false;
            }
            synchronized (req) {
                try {
                    while (req.mState == MediaThumbRequest.State.WAIT) {
                        req.wait();
                    }
                } catch (InterruptedException e) {
                    log.error("waitForThumbnailReady: caught InterruptedException", e);
                }
                if (req.mState == MediaThumbRequest.State.DONE) {
                    result = true;
                    if (magic == 0) {
                        /*
                         *  previous magic = 0, thumbnail was never created,
                         *  retrieve the new magic after requestMediaThumbnail
                         *  call to check if thumbnail is valid after that call.
                         */
                        c.close();

                        c = query(origUri, new String[] { VideoColumns.MINI_THUMB_MAGIC,
                                VideoColumns.ARCHOS_THUMB_TRY}, null, null, null);
                        if (c == null) return result;
                        if (c.moveToFirst()) {
                            nbTry = c.getInt(1) + 1;
                            if (log.isDebugEnabled()) log.debug("MediaThumbRequest set try to {}", String.valueOf(nbTry));

                            if (magic == 0) {
                                ContentValues values = new ContentValues();
                                values.put(VideoColumns.ARCHOS_THUMB_TRY, nbTry);
                                update(origUri, values, null, null);
                            }
                        }
                    }
                }
            }
        }
        c.close();

        return result;
    }

    private static boolean matchThumbRequest(MediaThumbRequest req, int pid, long id, long gid,
            boolean isVideo) {
        boolean cancelAllOrigId = (id == -1);
        boolean cancelAllGroupId = (gid == -1);
        return (req.mCallingPid == pid) &&
                (cancelAllGroupId || req.mGroupId == gid) &&
                (cancelAllOrigId || req.mOrigId == id) &&
                (req.mIsVideo == isVideo);
    }

    private boolean hasThumbnailEntry(long videoId) {
        Cursor cursor = null;
        try {
            cursor = mDbHolder.get().query(
                    VideoOpenHelper.VIDEOTHUMBNAIL_TABLE_NAME,
                    new String[] {BaseColumns._ID},
                    "video_id=? AND _data IS NOT NULL AND trim(_data) != ''",
                    new String[] {String.valueOf(videoId)},
                    null,
                    null,
                    null,
                    "1");
            return cursor != null && cursor.moveToFirst();
        } catch (Exception e) {
            log.error("hasThumbnailEntry: failed for videoId {}", videoId, e);
            return false;
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private MediaThumbRequest requestMediaThumbnail(String path, long id, Uri uri, int priority) {
        synchronized (mMediaThumbQueue) {
            MediaThumbRequest req = null;
            try {
                // Avoid duplicate enqueue when the UI binds the same item repeatedly.
                if (hasPendingThumbRequest(path, id)) {
                    if (log.isDebugEnabled()) log.debug("requestMediaThumbnail: already pending for {} ({})", path, id);
                    return null;
                }
                req = new MediaThumbRequest(
                        getContext(), path,id, uri, priority);
                mMediaThumbQueue.add(req);
                // Trigger the handler.
                Message msg = mThumbHandler.obtainMessage(IMAGE_THUMB);
                msg.sendToTarget();
            } catch (Throwable t) {
                log.error("requestMediaThumbnail: caught throwable", t);
            }
            return req;
        }
    }

    private boolean hasPendingThumbRequest(String path, long id) {
        if (mCurrentThumbRequest != null && sameThumbRequest(mCurrentThumbRequest, path, id)) {
            return true;
        }
        for (MediaThumbRequest pending : mMediaThumbQueue) {
            if (sameThumbRequest(pending, path, id)) {
                return true;
            }
        }
        return false;
    }

    private boolean sameThumbRequest(MediaThumbRequest request, String path, long id) {
        return request != null && request.mOrigId == id && TextUtils.equals(request.mPath, path);
    }

    private static final UriMatcher URI_MATCHER =
            new UriMatcher(UriMatcher.NO_MATCH);

    private static final int VIDEO_MEDIA = 200;
    private static final int VIDEO_MEDIA_ID = 201;
    private static final int VIDEO_THUMBNAILS = 202;
    private static final int VIDEO_THUMBNAILS_ID = 203;

    private static final int FILES = 700;
    private static final int FILES_ID = 701;

    private static final int ARCHOS_SMB_SERVER = 803;
    private static final int ARCHOS_SMB_SERVER_ID = 804;

    private static final int RAW = 900;
    private static final int RAWQUERY = 901;

    private static final int SUBS_MEDIA = 1000;
    private static final int SUBS_MEDIA_ID = 1001;
    private static final int SUBS_MEDIA_VIDEO_ID = 1002;

    private static final int LIST = 1100;
    private static final int VIDEO_LIST = 1101;

    static {
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "raw/*", RAW);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "rawquery", RAWQUERY);

        URI_MATCHER.addURI(VideoStore.AUTHORITY, "list", LIST);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "list/#", VIDEO_LIST);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/video/media", VIDEO_MEDIA);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/video/media/#", VIDEO_MEDIA_ID);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/video/thumbnails", VIDEO_THUMBNAILS);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/video/thumbnails/#", VIDEO_THUMBNAILS_ID);

        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/file", FILES);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/file/#", FILES_ID);

        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/smb_server/#", ARCHOS_SMB_SERVER_ID);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/smb_server", ARCHOS_SMB_SERVER);

        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/subtitles/media", SUBS_MEDIA);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/subtitles/media/#", SUBS_MEDIA_ID);
        URI_MATCHER.addURI(VideoStore.AUTHORITY, "*/subtitles/media/video/#", SUBS_MEDIA_VIDEO_ID);

        // registering ScraperProvider's uris here
        ScraperProvider.hookUriMatcher(URI_MATCHER);
    }

    @Override
    public int bulkInsert(Uri uri, ContentValues[] values) {
        if (log.isDebugEnabled()) log.debug("bulkInsert {}", uri);
        int match = URI_MATCHER.match(uri);

        // let ScraperProvider handle that
        if (ScraperProvider.handles(match))
            return mScraperProvider.bulkInsert(uri, values);

        if (match != -1) {
            int result = 0;
            SQLiteDatabase db = mDbHolder.get();
            // Start the database transaction first, then enter VOB handling, so that
            // a failure to begin the transaction cannot leave the VOB handler stuck
            // in transaction mode with no balancing onEndTransaction().
            db.beginTransactionNonExclusive();
            boolean commitRequested = false;
            // A selected video can be indexed after a folder's prescan, even
            // while that traversal is paused. Check inside the writer transaction.
            try (SQLiteStatement seen = VideoStoreInternal.FILES_SCANNED.equals(uri)
                    ? db.compileStatement("SELECT EXISTS(SELECT 1 FROM files_scanned WHERE _data=?)")
                    : null) {
                mVobHandler.onBeginTransaction();
                int numValues = values.length;
                int yield = 100;
                for (int i = 0; i < numValues; i++) {
                    if (seen != null && values[i].getAsString(MediaColumns.DATA) != null) {
                        seen.bindString(1, values[i].getAsString(MediaColumns.DATA));
                        if (seen.simpleQueryForLong() != 0) continue;
                    }
                    insert(uri, values[i]);
                    if (yield-- < 0) {
                        yield = 100;
                        db.yieldIfContendedSafely();
                    }
                }
                result = numValues;
                db.setTransactionSuccessful();
                commitRequested = true;
            } finally {
                try {
                    // On the failure path SQLite may have already auto-rolled-back the
                    // native transaction (disk full, IO error, interrupt); endTransaction
                    // then throws "cannot rollback - no transaction is active" and would
                    // mask the real cause, so suppress that secondary failure. On the
                    // success path endTransaction issues the COMMIT, so let commit
                    // failures propagate rather than report a success that never committed.
                    db.endTransaction();
                } catch (SQLiteException e) {
                    if (commitRequested) throw e;
                    log.warn("bulkInsert: endTransaction failed (transaction already aborted)", e);
                } finally {
                    mVobHandler.onEndTransaction();
                }
            }
            if (result > 0)
                notifyAllContentUri();
            return result;
        }
        return 0;
    }

    @Override
    public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        if (log.isDebugEnabled()) log.debug("applyBatch");
        ContentProviderResult[] result = null;
        SQLiteDatabase db = mDbHolder.get();
        // Start the database transaction first, then enter VOB handling, so that
        // a failure to begin the transaction cannot leave the VOB handler stuck
        // in transaction mode with no balancing onEndTransaction().
        db.beginTransactionNonExclusive();
        boolean commitRequested = false;
        try {
            mVobHandler.onBeginTransaction();
            final int numOperations = operations.size();
            final ContentProviderResult[] results = new ContentProviderResult[numOperations];
            int yield = 100;
            for (int i = 0; i < numOperations; i++) {
                results[i] = operations.get(i).apply(this, results, i);
                if (yield-- < 0) {
                    yield = 100;
                    db.yieldIfContendedSafely();
                }
            }
            result = results;
            db.setTransactionSuccessful();
            commitRequested = true;
        } finally {
            try {
                // On the failure path SQLite may have already auto-rolled-back the
                // native transaction (disk full, IO error, interrupt); endTransaction
                // then throws "cannot rollback - no transaction is active" and would
                // mask the real cause, so suppress that secondary failure. On the
                // success path endTransaction issues the COMMIT, so let commit
                // failures propagate rather than report a success that never committed.
                db.endTransaction();
            } catch (SQLiteException e) {
                if (commitRequested) throw e;
                log.warn("applyBatch: endTransaction failed (transaction already aborted)", e);
            } finally {
                mVobHandler.onEndTransaction();
            }
        }
        if (result != null) {
            notifyAllContentUri();
            mCr.notifyChange(ScraperStore.ALL_CONTENT_URI, null);
        }
        return result;
    }

    /**
     * Instances of this class are created and put in a queue to be executed sequentially to see if
     * it needs to (re)generate the thumbnails.
     */
    public static class MediaThumbRequest {
        private static final String TAG = ArchosMediaCommon.TAG_PREFIX + "MediaThumbRequest";
        private static final boolean DBG = false;
        static final int PRIORITY_LOW = 20;
        static final int PRIORITY_NORMAL = 10;
        static final int PRIORITY_HIGH = 5;
        static final int PRIORITY_CRITICAL = 0;
        static enum State {WAIT, DONE, CANCEL}
        private static final String[] THUMB_PROJECTION = new String[] {
            BaseColumns._ID // 0
        };

        ContentResolver mCr;
        Context mContext;
        String mPath;
        long mRequestTime = System.currentTimeMillis();
        int mCallingPid = Binder.getCallingPid();
        long mGroupId;
        int mPriority;
        Uri mUri;
        Uri mThumbUri;
        String mOrigColumnName;
        boolean mIsVideo;
        long mOrigId;
        State mState = State.WAIT;
        long mMagic;

        private static final Random sRandom = new Random();

        static Comparator<MediaThumbRequest> getComparator() {
            return new Comparator<MediaThumbRequest>() {
                public int compare(MediaThumbRequest r1, MediaThumbRequest r2) {
                    if (r1.mPriority != r2.mPriority) {
                        return r1.mPriority < r2.mPriority ? -1 : 1;
                    }
                    return Long.compare(r1.mRequestTime, r2.mRequestTime);
                }
            };
        }

        MediaThumbRequest(Context ctx, String path, long id, Uri uri, int priority) {
            mContext = ctx;
            mCr = ctx.getContentResolver();
            mPath = path;
            mPriority = priority;
            mUri = uri;
            mIsVideo = "video".equals(uri.getPathSegments().get(1));
            mOrigId = id;
            mThumbUri = VideoStore.Video.Thumbnails.EXTERNAL_CONTENT_URI;
            mOrigColumnName = VideoStore.Video.Thumbnails.VIDEO_ID;
            // Only requests from Thumbnail API has this group_id parameter. In other cases,
            // mGroupId will always be zero and can't be canceled due to pid mismatch.
            String groupIdParam = uri.getQueryParameter("group_id");
            if (groupIdParam != null) {
                mGroupId = Long.parseLong(groupIdParam);
            }
        }

        Uri updateDatabase(Bitmap thumbnail) {
            //Cursor c = mCr.query(mThumbUri, THUMB_PROJECTION,
            //        mOrigColumnName+ " = " + mOrigId, null, null);
            //if (c == null) return null;
            //try {
            //    if (c.moveToFirst()) {
            //        return ContentUris.withAppendedId(mThumbUri, c.getLong(0));
            //    }
            //} finally {
            //    if (c != null) c.close();
           // }

            ContentValues values = new ContentValues(5);
            values.put(Video.Thumbnails.KIND, Integer.valueOf(Video.Thumbnails.MINI_KIND));
            values.put(mOrigColumnName, mOrigId);
            values.put(Video.Thumbnails.WIDTH, thumbnail.getWidth());
            values.put(Video.Thumbnails.HEIGHT, thumbnail.getHeight());

            try {
                if (log.isDebugEnabled()) log.debug("insert Thumbnail {} val:{}", mThumbUri, values);
                return mCr.insert(mThumbUri, values);
            } catch (Exception ex) {
                log.error("MediaThumbRequest: caught Exception", ex);
                return null;
            }
        }

        /**
         * Check if the corresponding thumbnail and mini-thumb have been created
         * for the given uri. This method creates both of them if they do not
         * exist yet or have been changed since last check. After thumbnails are
         * created, MINI_KIND thumbnail is stored in JPEG file and MICRO_KIND
         * thumbnail is stored in a random access file (MiniThumbFile).
         *
         * @throws IOException
         */
        void execute() throws IOException {
            if (log.isDebugEnabled()) log.debug("ThumbRequest, creating.");
            // If we can't retrieve the thumbnail, first check if there is one
            // embedded in the EXIF data. If not, or it's not big enough,
            // decompress the full size image.
            Bitmap bitmap = null;

            if (mPath != null) {
                if (mIsVideo) {
                    // ARCHOS: this uses libavos
                    if (log.isDebugEnabled()) log.debug("is video");

                    bitmap = createVideoThumbnail(mContext, mPath,
                            Video.Thumbnails.MINI_KIND);
                    if (log.isDebugEnabled()) log.debug("test 2 for bitmap  {}", String.valueOf(bitmap==null));

                }
                if (bitmap == null) {
                    log.warn("Can't create mini thumbnail for {}", mPath);
                    return;
                }

                Uri uri = updateDatabase(bitmap);
                if (uri != null) {
                    OutputStream thumbOut = mCr.openOutputStream(uri);
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, thumbOut);
                    thumbOut.close();
                    if (log.isDebugEnabled()) log.debug("ThumbRequest written bitmap");

                    ContentValues values = new ContentValues();
                    long magic = sRandom.nextLong();
                    values.put(VideoColumns.MINI_THUMB_MAGIC, magic);
                    mCr.update(mUri, values, null, null);
                }
            }
        }

        /**
         * Create a video thumbnail for a video. May return null if the video is
         * corrupt or the format is not supported.
         *
         * @param filePath the path of video file
         * @param kind could be MINI_KIND or MICRO_KIND
         */
        public static Bitmap createVideoThumbnail(Context ctx, String filePath, int kind) {
            if (LoaderUtils.getScrapeInProgress()) {
                return null;
            } else {
                Bitmap res = createVideoThumbnail_(ctx, filePath, kind);
                if (log.isDebugEnabled()) log.debug("createVideoThumbnail: {}", res);
                return res;
            }
        }
        private static class Result{
            Bitmap bm;
            public Result(){ }
            public void setBitmap(Bitmap bm){
                this.bm= bm;
            }
        }
        public static Bitmap createVideoThumbnail_(final Context ctx, final String filePath, int kind) {
            Bitmap bitmap = null;
            final Result result = new Result();
            //final IMediaThumbnailService service = MediaThumbnailService.bind_sync(ctx);
            /* if ( service!= null) {
                try {
                    Thread t = new Thread(){
                        public void run(){
                            try {
                                if (log.isDebugEnabled()) log.debug("get Thumb for {}", filePath);
                                result.setBitmap(service.getThumbnail(filePath, -1));
            
                           } catch (RemoteException e) {
                                if (log.isDebugEnabled()) log.debug("get Thumb for {} failed (RemoteException)", filePath);

                                log.error("can't get thumbnail, service crashed?", e);
                            }
                        }
                    };
                    t.start();
                    t.join();
                    bitmap = result.bm;
                    if (log.isDebugEnabled()) log.debug("MediaThumbnailService gave us: {}", bitmap);
                } catch (InterruptedException e) {
                    e.printStackTrace();
                }
                MediaThumbnailService.release(ctx);
            } else { */
                //log.debug("no Thumbnail service, crash?");
            
            //Use LibAvos Thumbnail Retriever.
            try {
                Thread t = new Thread(){
                    public void run() {
                        IMediaMetadataRetriever retriever = MediaFactory.createMetadataRetriever(ctx);
                        try {
                            retriever.setDataSource(filePath);
                            if (log.isDebugEnabled()) log.debug("getFrameAtTime -1 ");

                            result.setBitmap(retriever.getFrameAtTime(-1));

                        } catch (IllegalArgumentException ex) {
                            // Assume this is a corrupt video file
                            if (log.isDebugEnabled()) log.debug("IllegalArgumentException {}", ex.toString());

                        } catch (RuntimeException ex) {
                            // Assume this is a corrupt video file.
                            if (log.isDebugEnabled()) log.debug("RuntimeException {}", ex.toString());

                        } finally {
                            try {
                                retriever.release();
                            } catch (RuntimeException | IOException ex) {
                                // Ignore failures while cleaning up.
                            }
                        }
                    }
                };
                t.start();
                t.join();
            } catch (InterruptedException e) {
                e.printStackTrace();
            }
            //}

            bitmap = result.bm;

            if (bitmap == null) {
                if (log.isDebugEnabled()) log.debug("bitmap is null ");
                return null;
            }

            if (log.isDebugEnabled()) log.debug("bitmap is not null ");
            if (kind == Video.Thumbnails.MINI_KIND) {
                if (log.isDebugEnabled()) log.debug("MINI_KIND ? ");
                // Scale down the bitmap if it's too large.
                int width = bitmap.getWidth();
                int height = bitmap.getHeight();
                int max = Math.max(width, height);
                if (max > 512) {
                    float scale = 512f / max;
                    int w = Math.round(scale * width);
                    int h = Math.round(scale * height);
                    bitmap = Bitmap.createScaledBitmap(bitmap, w, h, true);
                    if (log.isDebugEnabled()) log.debug("createScaledBitmap");
                }
            }
            return bitmap;
        }
    }

    protected void handleForeGround(boolean foreground) {
        if (log.isDebugEnabled()) log.debug("handleForeGround: foreground={}", foreground);
        final Context context = getContext();
        if (context == null || ! ProcessLifecycleOwner.get().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            if (log.isDebugEnabled()) log.debug("handleForeGround: context is null or not foreground, return");
            return;
        }
        if (foreground) {
            if (log.isDebugEnabled()) log.debug("handleForeGround: app is foreground VideoStoreImportService.startService");
            ArchosUtils.addBreadcrumb(SentryLevel.INFO, "handleForeGround", "app is foreground VideoStoreImportService.startService");
            VideoStoreImportService.startService(getContext());
            UpnpServiceManager.restartUpnpServiceIfWasStartedBefore();
            // force check
            RemoteStateService.start(context);
            addNetworkListener();
        } else {
            if (log.isTraceEnabled()) log.trace("handleForeGround: app now in BackGround");
            UpnpServiceManager.stopServiceIfLaunched();
            removeNetworkListener();
            try {
                RemoteStateService.stop(context);
            } catch (Exception e) {
                log.error("handleForeGround: DeadSystemException caught while stopping RemoteStateService", e);
            }
        }
    }

    private void addNetworkListener() {
        if (networkState == null) networkState = NetworkState.instance(getContext());
        if (!mNetworkStateListenerAdded && propertyChangeListener != null) {
            if (log.isTraceEnabled()) log.trace("addNetworkListener: networkState.addPropertyChangeListener");
            networkState.addPropertyChangeListener(propertyChangeListener);
            mNetworkStateListenerAdded = true;
        }
    }

    private void removeNetworkListener() {
        if (networkState == null) networkState = NetworkState.instance(getContext());
        if (mNetworkStateListenerAdded && propertyChangeListener != null) {
            if (log.isTraceEnabled()) log.trace("removeListener: networkState.removePropertyChangeListener");
            networkState.removePropertyChangeListener(propertyChangeListener);
            mNetworkStateListenerAdded = false;
        }
    }

    @Override
    public void onStop(LifecycleOwner owner) {
        // App in background
        if (log.isDebugEnabled()) log.debug("onStop: LifecycleOwner app in background, stopSelf");
        isForeground = false;
        handleForeGround(isForeground);
    }

    @Override
    public void onStart(LifecycleOwner owner) {
        if (log.isDebugEnabled()) log.debug("onStart: LifecycleOwner app in foreground");
        isForeground = true;
        handleForeGround(isForeground);
    }
}

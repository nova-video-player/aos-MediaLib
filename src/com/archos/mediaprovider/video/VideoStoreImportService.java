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

import static com.archos.filecorelibrary.FileUtils.canReadExternalStorage;

import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.OperationCanceledException;
import android.os.Process;
import android.provider.BaseColumns;
import android.provider.MediaStore;

import androidx.annotation.NonNull;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleOwner;

import com.archos.environment.ArchosUtils;
import com.archos.medialib.R;
import com.archos.mediaprovider.ArchosMediaIntent;
import com.archos.mediaprovider.DeleteFileCallback;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediaprovider.ImportState;
import com.archos.mediaprovider.MediaRetrieverService;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.VolumeState;
import com.archos.mediaprovider.ImportState.State;
import com.archos.mediaprovider.VolumeState.Volume;
import com.archos.mediascraper.Scraper;

import java.util.Collections;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.sentry.SentryLevel;

public class VideoStoreImportService extends Service implements Handler.Callback, DefaultLifecycleObserver {
    private static final Logger log = LoggerFactory.getLogger(VideoStoreImportService.class);

    // handler message ids (package-visible for unit tests)
    private static final int MESSAGE_KILL = 1;
    static final int MESSAGE_IMPORT_FULL = 2;
    static final int MESSAGE_IMPORT_INCR = 3;
    private static final int MESSAGE_UPDATE_METADATA = 4;
    private static final int MESSAGE_REMOVE_FILE = 5;
    private static final int MESSAGE_HIDE_VOLUME = 6;
    private static final int MESSAGE_VOLUME_MOUNTED = 7;

    private static final long[] RETRY_DELAYS_MS = {5_000, 15_000, 60_000};
    private static final Object RETRY_TOKEN = new Object();

    // handler.arg1 contains startId or this
    private static final int DONT_KILL_SELF = -1;

    // true until shutdown. Static because this is true for every instance
    private static volatile boolean sActive = false;

    protected Handler mHandler;
    private HandlerThread mHandlerThread;
    private volatile boolean mCleanupCalled = false;
    // Includes the delay before dispatch. A stopped service loses its Handler queue.
    private boolean mFullImportPending; // guarded by this
    private boolean mIncrementalWritesStarted; // guarded by this
    private int mRetryCount; // guarded by this
    private VideoStoreImportImpl mImporter;
    private static VobHandler sImportVobHandler;
    private ContentObserver mContentObserver;
    private boolean mNeedToInitScraper = false;

    protected VolumeState mVolumeState;
    protected VolumeState.Observer mVolumeStateObserver;

    private static Context mContext;

    static final int NOTIFICATION_ID = 6;
    private NotificationManager nm;
    private NotificationCompat.Builder nb;
    private Notification n;
    private static final String notifChannelId = "VideoStoreImportService_id";
    private static final String notifChannelName = "VideoStoreImportService";
    private static final String notifChannelDescr = "VideoStoreImportService";

    private static final int WINDOW_SIZE = 2000;

    private final static boolean CRASH_ON_ERROR = false;

    private static volatile boolean isForeground = true;

    public VideoStoreImportService() {
        if (log.isDebugEnabled()) log.debug("VideoStoreImportService CTOR");
    }

    @SuppressWarnings("deprecation") // ACTION_MEDIA_SCANNER_SCAN_FILE reused as internal IPC action string
    public static boolean startIfHandles(Context context, Intent broadcast) {
        String action = broadcast.getAction();
        if (log.isDebugEnabled()) log.debug("startIfHandles: action {}, data {}, extra {}", action, broadcast.getData(), broadcast.getAction());
        if (! ProcessLifecycleOwner.get().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            if (log.isDebugEnabled()) log.debug("startIfHandles: not in foreground, do nothing");
            return false;
        }
        mContext = context;
        if (Intent.ACTION_MEDIA_SCANNER_FINISHED.equals(action)
                || ArchosMediaIntent.ACTION_VIDEO_SCANNER_STORAGE_PERMISSION_GRANTED.equals(action)
                || Intent.ACTION_MEDIA_SCANNER_STARTED.equals(action)
                || Intent.ACTION_MEDIA_SCANNER_SCAN_FILE.equals(action)
                || ArchosMediaIntent.ACTION_VIDEO_SCANNER_METADATA_UPDATE.equals(action)
                || ArchosMediaIntent.isVideoRemoveIntent(action)
                || Intent.ACTION_SHUTDOWN.equals(action)
                || ArchosMediaIntent.ACTION_VIDEO_SCANNER_IMPORT_INCR.equals(action)) {
            if (log.isDebugEnabled()) log.debug("startIfHandles is true: sending intent to VideoStoreImportService");
            Intent serviceIntent = new Intent(context, VideoStoreImportService.class);
            serviceIntent.setAction(action);
            serviceIntent.setData(broadcast.getData());
            if (log.isDebugEnabled()) log.debug("startIfHandles: apps is foreground startService and pass intent to self");
            ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.startIfHandles", "apps is foreground mContext.startService and pass intent to self");
            context.startService(serviceIntent);
            return true;
        }
        if (log.isDebugEnabled()) log.debug("startIfHandles is false: do nothing");
        return false;
    }

    private Notification createNotification() {
        if (log.isDebugEnabled()) log.debug("createNotification");
        // need to do that early to avoid ANR on Android 26+
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel nc = new NotificationChannel(notifChannelId, notifChannelName,
                    NotificationManager.IMPORTANCE_LOW);
            nc.setDescription(notifChannelDescr);
            if (nm != null)
                nm.createNotificationChannel(nc);
        }
        nb = new NotificationCompat.Builder(this, notifChannelId)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(getString(R.string.video_store_import))
                .setContentText("")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setTicker(null).setOnlyAlertOnce(true).setOngoing(true).setAutoCancel(true);
        return nb.build();
    }

    public void updateScanNotification(int count, String path) {
        if (nm != null && nb != null) {
            String title = (count > 0) ? getString(R.string.video_store_import) + " (" + count + ")" : getString(R.string.video_store_import);
            nb.setContentTitle(title)
              .setContentText(path != null ? path : "");
            nm.notify(NOTIFICATION_ID, nb.build());
        }
    }

    public void updateDeleteNotification(int count, String path) {
        if (nm != null && nb != null) {
            String title = (count > 0) ? getString(R.string.local_cleanup) + " (" + count + ")" : getString(R.string.local_cleanup);
            nb.setContentTitle(title)
              .setContentText(path != null ? path : "");
            nm.notify(NOTIFICATION_ID, nb.build());
        }
    }

    @Override
    public void onCreate() {
        if (log.isDebugEnabled()) log.debug("onCreate");
        // executed on each startService
        n = createNotification();
        if (log.isDebugEnabled()) log.debug("onCreate: create notification + startService {}", NOTIFICATION_ID);
        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onCreate", "created notification + startService " + NOTIFICATION_ID + " notification null? " + (n == null));
        // importer logic
        mImporter = new VideoStoreImportImpl(this);
        // setup background worker thread
        mHandlerThread = new HandlerThread("ImportWorker", Process.THREAD_PRIORITY_BACKGROUND);
        mHandlerThread.start();
        Looper looper = mHandlerThread.getLooper();
        // associate a handler with the new thread
        mHandler = new Handler(looper, this);
        // associate content observer that reports in background thread
        mContentObserver = new ContentChangeObserver(mHandler);

        // register contentobserver for files and videos, on change we import them
        try {
            getContentResolver().registerContentObserver(MediaStore.Files.getContentUri("external"),
                    true, mContentObserver);
            getContentResolver().registerContentObserver(MediaStore.Video.Media.getContentUri("external"),
                    true, mContentObserver);
        } catch (SecurityException e) {
            log.warn("Failed to register MediaStore ContentObserver - MediaProvider may not be available on this device", e);
            // Continue without MediaStore observation - the service will still function
            // but won't automatically detect external changes to the MediaStore database
        }

        // Register as a lifecycle observer AFTER all initialization is complete
        // This prevents onStart() from being called before mHandler is created
        ProcessLifecycleOwner.get().getLifecycle().addObserver(this);
    }

    @Override
    public void onDestroy() {
        if (log.isDebugEnabled()) log.debug("onDestroy - ImportState before: {}", ImportState.VIDEO.getState());
        isForeground = false;
        cleanup();
        // Reset ImportState to IDLE regardless of current state to prevent stuck spinner
        if (ImportState.VIDEO.isInitialImport() || ImportState.VIDEO.isRegularImport()) {
            if (log.isDebugEnabled()) log.debug("onDestroy - Resetting ImportState to IDLE");
            ImportState.VIDEO.setState(State.IDLE);
            LoaderUtils.notifyCategoryRowsIfReady(this);
        }
        if (log.isDebugEnabled()) log.debug("onDestroy - ImportState after: {}", ImportState.VIDEO.getState());
    }

    @SuppressWarnings("deprecation") // ACTION_MEDIA_SCANNER_SCAN_FILE reused as internal IPC action string
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // intents are delivered here.
        if (log.isDebugEnabled()) log.debug("onStartCommand:{} flags:{} startId:{} getAction {}", intent, flags, startId, ((intent != null) ? intent.getAction() : "null"));
        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "created notification + startService " + NOTIFICATION_ID + " notification null? " + (n == null));
        if (intent == null || intent.getAction() == null) {
            // VideoProvider sends an actionless start on each foreground transition.
            // A dirty database and Android 9 or earlier always require a full import.
            boolean initial = !sActive;
            boolean full = initial || ImportState.VIDEO.isDirty() || Build.VERSION.SDK_INT <= Build.VERSION_CODES.P;
            sActive = true;
            ImportState.VIDEO.setState(initial ? State.INITIAL_IMPORT : State.REGULAR_IMPORT);
            mNeedToInitScraper = true;
            if (full) scheduleFullImport(DONT_KILL_SELF, 0);
            else scheduleImport(MESSAGE_IMPORT_INCR, DONT_KILL_SELF, 0);
        } else {
            // forward startId to handler thread
            // /!\ if an action is added CHECK in startIfHandles if action is listed /!\
            String action = intent.getAction();
            // stopForeground needs to be called at each action finished when service gets idle: this is taken care by handleMessage
            if (Intent.ACTION_MEDIA_SCANNER_FINISHED.equals(action) || ArchosMediaIntent.ACTION_VIDEO_SCANNER_STORAGE_PERMISSION_GRANTED.equals(action)) {
                if (log.isDebugEnabled()) log.debug("ACTION_MEDIA_SCANNER_FINISHED {}", intent.getData());
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_MEDIA_SCANNER_FINISHED" + intent.getData());
                // happens rarely, on boot and when inserting / ejecting sd cards
                removeAllMessages(mHandler);
                scheduleFullImport(startId, flags);
                mNeedToInitScraper = true;
                if (log.isTraceEnabled()) log.trace("onStartCommand: ImportState.VIDEO.setAndroidScanning(false)");
                ImportState.VIDEO.setAndroidScanning(false);
            } else if (Intent.ACTION_MEDIA_SCANNER_STARTED.equals(action)) {
                if (log.isDebugEnabled()) log.debug("ACTION_MEDIA_SCANNER_STARTED {}", intent.getData());
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_MEDIA_SCANNER_STARTED " + intent.getData());
                pauseCleanImportsForAndroidScan();
            } else if (ArchosMediaIntent.ACTION_VIDEO_SCANNER_METADATA_UPDATE.equals(action)) {
                if (log.isDebugEnabled()) log.debug("onStartCommand: ACTION_VIDEO_SCANNER_METADATA_UPDATE {}", intent.getData());
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_MEDIA_SCANNER_STARTED " + intent.getData());
                // requests to update metadata are processed directly and don't impact importing
                if (log.isDebugEnabled()) log.debug("onStartCommand: SCAN STARTED {}", intent.getData());
                Message m = mHandler.obtainMessage(MESSAGE_UPDATE_METADATA, startId, flags, intent.getData());
                m.sendToTarget();
            } else if (ArchosMediaIntent.isVideoRemoveIntent(action)) {
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "removeIntent " + intent.getData());
                // requests to remove files are processed directly and don't impact importing
                Message m = mHandler.obtainMessage(MESSAGE_REMOVE_FILE, startId, flags, intent.getData());
                m.sendToTarget();
            } else if (Intent.ACTION_SHUTDOWN.equals(action)) {
                if (log.isDebugEnabled()) log.debug("onStartCommand: Import disabled due to shutdown");
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_SHUTDOWN");
                Message m = mHandler.obtainMessage(MESSAGE_KILL, startId, flags);
                mHandler.sendMessageDelayed(m, 1000);
            } else if (ArchosMediaIntent.ACTION_VIDEO_SCANNER_IMPORT_INCR.equals(action)) {
                if (log.isDebugEnabled()) log.debug("onStartCommand: ACTION_VIDEO_SCANNER_IMPORT_INCR {}", intent.getData());
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_VIDEO_SCANNER_IMPORT_INCR " + intent.getData());
                scheduleImport(MESSAGE_IMPORT_INCR, startId, flags);
            } else if (Intent.ACTION_MEDIA_SCANNER_SCAN_FILE.equals(action)) {
                if (log.isDebugEnabled()) log.debug("onStartCommand: ACTION_MEDIA_SCANNER_SCAN_FILE {}", intent.getData());
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "ACTION_MEDIA_SCANNER_SCAN_FILE " + intent.getData());
                Message m = mHandler.obtainMessage(MESSAGE_UPDATE_METADATA, startId, flags, intent.getData());
                m.sendToTarget();
            } else {
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStartCommand", "intent not treated, stopForeground");
                log.warn("onStartCommand: intent not treated, stopForeground");
                // not calling handleMessage thus stopForeground
                stopSelf();
            }
        }
        return Service.START_NOT_STICKY;
    }

    public static void startService(Context context) {
        // this one is called only by VideoProvider at start or when app turns background->foreground
        if (log.isDebugEnabled()) log.debug("startService");
        if (! ProcessLifecycleOwner.get().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;
        
        // Ensure MediaRetrieverService is running before starting VideoStoreImportService
        Intent mediaRetrieverIntent = new Intent(context, MediaRetrieverService.class);
        try {
            context.startService(mediaRetrieverIntent);
            if (log.isDebugEnabled()) log.debug("startService: MediaRetrieverService start requested");
        } catch (IllegalStateException e) {
            log.warn("startService: Failed to start MediaRetrieverService despite lifecycle check - timing issue", e);
        }
        
        mContext = context;
        Intent intent = new Intent(context, VideoStoreImportService.class);
        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.startService", "app in foreground calling startService");
        if (log.isDebugEnabled()) log.debug("startService: app in foreground, starting service");
        try {
            context.startService(intent); // triggers an initial video import on local storage because files might have been created meanwhile
        } catch (IllegalStateException e) {
            log.warn("startService: Failed to start VideoStoreImportService despite lifecycle check - timing issue", e);
        }
    }

    public static void stopService(Context context) {
        if (log.isDebugEnabled()) log.debug("stopService");
        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.stopService", "stopping service");
        Intent intent = new Intent(context, VideoStoreImportService.class);
        intent.setAction(Intent.ACTION_SHUTDOWN);
        context.stopService(intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (log.isDebugEnabled()) log.debug("onBind:{}", intent);
        return null;
    }
    @Override
    public boolean onUnbind(Intent intent) {
        if (log.isDebugEnabled()) log.debug("onUnbind:{}", intent);
        // unregister content observer
        if (mContentObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(mContentObserver);
            } catch (Exception e) {
                log.warn("Failed to unregister ContentObserver", e);
            }
        }
        return super.onUnbind(intent);
    }

    /** handler implementation, called in background thread */
    public boolean handleMessage(Message msg) {
        if (log.isDebugEnabled()) log.debug("handleMessage:{} what:{} startid:{}", msg, msg.what, msg.arg1);
        switch (msg.what) {
            case MESSAGE_KILL:
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_KILL - ImportState before: {}", ImportState.VIDEO.getState());
                // Reset ImportState to IDLE regardless of current state to prevent stuck spinner
                boolean wasInitialImport = ImportState.VIDEO.isInitialImport();
                if (ImportState.VIDEO.isInitialImport() || ImportState.VIDEO.isRegularImport()) {
                    if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_KILL - Resetting ImportState to IDLE");
                    ImportState.VIDEO.setState(State.IDLE);
                }
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_KILL - ImportState after: {}", ImportState.VIDEO.getState());
                if (wasInitialImport) LoaderUtils.notifyCategoryRowsIfReady(this);
                // this service used to be created through bind. So it couldn't be killed with stopself unless it was unbind
                // (which wasn't done). To have the same behavior, do not stop service for now
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_KILL -> leaving foreground");
                // Progress is posted with NotificationManager.notify(), not startForeground().
                // stopForeground alone cannot remove it while this service stays alive.
                // Clear it even when the last command had no files to process.
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
                if (nm != null) nm.cancel(NOTIFICATION_ID);
                if (msg.arg1 != DONT_KILL_SELF){
                    if (log.isDebugEnabled()) log.debug("handleMessage: stopSelf");
                    ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.handleMessage", "MESSAGE_KILL: stopSelf");
                    sActive = false;
                    stopSelf(msg.arg1);
                } else {
                    ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.handleMessage", "MESSAGE_KILL: do not stopSelf");
                    if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_KILL: do not stopSelf");
                }
                break;
            case MESSAGE_IMPORT_INCR:
            case MESSAGE_IMPORT_FULL:
                // A queued incremental request can outlive a failed full scan.
                boolean fullMode = msg.what == MESSAGE_IMPORT_FULL || ImportState.VIDEO.isDirty();
                VideoProvider.ImportNotifications notifications = VideoProvider.beginImport(fullMode);
                boolean completed = false;
                try {
                    completed = doImport(fullMode, notifications);
                } finally {
                    VideoProvider.endImport();
                    // A failed import may have committed partial writes before the exception.
                    if (fullMode && (notifications.changed || !completed)) {
                        getContentResolver().notifyChange(VideoStore.ALL_CONTENT_URI, null);
                    }
                }
                if (!mCleanupCalled) mHandler.obtainMessage(MESSAGE_KILL, DONT_KILL_SELF, msg.arg2).sendToTarget();
                break;
            case MESSAGE_UPDATE_METADATA:
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_UPDATE_METADATA");
                mImporter.doScan((Uri)msg.obj);
                if (!mCleanupCalled) mHandler.obtainMessage(MESSAGE_KILL, DONT_KILL_SELF, msg.arg2).sendToTarget();
                break;
            case MESSAGE_REMOVE_FILE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_REMOVE_FILE");
                mImporter.doRemove((Uri)msg.obj);
                if (!mCleanupCalled) mHandler.obtainMessage(MESSAGE_KILL, DONT_KILL_SELF, msg.arg2).sendToTarget();
                break;
            case MESSAGE_HIDE_VOLUME:
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_HIDE_VOLUME storageId={}", msg.arg2);
                if (VideoStoreImportImpl.hideFilesFromVolumes(getContentResolver(),
                        Collections.singletonList((String) msg.obj), System.currentTimeMillis() / 1000) > 0) {
                    getContentResolver().notifyChange(VideoStore.ALL_CONTENT_URI, null);
                }
                break;
            case MESSAGE_VOLUME_MOUNTED:
                if (log.isDebugEnabled()) log.debug("handleMessage: MESSAGE_VOLUME_MOUNTED storageId={}", msg.arg2);
                handleVolumeMounted(msg.arg2, (String) msg.obj);
                break;
            default:
                log.warn("ImportBgHandler - unknown msg.what: {} stopSelf", msg.what);
                stopSelf();
                break;
        }
        if (mNeedToInitScraper) {
            initializeScraperData();
            mNeedToInitScraper = false;
        }
        return true;
    }

    /** starts import, fullMode decides which import implementation is used */
    private boolean doImport(boolean fullMode, VideoProvider.ImportNotifications notifications) {
        if (log.isDebugEnabled()) log.debug("doImport: fullMode={}, notificationId={}", fullMode, NOTIFICATION_ID);
        if (! canReadExternalStorage(this)) {
            if (log.isDebugEnabled()) log.debug("doImport: no read permission : stop import");
            return false;
        } else
            if (log.isDebugEnabled()) log.debug("doImport: read permission : continue import");
        synchronized (this) {
            if (mCleanupCalled || !isForeground) return false;
            if (fullMode) mFullImportPending = true;
        }
        long start = System.currentTimeMillis();
        try {
            if (fullMode)
                mImporter.doFullImport();
            else
                mImporter.doIncrementalImport(this::beginIncrementalWrites);
        } catch (VideoStoreImportImpl.IncompleteImportException | OperationCanceledException e) {
            synchronized (this) {
                if (mCleanupCalled) return false;
                ImportState.VIDEO.setDirty(true);
                scheduleRetry(false);
            }
            log.warn("Incomplete video import, full scan required", e);
            return false;
        }
        long end = System.currentTimeMillis();
        if (log.isDebugEnabled()) log.debug("doImport took:{}ms full:{}", (end - start), fullMode);
        // A stopped worker must not clear a pending remount or start automatic scraping.
        if (mCleanupCalled) return false;
        // perform no longer possible delete_file and vob_insert db callbacks after incr or full import
        // this will also flush delete_files and vob_insert buffer tables
        if (!mImporter.awaitScan()) return false;
        processDeleteFileAndVobCallback(notifications.changed);
        synchronized (this) {
            if (mCleanupCalled) return false;
            mIncrementalWritesStarted = false;
            mRetryCount = 0;
            if (fullMode && !mHandler.hasMessages(MESSAGE_IMPORT_FULL)) {
                mFullImportPending = false;
                ImportState.VIDEO.setDirty(false);
            }
        }
        boolean autoScrapeEnabled = com.archos.mediascraper.AutoScrapeService.isEnable(this);
        if (autoScrapeEnabled && notifications.changed) LoaderUtils.setPostScanScrapePending(true);
        // notify all that we have new stuff
        Intent intent = new Intent(ArchosMediaIntent.ACTION_VIDEO_SCANNER_SCAN_FINISHED, null);
        intent.setPackage(ArchosUtils.getGlobalContext().getPackageName());
        sendBroadcast(intent);

        // Explicitly start AutoScrapeService after scan completes to ensure scraping happens
        // This is needed because the ContentObserver may not reliably trigger during batch inserts
        if (autoScrapeEnabled) {
            if (log.isDebugEnabled()) log.debug("doImport: starting AutoScrapeService after scan completion");
            com.archos.mediascraper.AutoScrapeService.startService(this);
        }
        if (!fullMode && notifications.changed) LoaderUtils.notifyCategoryRowsIfReady(this);
        return true;
    }

    void processDeleteFileAndVobCallback(boolean changed) {
        SQLiteDatabase db = VideoDb.get(this);
        try {
            // Previous or remote deletes can leave work even on an empty local import.
            boolean deletes = DatabaseUtils.longForQuery(db,
                    "SELECT EXISTS(SELECT 1 FROM delete_files)", null) != 0;
            if (changed || deletes) pruneOrphanMetadata(db);
            // Pruning can itself enqueue artwork. Never drain without protecting live files.
            if (deletes || (changed && DatabaseUtils.longForQuery(db,
                    "SELECT EXISTS(SELECT 1 FROM delete_files)", null) != 0)) {
                processQueuedDeletes(db);
            }
            if (DatabaseUtils.longForQuery(db, "SELECT EXISTS(SELECT 1 FROM vob_insert)", null) != 0) {
                processVobInserts(db);
            }
        } catch (SQLException | IllegalStateException e) {
            log.error("Unable to process import queues", e);
        }
    }

    static void pruneOrphanMetadata(SQLiteDatabase db) {
        try {
            // Stop at the first credit in each actor index. Joining all three credit
            // tables first multiplies the rows for actors with many roles.
            db.execSQL("DELETE FROM actor WHERE NOT EXISTS (SELECT 1 FROM plays_movie WHERE actor_plays=actor._id)"
                    + " AND NOT EXISTS (SELECT 1 FROM plays_show WHERE actor_plays=actor._id)"
                    + " AND NOT EXISTS (SELECT 1 FROM guests WHERE actor_guests=actor._id)");
            db.execSQL("delete from director where _id in (select _id from v_director_deletable)");
            db.execSQL("delete from writer where _id in (select _id from v_writer_deletable)");
            db.execSQL("delete from studio where _id in (select _id from v_studio_deletable)");
            db.execSQL("delete from genre where _id in (select _id from v_genre_deletable)");
        } catch (SQLException | IllegalStateException e) {
            log.error("processDeleteFileAndVobCallback: SQLException or IllegalStateException",e);
        }
    }

    private void processQueuedDeletes(SQLiteDatabase db) {
        Cursor c = null;
        DeleteFileCallback delCb = new DeleteFileCallback();
        String[] DeleteFileCallbackArgs;
        int cCount;
        // break down the scan in batch of WINDOW_SIZE in order to avoid SQLiteBlobTooBigException: Row too big to fit into CursorWindow crash
        // note that the db is being modified during import
        // The goal here is to remove from delete_files table all files that are still referenced in the database
        // so that they are not deleted from disk in the next loop.
        boolean protectionSuccess = true;
        try {
            // Optimize by using targeted deletes instead of one massive UNION query which is slow and can fail
            String[] tablesAndColumns = {
                    "MOVIE:cover_movie", "MOVIE:backdrop_movie",
                    "SHOW:cover_show", "SHOW:backdrop_show",
                    "EPISODE:cover_episode", "EPISODE:picture_episode",
                    "movie_posters:m_po_large_file", "movie_posters:m_po_thumb_file",
                    "movie_backdrops:m_bd_large_file", "movie_backdrops:m_bd_thumb_file",
                    "show_posters:s_po_large_file", "show_posters:s_po_thumb_file",
                    "show_backdrops:s_bd_large_file", "show_backdrops:s_bd_thumb_file",
                    "movie_collection_posters:m_coll_po_large_file", "movie_collection_posters:m_coll_po_thumb_file",
                    "movie_collection_backdrops:m_coll_bd_large_file", "movie_collection_backdrops:m_coll_bd_thumb_file",
                    "movie_collection:m_coll_po_large_file", "movie_collection:m_coll_bd_large_file",
                    "movie_collection:m_coll_po_thumb_file", "movie_collection:m_coll_bd_thumb_file"
            };

            for (String item : tablesAndColumns) {
                if (!isForeground) {
                    return;
                }
                String[] split = item.split(":");
                String table = split[0];
                String column = split[1];
                try {
                    db.execSQL("DELETE FROM delete_files WHERE name IN (SELECT " + column + " FROM " + table + " WHERE " + column + " IS NOT NULL)");
                } catch (SQLException e) {
                    log.error("processDeleteFileAndVobCallback: Error protecting metadata from {}.{}", table, column, e);
                    protectionSuccess = false;
                    break;
                }
            }
        } catch (Exception e) {
            log.error("processDeleteFileAndVobCallback: unexpected error during protection phase", e);
            protectionSuccess = false;
        }

        if (!protectionSuccess) {
            log.error("processDeleteFileAndVobCallback: protection phase failed, ABORTING disk deletion to prevent data loss");
            return;
        }

        int remainingDeleteFiles;
        try {
            // COUNT(*) produces one scalar row; unlike the paged SELECT below it
            // cannot fill a CursorWindow with delete_files entries.
            remainingDeleteFiles = (int) DatabaseUtils.longForQuery(db,
                    "SELECT COUNT(*) FROM delete_files", null);
        } catch (RuntimeException e) {
            log.error("processDeleteFileAndVobCallback: unable to count delete_files", e);
            return;
        }
        boolean cleanupProgressStarted = remainingDeleteFiles > 0;
        if (remainingDeleteFiles > 0) {
            // doFull/doIncrementalImport has already returned to IDLE. Re-enter the
            // local-import state so the existing L:D overlay can report this cleanup.
            ImportState.VIDEO.setState(ImportState.State.REGULAR_IMPORT);
            ImportState.VIDEO.setDeleting(true);
            ImportState.VIDEO.setNumberOfFilesRemainingToDelete(remainingDeleteFiles);
            updateDeleteNotification(remainingDeleteFiles, "");
        }
        try {
            // note: seems that the delete is performed not as a table trigger anymore but elsewhere
            // break down the scan in batch of WINDOW_SIZE in order to avoid SQLiteBlobTooBigException: Row too big to fit into CursorWindow crash
            // note that the db is being modified during import
            while (isForeground && mImporter.awaitScan()) {
                try {
                    int deletedFromBatch = 0;
                    c = db.rawQuery("SELECT * FROM delete_files ORDER BY " + BaseColumns._ID + " ASC LIMIT " + WINDOW_SIZE, null);
                    cCount = c.getCount();
                    if (log.isDebugEnabled()) log.debug("processDeleteFileAndVobCallback: delete_files new batch fetching window={} -> cursor has size {}", WINDOW_SIZE, cCount);
                    if (cCount == 0) {
                        if (log.isDebugEnabled()) log.debug("processDeleteFileAndVobCallback: delete_files no more data");
                        break; // break out if no more data
                    }
                    while (c.moveToNext() && isForeground) {
                        long id = c.getLong(0);
                        String path = c.getString(1);
                        long count = c.getLong(2);
                        if (log.isTraceEnabled()) log.trace("processDeleteFileAndVobCallback: delete_files {} path {} count {}", id, path, count);
                        DeleteFileCallbackArgs = new String[] {path, String.valueOf(count)};
                        delCb.callback(DeleteFileCallbackArgs);
                        // purge the db: delete row even if file delete callback fails (file deletion could be handled elsewhere
                        try {
                            // path should not be null but deal with it and remove entry in this case
                            if (path == null)
                                deletedFromBatch += db.delete("delete_files", BaseColumns._ID + "=?",
                                        new String[] {String.valueOf(id)});
                            else
                                deletedFromBatch += db.delete("delete_files", BaseColumns._ID + "=? AND name=?",
                                        new String[] {String.valueOf(id), path});
                        } catch (SQLException sqlE) {
                            log.error("processDeleteFileAndVobCallback: SQLException", sqlE);
                        }
                    }
                    if (remainingDeleteFiles > 0) {
                        remainingDeleteFiles = Math.max(0, remainingDeleteFiles - deletedFromBatch);
                        ImportState.VIDEO.setNumberOfFilesRemainingToDelete(remainingDeleteFiles);
                        updateDeleteNotification(remainingDeleteFiles, "");
                        if (deletedFromBatch == 0) {
                            log.error("processDeleteFileAndVobCallback: delete_files batch made no progress ({} remaining), stopping cleanup for this import",
                                    remainingDeleteFiles);
                            break;
                        }
                    }
                } catch (RuntimeException e) {
                    log.error("processDeleteFileAndVobCallback: SQLException or IllegalStateException or CursorWindowAllocationException",e);
                    if (CRASH_ON_ERROR) throw new RuntimeException(e);
                    break;
                } finally {
                    if (c != null) c.close();
                }
            }
        } finally {
            if (cleanupProgressStarted) {
                ImportState.VIDEO.setDeleting(false);
                ImportState.VIDEO.setNumberOfFilesRemainingToDelete(0);
                ImportState.VIDEO.setState(ImportState.State.IDLE);
            }
        }
    }

    // VobHandler owns a thread and delivers delayed work after the import service stops.
    private static synchronized VobHandler importVobHandler(Context context) {
        if (sImportVobHandler == null) sImportVobHandler = new VobHandler(context.getApplicationContext());
        return sImportVobHandler;
    }

    private void processVobInserts(SQLiteDatabase db) {
        Cursor c = null;
        VobUpdateCallback vobCb = new VobUpdateCallback(importVobHandler(this));

        // break down the scan in batch of WINDOW_SIZE in order to avoid SQLiteBlobTooBigException: Row too big to fit into CursorWindow crash
        // note that the db is being modified during import
        while (isForeground && mImporter.awaitScan()) {
            try {
                c = db.rawQuery("SELECT * FROM vob_insert ORDER BY " + BaseColumns._ID + " ASC LIMIT " + WINDOW_SIZE, null);
                int cCount = c.getCount();
                if (log.isDebugEnabled()) log.debug("processDeleteFileAndVobCallback: vob_insert new batch fetching window={} -> cursor has size {}", WINDOW_SIZE, cCount);
                // TOFIX crashes with CursorWindowAllocationException when doing getCount() though rawQuery is paginated catch it via RuntimeException
                if (cCount == 0) {
                    if (log.isDebugEnabled()) log.debug("processDeleteFileAndVobCallback: vob_insert no more data");
                    break; // break out if no more data
                }
                int removed = 0;
                while (c.moveToNext() && isForeground) {
                    long id = c.getLong(0);
                    String path = c.getString(1);
                    if (log.isTraceEnabled()) log.trace("processDeleteFileAndVobCallback: vob_insert {} path {}", id, path);
                    vobCb.callback(new String[] {path});
                    removed += path == null
                            ? db.delete("vob_insert", "_id=? AND name IS NULL", new String[]{String.valueOf(id)})
                            : db.delete("vob_insert", "_id=? AND name=?", new String[]{String.valueOf(id), path});
                }
                if (removed == 0) break;
            } catch (RuntimeException e) {
                ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.processDeleteFileAndVobCallback", "crash " + e.getMessage());
                log.error("processDeleteFileAndVobCallback: SQLException or IllegalStateException",e);
                if (CRASH_ON_ERROR) throw new RuntimeException(e);
                break;
            } finally {
                if (c != null) c.close();
            }
        }
        // don't db.close() - shared connection
    }

    private void handleVolumeMounted(int storageId, String mountPoint) {
        if (log.isDebugEnabled()) log.debug("handleVolumeMounted: storageId={}", storageId);

        // For post-Android P, we use path-based unhiding in updateVolumeHiddenStates()
        // instead of storage_id-based unhiding here
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
            if (log.isDebugEnabled()) log.debug("handleVolumeMounted: post-Android P, skipping storage_id-based unhiding");
        } else {
            // Legacy storage IDs can be reused when disks return in a different order.
            ContentValues cv = new ContentValues();
            cv.put("volume_hidden", 0);
            int updated = getContentResolver().update(
                    VideoStoreInternal.FILES_IMPORT,
                    cv,
                    "storage_id=? AND volume_hidden != 0 AND instr(_data, ?) = 1",
                    new String[]{String.valueOf(storageId), mountPoint + "/"});
            if (log.isDebugEnabled()) log.debug("handleVolumeMounted: cleared volume_hidden for {} rows", updated);
        }

        // A remounted disk can contain older MediaStore IDs than the incremental
        // watermark. Keep the full refresh and queue it once for a burst of mounts.
        synchronized (this) {
            if (mCleanupCalled) return;
            // A newly mounted drive may still be spinning up when the first query runs.
            mRetryCount = 0;
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) ImportState.VIDEO.setDirty(true);
            scheduleFullImport(DONT_KILL_SELF, storageId);
        }
    }

    // Remaps and partial inserts can advance max(_id) past rows still waiting to be copied.
    // Serialize this transition with cleanup so a stopped worker cannot start writing.
    private synchronized void beginIncrementalWrites() {
        if (mCleanupCalled) throw new OperationCanceledException();
        mIncrementalWritesStarted = true;
    }

    private synchronized void scheduleFullImport(int startId, int arg) {
        if (mCleanupCalled) return;
        mFullImportPending = true;
        // A mount, permission grant or scanner-finished event can bring a retry forward.
        mHandler.removeMessages(MESSAGE_IMPORT_FULL, RETRY_TOKEN);
        scheduleImport(MESSAGE_IMPORT_FULL, startId, arg);
    }

    // Called with the service lock held. A queued incremental would now bypass the delay.
    private void scheduleRetry(boolean mediaStoreChanged) {
        mHandler.removeMessages(MESSAGE_IMPORT_INCR);
        if (mHandler.hasMessages(MESSAGE_IMPORT_FULL)) return;
        long delayMs;
        if (mRetryCount < RETRY_DELAYS_MS.length) {
            delayMs = RETRY_DELAYS_MS[mRetryCount++];
        } else if (mediaStoreChanged) {
            // After the cap, coalesce new changes without restarting automatic retries.
            delayMs = RETRY_DELAYS_MS[RETRY_DELAYS_MS.length - 1];
        } else {
            return;
        }
        ImportState.VIDEO.setAndroidScanning(false);
        Message retry = mHandler.obtainMessage(MESSAGE_IMPORT_FULL, DONT_KILL_SELF, 0, RETRY_TOKEN);
        mHandler.sendMessageDelayed(retry, delayMs);
        log.info("Retrying full video import in {} ms", delayMs);
    }

    // Foreground commands arrive on the main thread, mount and MediaStore changes on the worker.
    private synchronized void scheduleImport(int what, int startId, int arg) {
        if (mCleanupCalled || mHandler.hasMessages(MESSAGE_IMPORT_FULL)) return;
        if (what == MESSAGE_IMPORT_FULL && ImportState.VIDEO.isDirty()) {
            ImportState.VIDEO.setAndroidScanning(false);
        }
        mHandler.removeMessages(MESSAGE_KILL);
        mHandler.removeMessages(MESSAGE_IMPORT_INCR);
        mHandler.sendMessageDelayed(mHandler.obtainMessage(what, startId, arg), 1000);
    }

    private synchronized void pauseCleanImportsForAndroidScan() {
        // A scanner-start racing a USB mount must leave the required full import queued.
        if (ImportState.VIDEO.isDirty()) return;
        removeAllMessages(mHandler);
        ImportState.VIDEO.setAndroidScanning(true);
    }

    /** removes all messages from handler */
    protected static void removeAllMessages(Handler handler) {
        if (log.isDebugEnabled()) log.debug("removeAllMessages");
        if (handler == null) {
            log.warn("removeAllMessages: handler is null, skipping");
            return;
        }
        handler.removeMessages(MESSAGE_KILL);
        handler.removeMessages(MESSAGE_IMPORT_FULL);
        handler.removeMessages(MESSAGE_IMPORT_INCR);
    }

    private final class ContentChangeObserver extends ContentObserver {
        ContentChangeObserver(Handler handler) {
            super(handler);
        }

        @Override
        public void onChange(boolean selfChange) {
            synchronized (VideoStoreImportService.this) {
                if (mCleanupCalled) return;
                if (ImportState.VIDEO.isDirty()) scheduleRetry(true);
                else scheduleImport(MESSAGE_IMPORT_INCR, DONT_KILL_SELF, 0);
            }
        }
    }

    /** ServiceConnection that will only do logging */
    private static class LoggingConnection implements ServiceConnection {
        public LoggingConnection() {
        }
        public void onServiceConnected(ComponentName name, IBinder service) {
            if (log.isDebugEnabled()) log.debug("onServiceConnected");
        }
        public void onServiceDisconnected(ComponentName name) {
            if (log.isDebugEnabled()) log.debug("onServiceDisconnected");
        }
    }

    /** calls {@link IScraperService#setupDefaultContent(boolean) }*/
    private void initializeScraperData() {
        if (log.isDebugEnabled()) log.debug("initializeScraperData()");
        Scraper scraper = new Scraper(this);
    }

    @Override
    public void onStop(LifecycleOwner owner) {
        // App in background
        isForeground = false;
        if (log.isDebugEnabled()) log.debug("onStop: LifecycleOwner app in background, stopSelf");
        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportService.onStop (lifecycle)", "app is in background stopSelf");
        cleanup();
        stopSelf();
    }

    private void cleanup() {
        if (log.isDebugEnabled()) log.debug("cleanup");
        synchronized (this) {
            if (mCleanupCalled) return;
            mCleanupCalled = true;
            if (mFullImportPending || mIncrementalWritesStarted) ImportState.VIDEO.setDirty(true);
            mHandler.removeMessages(MESSAGE_IMPORT_FULL, RETRY_TOKEN);
        }
        if (mImporter != null) mImporter.interruptImport();

        // Remove lifecycle observer to prevent callbacks to destroyed service
        ProcessLifecycleOwner.get().getLifecycle().removeObserver(this);

        // Stop MediaRetrieverService when VideoStoreImportService is being cleaned up
        Intent mediaRetrieverIntent = new Intent(this, MediaRetrieverService.class);
        stopService(mediaRetrieverIntent);
        if (log.isDebugEnabled()) log.debug("cleanup: MediaRetrieverService stop requested");

        // Stop the handler thread
        if (mHandlerThread != null) {
            if (log.isDebugEnabled()) log.debug("Stopping ImportWorker tid={}", mHandlerThread.getThreadId());
            mHandlerThread.quit();
            mHandlerThread = null;
        }
        // Clean up the importer
        if (mImporter != null) {
            mImporter.destroy();
        }
        // Unregister the ContentObserver
        if (mContentObserver != null) {
            getContentResolver().unregisterContentObserver(mContentObserver);
            mContentObserver = null;
        }
        // Remove the VolumeState observer
        if (mVolumeState != null) {
            mVolumeState.unregisterReceiver();
            mVolumeState.removeObserver(mVolumeStateObserver); // Also remove the observer
            mVolumeStateObserver = null;
            mVolumeState = null;
        }
        // Cancel the notification
        nm.cancel(NOTIFICATION_ID);
    }

    @Override
    public void onStart(@NonNull LifecycleOwner owner) {
        // Safety check: ensure handler is initialized before proceeding
        if (mHandler == null) {
            log.warn("onStart: mHandler is null, initialization not complete yet, ignoring");
            return;
        }

        // App in foreground - restart MediaRetrieverService
        isForeground = true;
        if (log.isDebugEnabled()) log.debug("onStart: LifecycleOwner app in foreground, restarting MediaRetrieverService");
        
        // Restart MediaRetrieverService for foreground operation
        Intent mediaRetrieverIntent = new Intent(this, MediaRetrieverService.class);
        startService(mediaRetrieverIntent);
        if (log.isDebugEnabled()) log.debug("onStart: MediaRetrieverService restart requested");
        
        if (mVolumeState == null) {
            watchVolumes(new VolumeState(this));
        } else {
            mHandler.post(mVolumeState::updateState);
        }
    }

    void watchVolumes(VolumeState volumeState) {
        mVolumeState = volumeState;
        mVolumeStateObserver = volumes -> {
            if (mCleanupCalled) return;
            for (Volume volume : volumes) {
                int what = volume.getMountState() ? MESSAGE_VOLUME_MOUNTED : MESSAGE_HIDE_VOLUME;
                mHandler.obtainMessage(what, DONT_KILL_SELF, volume.getStorageId(), volume.getMountPoint()).sendToTarget();
            }
        };
        volumeState.addObserver(mVolumeStateObserver);
        // HDD spin-up can block enumeration. Serialize scans and broadcasts on ImportWorker.
        volumeState.registerReceiver(mHandler);
        mHandler.post(volumeState::updateState);
    }

}

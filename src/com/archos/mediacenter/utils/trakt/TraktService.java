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

package com.archos.mediacenter.utils.trakt;

import com.archos.filecorelibrary.ProfileStorage;

import android.app.Service;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Binder;
import androidx.core.content.IntentCompat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ProcessLifecycleOwner;
import androidx.preference.PreferenceManager;
import android.provider.BaseColumns;
import android.view.Display;
import android.widget.Toast;

import com.archos.mediacenter.utils.trakt.Trakt.Status;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.archos.mediacenter.utils.videodb.PlaybackWatched;
import com.archos.medialib.R;
import com.archos.environment.NetworkState;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediascraper.AutoScrapeService;
import com.archos.mediascraper.BaseTags;
import com.archos.mediascraper.ScrapeStatus;
import com.uwetrottmann.trakt5.entities.BaseEpisode;
import com.uwetrottmann.trakt5.entities.BaseMovie;
import com.uwetrottmann.trakt5.entities.BaseSeason;
import com.uwetrottmann.trakt5.entities.BaseShow;
import com.uwetrottmann.trakt5.entities.EpisodeIds;
import com.uwetrottmann.trakt5.entities.HistoryEntry;
import com.uwetrottmann.trakt5.entities.LastActivities2;
import com.uwetrottmann.trakt5.entities.ListEntry;
import com.uwetrottmann.trakt5.entities.MovieIds;
import com.uwetrottmann.trakt5.entities.PlaybackResponse;
import com.uwetrottmann.trakt5.entities.SyncEpisode;
import com.uwetrottmann.trakt5.entities.SyncItems;
import com.uwetrottmann.trakt5.entities.SyncMovie;
import com.uwetrottmann.trakt5.entities.TraktList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.threeten.bp.LocalDateTime;
import org.threeten.bp.OffsetDateTime;
import org.threeten.bp.ZoneOffset;

import java.beans.PropertyChangeEvent;
import java.beans.PropertyChangeListener;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public class TraktService extends Service implements DefaultLifecycleObserver {

    private static final Logger log = LoggerFactory.getLogger(TraktService.class);
    private static final String TAG = "TraktService";

    private SharedPreferences mPreferences;

    private volatile boolean mNetworkStateListenerAdded = false;
    private boolean mWaitBeforeSync = false;
    private static long mLastTimeSync = -1;

    private Trakt mTrakt = null;
    private boolean mBusy = false;
    private final IBinder mBinder = new TraktBinder();
    // Owned on the main thread. A replacement service queues behind any finishing sync.
    private static HandlerThread sWorker;
    private static TraktHandler sWorkerOwner;
    private volatile boolean mDestroyed;
    private TraktHandler mBackgroundHandler;
    private Handler mUiHandler;
    private Toast mToast = null;
    // Display the last caller was running on, so Toasts show up there instead of the default
    // display. Stays on the primary display when the caller is not display-aware.
    private int mToastDisplayId = Display.DEFAULT_DISPLAY;
    private NetworkState mNetworkState;

    private static final int MSG_RESULT = 0;
    private static final int MSG_INTENT = 1;
    private static final int MSG_NETWORK_ON = 2;

    private static final long NETWORK_NETWORK_ON_DELAY = 600000; // in ms: 10min
    private static final long NOTIFY_DELAY = 5000; // in ms: 5sec

    private static final String INTENT_ACTION_WATCHING = "archos.mediacenter.utils.trakt.action.WATCHING";
    private static final String INTENT_ACTION_WATCHING_STOP = "archos.mediacenter.utils.trakt.action.WATCHING_STOP";
    private static final String INTENT_ACTION_WATCHING_PAUSE = "archos.mediacenter.utils.trakt.action.WATCHING_PAUSE";
    private static final String INTENT_ACTION_PLAYBACK_WATCHED = "archos.mediacenter.utils.trakt.action.PLAYBACK_WATCHED";
    private static final String INTENT_ACTION_MARK_AS = "archos.mediacenter.utils.trakt.action.MARK_AS";
    private static final String INTENT_ACTION_WIPE = "archos.mediacenter.utils.trakt.action.WIPE";
    private static final String INTENT_ACTION_WIPE_COLLECTION = "archos.mediacenter.utils.trakt.action.WIPE_COLLECTION";
    private static final String INTENT_ACTION_SYNC = "archos.mediacenter.utils.trakt.action.SYNC";
    private static final String INTENT_ACTION_FORCE_PUSH = "archos.mediacenter.utils.trakt.action.FORCE_PUSH";
    private static final String INTENT_ACTION_FORCE_PULL = "archos.mediacenter.utils.trakt.action.FORCE_PULL";

    /** Count of resume-point downloads skipped in the current sync session due to unknown duration. */
    private int mSyncSkippedNoDuration = 0;

    public static final int FLAG_SYNC_AUTO =                0x001;
    public static final int FLAG_SYNC_LAST_ACTIVITY_VETO =  0x002;
    public static final int FLAG_SYNC_MOVIES =              0x004;
    public static final int FLAG_SYNC_SHOWS =               0x008;
    public static final int FLAG_SYNC_TO_DB_WATCHED =       0x010; // need to resync watched status from trakt to db
    public static final int FLAG_SYNC_TO_DB_COLLECTION =    0x020;
    public static final int FLAG_SYNC_TO_TRAKT_WATCHED =    0x040;
    public static final int FLAG_SYNC_TO_TRAKT_COLLECTION = 0x080;
    public static final int FLAG_SYNC_NOW =                 0x100;
    public static final int FLAG_SYNC_PROGRESS =            0x200; // need to sync resume points
    public static final int FLAG_SYNC_TO_DB = FLAG_SYNC_TO_DB_WATCHED | FLAG_SYNC_TO_DB_COLLECTION;
    public static final int FLAG_SYNC_TO_TRAKT = FLAG_SYNC_TO_TRAKT_WATCHED | FLAG_SYNC_TO_TRAKT_COLLECTION;
    public static final int FLAG_SYNC_FULL = FLAG_SYNC_TO_DB | FLAG_SYNC_TO_TRAKT | FLAG_SYNC_MOVIES | FLAG_SYNC_SHOWS;

    private static final long TRAKT_SYNC_DELAY = 30; // in sec

    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY = ProfileStorage.name("trakt_last_activity");
    public static final String PREFERENCE_TRACK_LAST_ACTIVITY_MOVIE = ProfileStorage.name("trakt_last_activity_movie");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_MOVIE_WATCHED = ProfileStorage.name("trakt_last_activity_movie_watched");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_MOVIE_PAUSED = ProfileStorage.name("trakt_last_activity_movie_paused");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE = ProfileStorage.name("trakt_last_activity_episode");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE_WATCHED = ProfileStorage.name("trakt_last_activity_episode_watched");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE_PAUSED = ProfileStorage.name("trakt_last_activity_episode_paused");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_LIST = ProfileStorage.name("trakt_last_activity_list");
    public static final String PREFERENCE_TRAKT_LAST_ACTIVITY_TIME_CHECKED_UTC = ProfileStorage.name("trakt_last_activity_time_checked_utc");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_WATCHED = ProfileStorage.name("trakt_last_time_sync_to_db_watched");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS = ProfileStorage.name("trakt_last_time_sync_to_db_progress");
    private static final String PREFERENCE_RESUME_SCAN_REVISION = ProfileStorage.name("resume_scan_revision");
    static final String PREFERENCE_TRAKT_SYNCED_RESUME_SCAN = ProfileStorage.name("trakt_synced_resume_scan");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_WATCHED = ProfileStorage.name("trakt_last_time_sync_watched");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_PROGRESS = ProfileStorage.name("trakt_last_time_sync_progress");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_LIST = ProfileStorage.name("trakt_last_time_sync_list");
    public static final String PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_LIST = ProfileStorage.name("trakt_last_time_sync_to_db_list");
    public static final String PREFERENCE_TRAKT_FIRST_SYNC_DONE = ProfileStorage.name("trakt_first_sync_done");
    /** Outcome of the last background sync: 0=success, 1=network error, 2=auth error, 3=account locked. */
    public static final String PREFERENCE_TRAKT_LAST_SYNC = ProfileStorage.name("trakt_last_sync");
    public static final String PREFERENCE_TRAKT_LAST_SYNC_STATUS = ProfileStorage.name("trakt_last_sync_status");
    public static final int SYNC_STATUS_SUCCESS = 0;
    public static final int SYNC_STATUS_ERROR = 4;
    public static final int SYNC_STATUS_ERROR_NETWORK = 1;
    public static final int SYNC_STATUS_ERROR_AUTH = 2;
    public static final int SYNC_STATUS_ERROR_ACCOUNT_LOCKED = 3;
    /** Number of resume-point downloads skipped in the last sync because the local file duration was unknown. */
    public static final String PREFERENCE_TRAKT_SKIPPED_NO_DURATION = ProfileStorage.name("trakt_skipped_no_duration");
    /** Cumulative number of live scrobble attempts skipped because the video lacked Trakt-compatible metadata. Reset on sign-out. */
    public static final String PREFERENCE_TRAKT_SKIPPED_NO_METADATA = ProfileStorage.name("trakt_skipped_no_metadata");

    // Clients can check the foreground state even between service instances.
    private static volatile boolean isForeground = true;
    private static final DefaultLifecycleObserver foregroundObserver = new DefaultLifecycleObserver() {
        @Override public void onStart(LifecycleOwner owner) { isForeground = true; }
        @Override public void onStop(LifecycleOwner owner) { isForeground = false; }
    };

    private NetworkState networkState = null;
    private PropertyChangeListener propertyChangeListener = null;
    public class TraktBinder extends Binder {
        TraktService getService() {
            return TraktService.this;
        }
    }

    private class TraktHandler extends Handler {
        private final Context mContext;
        public TraktHandler(Looper looper, Context context) {
            super(looper);
            mContext = context;
        }

        private int lastHandledStartId;

        @Override
        public void handleMessage(Message msg) {
            if (mDestroyed) return;
            if (log.isDebugEnabled()) log.debug("handleMessage msg={}", msg.toString());
            if (msg.what == MSG_INTENT) {
                lastHandledStartId = msg.arg1;
                Intent intent = (Intent) msg.obj;
                String action = intent.getAction();

                VideoDbInfo videoInfo = IntentCompat.getParcelableExtra(intent, "video_info", VideoDbInfo.class);
                final long videoID = intent.getLongExtra("video_id", -1);
                final Messenger messenger = IntentCompat.getParcelableExtra(intent, "messenger", Messenger.class);
                final boolean notify = intent.getBooleanExtra("notify", false);
                final long intentTime = notify ? intent.getLongExtra("notify_time", -1) : -1;
                Trakt.Result result = null;
                String traktAction = null;
                int lastActivityFlag = 0;

                mTrakt = Trakt.currentLogin(mContext, mTrakt);

                if (mTrakt != null) {
                    if (action.equals(INTENT_ACTION_WATCHING)) {
                        final float progress = intent.getFloatExtra("progress", -1);
                        if (log.isDebugEnabled()) log.debug("postWatching progress={}", progress);
                        if (videoInfo == null && videoID >= 0)
                            videoInfo = VideoDbInfo.fromId(getContentResolver(), videoID);
                        if (videoInfo != null) {
                            // track scrobbles that will be skipped due to missing Trakt-compatible metadata
                            final String metaId = videoInfo.isShow ? videoInfo.scraperEpisodeId : videoInfo.scraperMovieId;
                            if (metaId == null || metaId.isEmpty()) {
                                final int newSkipCount = mPreferences.getInt(PREFERENCE_TRAKT_SKIPPED_NO_METADATA, 0) + 1;
                                mPreferences.edit().putInt(PREFERENCE_TRAKT_SKIPPED_NO_METADATA, newSkipCount).apply();
                                log.info("postWatching: missing metadata for {}, scrobble will be skipped — count now {}",
                                        videoInfo.scraperTitle, newSkipCount);
                            }
                            final float finalProgress = progress >= 0 ? progress : -progress;
                            result = mTrakt.postWatching(videoInfo, finalProgress);
                            if (log.isDebugEnabled()) log.debug("postWatching, result: {}", result.status);
                            if (result.status != Status.ERROR) {
                                // continue the service even in case of network error
                                mBusy = true;
                            }
                        }
                    } else if (action.equals(INTENT_ACTION_WATCHING_STOP) || action.equals(INTENT_ACTION_WATCHING_PAUSE)) {
                        float progress = intent.getFloatExtra("progress", -1);
                        if (videoInfo == null && videoID >= 0)
                            videoInfo = VideoDbInfo.fromId(getContentResolver(), videoID);
                        if (videoInfo != null && progress >= 0 && (videoInfo.resumeAccount == null
                                || (videoInfo.resumeAccount.equals(Trakt.playbackAccount(mPreferences))
                                        && isCurrentPause(videoInfo)))) {
                            result = mTrakt.postWatchingPause(videoInfo, progress);
                            if (result.status == Status.SUCCESS || result.status == Status.SUCCESS_ALREADY)
                                acknowledgeResume(videoInfo, false);
                        }
                        mBusy = false;
                    } else if (action.equals(INTENT_ACTION_PLAYBACK_WATCHED)) {
                        mBusy = false;
                        Status status = mNetworkState.isConnected() ? uploadPlaybackWatches() : Status.ERROR_NETWORK;
                        if (status == Status.ERROR_NETWORK) addListener();
                        result = status == Status.ERROR_AUTH || status == Status.ERROR_ACCOUNT_LOCKED
                                ? handleSyncStatus(status, FLAG_SYNC_TO_TRAKT_WATCHED, "playback watch")
                                : Trakt.Result.get(status);
                    } else if (action.equals(INTENT_ACTION_MARK_AS)) {
                        // get last activity before doing some activity on trakt
                        traktAction = intent.getStringExtra("action");
                        if (log.isDebugEnabled()) log.debug("markAs: {}", traktAction);

                        if (traktAction != null && videoInfo != null) {
                            final boolean wasBusy = mBusy;
                            mBusy = true;
                            result = mTrakt.getLastActivity();

                            lastActivityFlag = getFlagsFromTraktLastActivity(result);
                            if (result != null && result.status != Trakt.Status.ERROR_NETWORK) {
                                result = mTrakt.markAs(traktAction, videoInfo);
                            } else

                                Trakt.setFlagSyncPreference(mPreferences, FLAG_SYNC_TO_TRAKT_WATCHED);
                            mBusy = wasBusy;
                        }
                    } else if (action.equals(INTENT_ACTION_SYNC)) {
                        int flag = intent.getIntExtra("flag_sync", 0);
                        result = sync(flag);
                        // trakt_last_sync and sync status are written by handleSyncStatus() inside sync()
                    } else if (action.equals(INTENT_ACTION_FORCE_PUSH) || action.equals(INTENT_ACTION_FORCE_PULL)) {
                        result = manualSync(action.equals(INTENT_ACTION_FORCE_PUSH), intent.getStringExtra("account"));
                    }
                }
                // action that can be run with a null mTrakt
                if (action.equals(INTENT_ACTION_WIPE)) {
                    result = wipe();
                } else if (action.equals(INTENT_ACTION_WIPE_COLLECTION)) {
                    result = wipeCollection();
                }

                if (result == null)
                    result = mTrakt == null ? Trakt.Result.get(Status.ERROR_AUTH) : Trakt.Result.getError();
                if (traktAction != null && videoInfo != null) {
                    final Status status = result.status;
                    if (log.isDebugEnabled()) log.debug("markAs: Trakt.Status: {}, scrapeStatus: {}", status, videoInfo.scrapeStatus);
                    if (status == Status.SUCCESS || status == Status.SUCCESS_ALREADY) {
                        if (lastActivityFlag == 0) {
                            // last activity is us
                            final long time = getCurrentTraktTime();
                            if (videoInfo.isShow)
                                Trakt.setLastTimeShowWatched(mPreferences, time);
                            else
                                Trakt.setLastTimeMovieWatched(mPreferences, time);
                        }
                        saveTraktStatus(videoInfo, traktAction);
                        sync(lastActivityFlag | FLAG_SYNC_AUTO | FLAG_SYNC_LAST_ACTIVITY_VETO /* don't need to check lastActivity again */);
                    } else if (status == Status.ERROR_NETWORK ||
                            videoInfo.scrapeStatus == null ||
                            videoInfo.scrapeStatus != ScrapeStatus.NOT_FOUND) {
                        //saveCache(videoInfo, traktAction);
                    }
                }
                if (notify && result.status == Status.SUCCESS && (System.currentTimeMillis() - intentTime) <= NOTIFY_DELAY) {
                    if (result.objType == Trakt.Result.ObjectType.RESPONSE && result.obj != null) {
                        TraktAPI.Response resp = (TraktAPI.Response) result.obj;
                        if (resp.message != null)
                            showToast(resp.message);
                    }
                }
                if (messenger != null) {
                    Message remoteMsg = Message.obtain();
                    remoteMsg.what = MSG_RESULT;
                    Bundle bundle = new Bundle();
                    bundle.putSerializable("status", result.status);
                    remoteMsg.obj = bundle;
                    try {
                        messenger.send(remoteMsg);
                    } catch (RemoteException e) {
                    }
                }
            } else if (msg.what == MSG_NETWORK_ON) {
                if (mTrakt != null) {
                    if (log.isDebugEnabled()) log.debug("MSG_NETWORK_ON: sync");
                    sync(FLAG_SYNC_AUTO);
                }
            }
            /*
            if (mTrakt != null) {
                if (needSendCache(TraktService.this)) {
                    //addListener(false);
                    addListener();
                } else {
                    removeListener();
                }
            }
             */
            if (!mDestroyed && (mTrakt == null || (!mBusy && !mNetworkStateListenerAdded && !mWaitBeforeSync))
                    && !hasMessages(MSG_INTENT) && !hasMessages(MSG_NETWORK_ON)) {
                stopSelfResult(lastHandledStartId);
            }
        }
    }

    private static boolean needSendCache(Context context) {
        for (String action : Trakt.ACTIONS) {
            String xmlName = Trakt.getXmlName(action);
            File xmlFile = context.getFileStreamPath(xmlName);
            if (xmlFile != null && xmlFile.exists())
                return true;
        }
        if (Trakt.getFlagSyncPreference(PreferenceManager.getDefaultSharedPreferences(context)) != 0)
            return true;
        return false;
    }

    private void saveTraktStatus(VideoDbInfo videoInfo, String action) {
        final boolean markSeen = (action.equals(Trakt.ACTION_SEEN) || action.equals(Trakt.ACTION_UNSEEN));
        if (markSeen)
            videoInfo.traktSeen = action.equals(Trakt.ACTION_SEEN) ? 1 : 0;
        else
            videoInfo.traktLibrary = action.equals(Trakt.ACTION_LIBRARY) ? 1 : 0;

        if (videoInfo.id != -1) {
            if (log.isDebugEnabled()) log.debug("saveTraktStatus, id: {}", videoInfo.id);
            final String where = VideoStore.Video.VideoColumns._ID + " = " + videoInfo.id;
            ContentResolver resolver = getContentResolver();
            ContentValues values = new ContentValues(1);
            if (markSeen)
                values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, videoInfo.traktSeen);
            else
                values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY, videoInfo.traktLibrary);
            resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                    values, where, null);
        }
    }

    private static final String WIPE_SELECTION = VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN + " = 1 OR " +
            VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY + " = 1";

    private static final String WIPE_COLLECTION_SELECTION = VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY + " = 1";

    private static final String MOVIE_ONLINE_ID_PROJECTION[] = new String[] {
            BaseColumns._ID,
            VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID,
            VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED
    };

    private static final String SHOW_ONLINE_ID_PROJECTION[] = new String[] {
            BaseColumns._ID,
            VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID,
            VideoStore.Video.VideoColumns.SCRAPER_E_SEASON,
            VideoStore.Video.VideoColumns.SCRAPER_E_EPISODE,
            VideoStore.Video.VideoColumns.SCRAPER_E_ONLINE_ID,
            VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED
    };

    private static final String SYNC_PROGRESS_PROJECTION[] = new String[] {
            BaseColumns._ID,
    };

    private static String getVideoToMarkSelection(String library, int scraperType, boolean toMark) {
        if (library.equals(Trakt.LIBRARY_WATCHED)) {
            if (toMark)
                return "(" + VideoStore.Video.VideoColumns.BOOKMARK + " = -2 AND " +
                        VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE + " = " + scraperType + " AND " +
                        VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN + " = 0)";
            else
                return "(" + VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE + " = " + scraperType + " AND " +
                        VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN + " = " + Trakt.TRAKT_DB_UNMARK + ")";
        } else {
            if (toMark)
                return "(" + VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE + " = " + scraperType + " AND " +
                        VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY + " = 0)";
            else
                return "(" + VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE + " = " + scraperType + " AND " +
                        VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY + " = " + Trakt.TRAKT_DB_UNMARK + ")";
        }
    }

    private static class InBuilder {
        String mSelection = null;
        int mCount;

        public InBuilder(String inSelection) {
            mSelection = inSelection + " IN (";
            mCount = 0;
        }
        public void addParam(String arg) {
            if (mCount == 0)
                mSelection += arg;
            else
                mSelection += ", " + arg;
            mCount ++;
        }
        public void addParam(int arg) {
            addParam(String.valueOf(arg));
        }
        public String get() {
            if (mCount > 0) {
                mSelection += ")";
                return mSelection;
            } else {
                return null;
            }
        }
    }

    private Trakt.Result wipe() {
        removeListener();
        // wipe trakt* from db
        final ContentResolver cr = getContentResolver();
        ContentValues values = new ContentValues(2);
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 0);
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY, 0);
        cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                "((" + WIPE_SELECTION + ") AND watch_session IS NULL AND watch_revision=0) OR Archos_traktSeen=2", null);
        values.remove(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN);
        cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                "watch_session IS NOT NULL OR watch_revision>0", null);
        String account = Trakt.playbackAccount(mPreferences);
        cr.delete(PlaybackWatched.PENDING, "account IS NOT ?", new String[]{account == null ? "" : account});
        values.clear();
        values.putNull(VideoStore.Video.VideoColumns.RESUME_ACCOUNT);
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, 0);
        cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                "resume_account IS NOT NULL AND resume_account <> ?", new String[]{account == null ? "" : account});
        return Trakt.Result.getSuccess();
    }

    private Trakt.Result wipeCollection() {
        final ContentResolver cr = getContentResolver();
        ContentValues values = new ContentValues(1);
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY, 0);
        cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values, WIPE_COLLECTION_SELECTION, null);
        return Trakt.Result.getSuccess();
    }

    private static ContentValues getValuesMarkAs(String library, boolean mark) {
        ContentValues values;
        if (library.equals(Trakt.LIBRARY_WATCHED)) {
            values = PlaybackWatched.explicitHistory(mark);
        } else {
            values = new ContentValues(1);
            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY, mark ? 1 : 0);
        }
        return values;
    }

    /**
     * When linking trakt for the first time, skip pushing the whole local history to trakt and
     * instead mark already-watched items as "synced" so future runs only send fresh events.
     */
    private int seedLocalWatchedAsSynced() {
        final ContentResolver cr = getContentResolver();
        final ContentValues values = new ContentValues(1);
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        final String watchedMovies = getVideoToMarkSelection(Trakt.LIBRARY_WATCHED, BaseTags.MOVIE, true);
        final String watchedShows = getVideoToMarkSelection(Trakt.LIBRARY_WATCHED, BaseTags.TV_SHOW, true);
        final String selection = watchedMovies + " OR " + watchedShows;
        final int updated = cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values, selection, null);
        if (log.isDebugEnabled()) log.debug("seedLocalWatchedAsSynced: seeded {} watched videos as already synced", updated);
        return updated;
    }

    private Trakt.Status syncFlushEpisodeList(String library, TraktAPI.EpisodeListParam param,
                                              ArrayList<TraktAPI.Episode> episodeList, ContentResolver cr, String selection, boolean mark) {
        if (!episodeList.isEmpty()) {
            param.episodes = new TraktAPI.Episode[episodeList.size()];
            param.episodes = episodeList.toArray(param.episodes);
            ArrayList<SyncEpisode> eps = new ArrayList<SyncEpisode>();
            for (TraktAPI.Episode ep : param.episodes){
                SyncEpisode se = new SyncEpisode();
                EpisodeIds ids = new EpisodeIds();
                ids.tmdb = ep.tmdb ;
                se.id(ids);
                if (mark && library.equals(Trakt.LIBRARY_WATCHED) && ep.last_played != null) {
                    // Preserve actual watch date instead of "now" when backfilling
                    se.watchedAt(OffsetDateTime.parse(ep.last_played));
                }
                eps.add(se);
            }
            SyncItems si = new SyncItems();
            si.episodes(eps);
            final Trakt.Result result = mTrakt.markAs(Trakt.getAction(library, mark), si, true);
            if (result.status == Trakt.Status.ERROR_NETWORK)
                return Trakt.Status.ERROR_NETWORK;
            if (selection != null && (result.status == Trakt.Status.SUCCESS ||
                    result.status == Trakt.Status.SUCCESS_ALREADY)){
                cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                        getValuesMarkAs(library, mark), selection + " AND " +
                                getVideoToMarkSelection(library, BaseTags.TV_SHOW, mark), null);
            }
        }
        return Trakt.Status.SUCCESS;
    }

    // HYBRID APPROACH: Combines original logic with new architecture
    // This method preserves the original's smart conflict resolution while using cleaner separation
    @SuppressWarnings("unchecked")
    private Trakt.Status syncPlaybackStatusHybrid() {
        if (log.isDebugEnabled()) log.debug("syncPlaybackStatusHybrid start - combining original logic with new architecture");
        
        // 1. FETCH TRAKT DATA ONCE (like original) - single API call for efficiency
        long scanRevision = getResumeScanRevision(mPreferences);
        Trakt.Result resultTraktProgress = mTrakt.getPlaybackStatusForScan(scanRevision);
        if (resultTraktProgress.status != Trakt.Status.SUCCESS) return resultTraktProgress.status;
        java.util.List<PlaybackResponse> traktProgress = (java.util.List<PlaybackResponse>) resultTraktProgress.obj;
        
        Trakt.Result resultTraktWatched = mTrakt.getWatchedStatus();
        java.util.List<HistoryEntry> traktWatched = null;
        if (resultTraktWatched.status == Trakt.Status.SUCCESS &&
                resultTraktWatched.objType == Trakt.Result.ObjectType.MOVIES) {
            traktWatched = (java.util.List<HistoryEntry>) resultTraktWatched.obj;
        }
        
        // 2. UPLOAD WITH ORIGINAL CONFLICT CHECKING (DB → Trakt)
        // This preserves the critical "don't overwrite newer progress" logic
        Trakt.Status uploadStatus = syncResumePointsToTrakt(traktProgress);
        if (uploadStatus == Trakt.Status.ERROR_NETWORK || uploadStatus == Trakt.Status.ERROR_ACCOUNT_LOCKED || uploadStatus == Trakt.Status.ERROR_AUTH) {
            return uploadStatus;
        }
        
        // 3. DOWNLOAD WITH NEW IMPROVED LOGIC (Trakt → DB)
        // This uses your enhanced conflict resolution and specification compliance
        Trakt.Status downloadStatus = syncResumePointsToDb(traktProgress);
        if (downloadStatus == Trakt.Status.ERROR_NETWORK || downloadStatus == Trakt.Status.ERROR_ACCOUNT_LOCKED || downloadStatus == Trakt.Status.ERROR_AUTH) {
            return downloadStatus;
        }

        downloadStatus = syncWatchedStatusToDb(traktWatched);
        if (downloadStatus == Trakt.Status.ERROR_NETWORK || downloadStatus == Trakt.Status.ERROR_ACCOUNT_LOCKED || downloadStatus == Trakt.Status.ERROR_AUTH) {
            return downloadStatus;
        }

        long maxPaused = getMaxPausedAtSeconds(traktProgress);
        if (maxPaused <= 0) maxPaused = System.currentTimeMillis() / 1000L;
        long lastSync = mPreferences.getLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS, 1);
        mPreferences.edit()
                .putLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS, Math.max(maxPaused, lastSync))
                .putLong(PREFERENCE_TRAKT_SYNCED_RESUME_SCAN, scanRevision)
                .apply();

        if (log.isDebugEnabled()) log.debug("syncPlaybackStatusHybrid complete - preserved original logic with new architecture");
        return Trakt.Status.SUCCESS;
    }

    private long getMaxPausedAtSeconds(java.util.List<PlaybackResponse> videos) {
        long max = 0;
        if (videos != null) {
            for (PlaybackResponse v : videos) {
                if (v != null && v.paused_at != null) {
                    max = Math.max(max, v.paused_at.toEpochSecond());
                }
            }
        }
        return max;
    }

    /**
     * Applies the resume conflict policy in both directions: the newest playback wins and
     * progress only breaks an exact timestamp tie.  In particular, an old 95% Trakt entry
     * must not turn a newer local 50% resume point into a completed video.
     */
    private static boolean remoteResumeWins(PlaybackResponse remote, VideoDbInfo local) {
        if (remote == null || remote.progress == null || local == null) return false;

        final long remotePlayedAt = remote.paused_at != null ? remote.paused_at.toEpochSecond() : 0;
        if (local.watchRevision > 0 && remotePlayedAt <= local.watchRevision / 1000L) return false;
        final long localPlayedAt = local.lastTimePlayed;
        if (remotePlayedAt > 0 && localPlayedAt > 0 && remotePlayedAt != localPlayedAt) {
            return remotePlayedAt > localPlayedAt;
        }
        if (remotePlayedAt > 0 && localPlayedAt <= 0) return true;
        if (remotePlayedAt <= 0 && localPlayedAt > 0) return false;

        return remote.progress > Math.abs(local.traktResume);
    }

    /** Returns whether a Trakt playback entry identifies the same movie or episode as the local row. */
    private static boolean isSameTraktVideo(PlaybackResponse remote, VideoDbInfo local) {
        return remote != null && local != null &&
                ((remote.movie != null && remote.movie.ids != null && local.scraperMovieId != null &&
                        Objects.equals(remote.movie.ids.tmdb, Integer.valueOf(local.scraperMovieId))) ||
                        (remote.episode != null && remote.episode.ids != null && local.scraperEpisodeId != null &&
                                Objects.equals(remote.episode.ids.tmdb, Integer.valueOf(local.scraperEpisodeId))));
    }

    /**
     * Keeps Recently Played ordered by the newest playback. A remote entry without usable
     * progress must not create a Recently Played row.
     */
    private static boolean shouldUpdateLastPlayed(PlaybackResponse remote, VideoDbInfo local,
                                                  long remotePlayedAt, int remoteResumePercent) {
        return remoteResumeWins(remote, local) &&
                local.lastTimePlayed < remotePlayedAt && remoteResumePercent > 0;
    }

    static boolean shouldImportRemoteResume(PlaybackResponse remote, VideoDbInfo local,
                                            int remoteResumePercent, int position) {
        if (!remoteResumeWins(remote, local) || local.resume == -2 || remoteResumePercent <= 0) return false;
        if (local.traktSeen != 1) return Math.abs(local.traktResume) != remoteResumePercent;
        // A watched file can still have a bookmark. A newer rewatch on another device
        // replaces that bookmark while retaining the local watched flag.
        return local.creditsStartMs >= 0 && local.resume > 0 && position > 0 && position != local.resume
                && remote.paused_at != null && remote.paused_at.toEpochSecond() > local.lastTimePlayed
                && !PlaybackWatched.reached(position, local.duration, local.creditsStartMs, false);
    }

    // Upload resume points from DB to Trakt with original conflict checking logic
    private Trakt.Status syncResumePointsToTrakt(java.util.List<PlaybackResponse> traktVideos) {
        if (log.isDebugEnabled()) log.debug("syncResumePointsToTrakt start");
        final ContentResolver cr = getContentResolver();
        
        // Get all videos watched on device not yet synced to trakt (traktResume < 0: negative traktResume means set but not yet synced)
        // This is the EXACT same query from the original method
        Cursor c1= cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, VideoDbInfo.COLUMNS,
                VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID + " > 0 AND " + 
                VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME + " < 0 AND " + 
                VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED + " > 0",
                null, null);
        
        boolean queuedFinished = false;
        if (c1 != null) {
            if (c1.getCount() > 0) {
                c1.moveToFirst();
                do {
                    VideoDbInfo videoInfo = VideoDbInfo.fromCursor(c1, false);
                    if (videoInfo != null &&
                            (videoInfo.scraperMovieId != null || videoInfo.scraperEpisodeId != null) &&
                            videoInfo.traktResume < 0) {
                        final int pendingPercent = Math.abs(videoInfo.traktResume);
                        // A pending 100% is a finished viewing the player could not record, not a
                        // resume point: Trakt rejects it as a pause. Send it through the history queue.
                        if (pendingPercent >= 100 && videoInfo.creditsStartMs >= 0) {
                            String account = videoInfo.resumeAccount != null
                                    ? videoInfo.resumeAccount : Trakt.playbackAccount(mPreferences);
                            if (PlaybackWatched.queueFinishedViewing(cr, videoInfo, account)) {
                                log.info("syncResumePointsToTrakt: db->trakt {}{} finished viewing healed",
                                        videoInfo.scraperTitle, videoInfo.isShow ? ", s" + videoInfo.scraperSeasonNr + "e" + videoInfo.scraperEpisodeNr : "");
                                queuedFinished = true;
                            }
                            continue;
                        }
                        // Skip upload if progress is below the minimum threshold: max(30s, 1%).
                        // This guards against accidental short plays that slipped through PlayerService
                        // (e.g. no duration available at stop time).
                        final float minPercent = videoInfo.duration > 0
                                ? Math.max(Trakt.RESUME_THRESHOLD_PERCENT, Trakt.RESUME_THRESHOLD_MS * 100.0f / videoInfo.duration)
                                : Trakt.RESUME_THRESHOLD_PERCENT;
                        if (pendingPercent < minPercent) {
                            if (log.isDebugEnabled()) log.debug("syncResumePointsToTrakt: db->trakt {}{} skipped, progress {}% below threshold {}% — clearing pending marker",
                                    videoInfo.scraperTitle, videoInfo.isShow ? ", s" + videoInfo.scraperSeasonNr + "e" + videoInfo.scraperEpisodeNr : "",
                                    pendingPercent, minPercent);
                            // Clear the pending marker so this row is not reconsidered on every sync.
                            ContentValues clearValues = new ContentValues();
                            clearValues.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, 0);
                            cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, clearValues,
                                    VideoStore.Video.VideoColumns._ID + " = " + videoInfo.id, null);
                            continue;
                        }
                        boolean send = true;

                        // Do not upload if the matching Trakt resume wins the timestamp-first conflict.
                        if (traktVideos != null) {
                            for (PlaybackResponse video : traktVideos) { // video is from trakt and videoInfo is from db
                                if (isSameTraktVideo(video, videoInfo) && remoteResumeWins(video, videoInfo)) {
                                    // A newer Trakt resume wins; do not overwrite it with local state.
                                    send = false;
                                    if (log.isDebugEnabled()) log.debug("syncResumePointsToTrakt: db->trakt {}{} not sent, Trakt resume wins the timestamp conflict", videoInfo.scraperTitle, videoInfo.isShow ? ", s" + videoInfo.scraperSeasonNr + "e" + videoInfo.scraperEpisodeNr : "");
                                    break;
                                }
                            }
                        }
                        
                        if (send) {
                            if (log.isDebugEnabled()) log.debug("syncResumePointsToTrakt: db->trakt {}{}", videoInfo.scraperTitle, (videoInfo.isShow ? ", s" + videoInfo.scraperSeasonNr + "e" + videoInfo.scraperEpisodeNr : ""));
                            boolean legacyWatch = videoInfo.creditsStartMs < 0
                                    && Trakt.shouldMarkAsSeen(pendingPercent);
                            if (videoInfo.resumeAccount != null
                                    && !videoInfo.resumeAccount.equals(Trakt.playbackAccount(mPreferences))) continue;
                            Trakt.Result result = legacyWatch ? mTrakt.markAs(Trakt.ACTION_SEEN, videoInfo)
                                    : mTrakt.postWatchingPause(videoInfo, pendingPercent);
                            if (result.status == Status.SUCCESS || result.status == Status.SUCCESS_ALREADY) {
                                acknowledgeResume(videoInfo, legacyWatch);
                            } else if (result.status == Trakt.Status.ERROR_NETWORK || result.status == Trakt.Status.ERROR_ACCOUNT_LOCKED) {
                                c1.close();
                                return result.status;
                            } else if (Trakt.isValidationError(result)) {
                                // Trakt will reject the same payload on every launch: keep the local
                                // resume point and stop retrying it.
                                log.warn("syncResumePointsToTrakt: db->trakt {} rejected by Trakt (422), not retried",
                                        videoInfo.scraperTitle);
                                // Clear the pending marker only: a rejected request must not mark the file seen.
                                acknowledgeResume(videoInfo, false);
                            }
                        }
                    }
                } while (c1.moveToNext());
            }
            c1.close();
        }
        if (queuedFinished) {
            // The playback queue already ran earlier in this sync; upload the new entries now.
            Trakt.Status queueStatus = uploadPlaybackWatches();
            if (queueStatus == Trakt.Status.ERROR_AUTH || queueStatus == Trakt.Status.ERROR_ACCOUNT_LOCKED) return queueStatus;
        }

        // save sync time
        PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit().putLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_PROGRESS, System.currentTimeMillis() / 1000L).apply();
        if (log.isDebugEnabled()) log.debug("syncResumePointsToTrakt complete");
        return Trakt.Status.SUCCESS;
    }

    private Trakt.Status uploadPlaybackWatches() {
        String account = Trakt.playbackAccount(mPreferences);
        return uploadPlaybackWatches(getContentResolver(), mTrakt, account);
    }

    static Status uploadPlaybackWatches(ContentResolver resolver, Trakt trakt, String account) {
        return uploadPlaybackWatches(resolver, trakt, account, false);
    }

    static Status uploadPlaybackWatches(ContentResolver resolver, Trakt trakt, String account, boolean manual) {
        if (account == null) return Status.SUCCESS;
        long now = System.currentTimeMillis() / 1000L;
        Status failure = Status.SUCCESS;
        try (Cursor c = resolver.query(PlaybackWatched.PENDING,
                new String[]{"session", "tmdb_id", "episode", "watched_at", "attempted"},
                manual ? "account=?" : "account=? AND retry_after<=?",
                manual ? new String[]{account} : new String[]{account, Long.toString(now)}, "watched_at, session")) {
            while (c != null && c.moveToNext()) {
                String[] key = {c.getString(0), account};
                VideoDbInfo item = new VideoDbInfo();
                item.isScraped = true;
                item.isShow = c.getInt(2) != 0;
                item.lastTimePlayed = c.getLong(3);
                if (item.isShow) item.scraperEpisodeId = c.getString(1);
                else item.scraperMovieId = c.getString(1);
                Status status = uploadPlaybackWatch(resolver, trakt, item, key, c.getInt(4));
                if (status == Status.ERROR_AUTH || status == Status.ERROR_ACCOUNT_LOCKED) return status;
                if (status == Status.SUCCESS) {
                    resolver.delete(PlaybackWatched.PENDING, "session=? AND account=?", key);
                } else {
                    ContentValues delay = new ContentValues();
                    delay.put("retry_after", now + 600);
                    resolver.update(PlaybackWatched.PENDING, delay, "session=? AND account=?", key);
                    log.warn("Playback history for TMDb {} deferred after {}", c.getString(1), status);
                    failure = status;
                }
            }
        }
        return failure;
    }

    // Phase 1 can mean the history POST succeeded but its response was lost.
    // Phase 2 retries only progress cleanup, including after process death.
    private static Status uploadPlaybackWatch(ContentResolver resolver, Trakt trakt, VideoDbInfo item,
                                               String[] key, int phase) {
        if (phase < 2) {
            Status history = phase == 1 ? trakt.findPlaybackWatch(item).status : Status.SUCCESS;
            if (history == Status.SUCCESS) {
                if (!setWatchPhase(resolver, key, 1)) return Status.SUCCESS;
                history = trakt.postPlaybackWatch(item).status;
            }
            if (history != Status.SUCCESS && history != Status.SUCCESS_ALREADY) return history;
            if (!setWatchPhase(resolver, key, 2)) return Status.SUCCESS;
        }
        return trakt.clearWatchedPlayback(item);
    }

    private static boolean setWatchPhase(ContentResolver resolver, String[] key, int phase) {
        ContentValues values = new ContentValues();
        values.put("attempted", phase);
        return resolver.update(PlaybackWatched.PENDING, values, "session=? AND account=?", key) != 0;
    }

    private boolean isCurrentPause(VideoDbInfo sent) {
        VideoDbInfo current = VideoDbInfo.fromId(getContentResolver(), sent.id);
        return current != null && current.watchRevision == sent.watchRevision
                && Objects.equals(current.watchSession, sent.watchSession)
                && Objects.equals(current.resumeAccount, sent.resumeAccount)
                && current.traktResume == sent.traktResume;
    }

    private void acknowledgeResume(VideoDbInfo info, boolean legacyWatch) {
        if (info.traktResume >= 0) return;
        ContentValues values = new ContentValues();
        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, -info.traktResume);
        if (legacyWatch) values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        getContentResolver().update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                "_id=? AND Archos_traktResume=? AND watch_revision=? AND Archos_lastTimePlayed=?",
                new String[]{Long.toString(info.id), Integer.toString(info.traktResume),
                        Long.toString(info.watchRevision), Long.toString(info.lastTimePlayed)});
    }

    // Import timestamped history separately from percentage-based resume records.
    private Trakt.Status syncWatchedStatusToDb(java.util.List<HistoryEntry> traktWatched) {
        if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb start (using pre-fetched data)");
        final ContentResolver cr = getContentResolver();
        
        if (traktWatched != null && !traktWatched.isEmpty()) {
            String whereR;
            for (HistoryEntry video : traktWatched){
                if (video.movie != null) { // it is a movie
                    if (video.movie.ids == null || video.movie.ids.tmdb == null) continue;
                    whereR = VideoStore.Video.VideoColumns._ID+" IN ("+
                            "SELECT video_id FROM movie where " + VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID + "= " + video.movie.ids.tmdb+")";
                } else { // it is an episode
                    if (video.episode == null || video.episode.ids == null || video.episode.ids.tmdb == null) continue;
                    whereR = VideoStore.Video.VideoColumns._ID+" IN ("+
                            "SELECT video_id FROM episode where " + VideoStore.Video.VideoColumns.SCRAPER_E_ONLINE_ID + "= " + video.episode.ids.tmdb+")";
                }
                Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, SYNC_PROGRESS_PROJECTION, whereR, null, null);
                if (c != null) {
                    if (c.getCount() > 0) {
                        final int idIdx = c.getColumnIndex(BaseColumns._ID);
                        while (c.moveToNext()) {
                            int id = c.getInt(idIdx);
                            VideoDbInfo i = VideoDbInfo.fromId(cr, id);
                            // i is the video from db and video is the video from trakt
                            if (i != null) {
                                long lastWatched = 1; // 1st second of 1970 by default
                                OffsetDateTime lastWatchedOffsetDateTime = video.watched_at;
                                String lastPlayedDateString = "1";
                                if (lastWatchedOffsetDateTime != null) {
                                    lastWatched = lastWatchedOffsetDateTime.toEpochSecond();
                                    lastPlayedDateString = LocalDateTime.ofEpochSecond(lastWatched, 0, ZoneOffset.UTC).toString();
                                }
                                if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb: trakt->db {}{} db traktResume= {}%, traktSeen={}, resume={}, lastTimePlayed={}; trakt lastTimePlayed={}, lastWatched={}",
                                        i.scraperTitle, i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : "", i.traktResume, i.traktSeen, i.resume, i.lastTimePlayed, lastWatched, lastPlayedDateString);
                                // Conflict resolution: handle multi-device scenarios per specification
                                ContentValues values = new ContentValues();
                                if (i.watchRevision > 0 && lastWatched <= i.watchRevision / 1000L) continue;
                                if (i.lastTimePlayed < lastWatched) {
                                    // Video was completed on another device more recently
                                    // This implements Rule 3: Videos marked as watched on any device must disappear from "Recently Played" on all devices
                                    if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb: trakt->db {} completed on another device, updating local state to hide from Recently Played", 
                                              i.scraperTitle + (i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : ""));
                                    values.put(VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED, lastWatched);
                                    values.putAll(PlaybackWatched.explicitHistory(true));
                                    values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, 99);
                                } else {
                                    // Device was played more recently, just mark as seen on Trakt to prevent re-sync
                                    // Keep existing resume and timestamp - don't override newer local data
                                    if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb: trakt->db {} marked as watched on Trakt but played more recently on device, keeping device state", 
                                              i.scraperTitle + (i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : ""));
                                    values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 1); // Mark as seen to prevent re-sync
                                    // Don't change ARCHOS_LAST_TIME_PLAYED, BOOKMARK, or ARCHOS_TRAKT_RESUME
                                }
                                updateFromRemote(cr, i, values);
                            }
                        }
                    }
                    c.close();
                } else {
                    if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb: trakt->db cursor null!");
                }
            }
        }
        if (log.isDebugEnabled()) log.debug("syncWatchedStatusToDb complete (pre-fetched)");
        
        // Save sync time to prevent re-downloading same data
        PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit().putLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_WATCHED, System.currentTimeMillis() / 1000L).apply();
        
        return Trakt.Status.SUCCESS;
    }



    // Apply remote playback positions using the matching local file's boundary.
    private Trakt.Status syncResumePointsToDb(java.util.List<PlaybackResponse> traktVideos) {
        if (log.isDebugEnabled()) log.debug("syncResumePointsToDb start (using pre-fetched data)");
        final ContentResolver cr = getContentResolver();
        
        if (traktVideos != null && !traktVideos.isEmpty()) {
            String whereR;
            for (PlaybackResponse video : traktVideos){
                if (video.movie != null) { // it is a movie
                    if (video.movie.ids == null || video.movie.ids.tmdb == null) continue;
                    whereR = VideoStore.Video.VideoColumns._ID+" IN ("+
                            "SELECT video_id FROM movie where " + VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID + "= " + video.movie.ids.tmdb+")";
                } else { // it is an episode
                    if (video.episode == null || video.episode.ids == null || video.episode.ids.tmdb == null) continue;
                    whereR = VideoStore.Video.VideoColumns._ID+" IN ("+
                            "SELECT video_id FROM episode where " + VideoStore.Video.VideoColumns.SCRAPER_E_ONLINE_ID + "= " + video.episode.ids.tmdb+")";
                }
                Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, SYNC_PROGRESS_PROJECTION, whereR, null, null);
                if (c != null) {
                    if (c.getCount() > 0) {
                        final int idIdx = c.getColumnIndex(BaseColumns._ID);
                        while (c.moveToNext()) {
                            int id = c.getInt(idIdx);
                            VideoDbInfo i = VideoDbInfo.fromId(cr, id);
                            // i is the video from db and video is the video from trakt
                            if (i != null && video.progress != null) {
                                int newResumePercent = (int) Math.round(video.progress);
                                int newResume = (int) (video.progress/100.0*i.duration);
                                long lastWatched = 1; // 1st second of 1970 by default
                                OffsetDateTime lastWatchedOffsetDateTime = video.paused_at;
                                String lastPlayedDateString = "1";
                                if (lastWatchedOffsetDateTime != null) {
                                    lastWatched = lastWatchedOffsetDateTime.toEpochSecond();
                                    lastPlayedDateString = LocalDateTime.ofEpochSecond(lastWatched, 0, ZoneOffset.UTC).toString();
                                }
                                if (log.isDebugEnabled()) log.debug("syncResumePointsToDb: trakt->db {}{} db traktResume={}%, traktSeen={}, resume={}, lastTimePlayed={}; trakt resume={}%, resume {}, lastTimePlayed {}, lastWatched={}",
                                        i.scraperTitle, i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : "", i.traktResume, i.traktSeen, i.resume, i.lastTimePlayed, newResumePercent, newResume, lastWatched, lastPlayedDateString);
                                if (i.duration <= 0 && newResumePercent > 0) {
                                    // Duration is unknown: we cannot compute a valid local bookmark from the Trakt percentage.
                                    // Skip entirely to avoid writing BOOKMARK=0 or updating ARCHOS_LAST_TIME_PLAYED, which would
                                    // cause the item to appear in Recently Played at position 0ms.
                                    // A later sync after the file is scanned will convert the Trakt percentage correctly.
                                    log.info("syncResumePointsToDb: trakt->db skipping {}{} because local duration is unknown ({}ms), will retry after file is scanned", i.scraperTitle, i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : "", i.duration);
                                    mSyncSkippedNoDuration++;
                                    continue;
                                }
                                boolean toConsider = false;
                                ContentValues values = new ContentValues();
                                if (shouldUpdateLastPlayed(video, i, lastWatched, newResumePercent)) {
                                    if (log.isDebugEnabled()) log.debug("syncResumePointsToDb: trakt->db updating timestamp to most recent playback time {}", lastPlayedDateString);
                                    toConsider = true;
                                    values.put(VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED, lastWatched);
                                }
                                if (shouldImportRemoteResume(video, i, newResumePercent, newResume)) {
                                    if (log.isDebugEnabled()) log.debug("syncResumePointsToDb: trakt->db Trakt resume {}% wins the timestamp conflict for {}{}", newResumePercent, i.scraperTitle, i.isShow ? "-s" + i.scraperSeasonNr + "e" + i.scraperEpisodeNr : "");
                                    toConsider = true;
                                    values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, newResumePercent);
                                    values.put(VideoStore.Video.VideoColumns.BOOKMARK, newResume);
                                    if (PlaybackWatched.reached(newResume, i.duration, i.creditsStartMs, false)) {
                                        if (i.creditsStartMs < 0) {
                                            values.put(VideoStore.Video.VideoColumns.BOOKMARK, -2);
                                            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, 99);
                                        }
                                        values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 1); // mark as seen to match watched status
                                    }
                                }
                                if (toConsider) {
                                    updateFromRemote(cr, i, values);
                                }
                            }
                        }
                    }
                    c.close();
                } else {
                    if (log.isDebugEnabled()) log.debug("syncResumePointsToDb: trakt->db cursor null!");
                }
            }
        }
        if (log.isDebugEnabled()) log.debug("syncResumePointsToDb complete (pre-fetched)");
        
        return Trakt.Status.SUCCESS;
    }



    static void updateFromRemote(ContentResolver resolver, VideoDbInfo original, ContentValues values) {
        // Selection arguments are strings; COALESCE has no column affinity to convert them.
        resolver.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                "_id=? AND watch_revision=? AND COALESCE(Archos_lastTimePlayed,0)=CAST(? AS INTEGER)"
                        + " AND COALESCE(bookmark,0)=CAST(? AS INTEGER)"
                        + " AND COALESCE(Archos_traktSeen,0)=CAST(? AS INTEGER)"
                        + " AND COALESCE(Archos_traktResume,0)=CAST(? AS INTEGER)",
                new String[]{Long.toString(original.id), Long.toString(original.watchRevision),
                        Long.toString(original.lastTimePlayed), Integer.toString(original.resume),
                        Integer.toString(original.traktSeen), Integer.toString(original.traktResume)});
    }

    private static void importLibraryMark(ContentResolver cr, String library, String selection) {
        boolean watched = Trakt.LIBRARY_WATCHED.equals(library);
        String filter = watched ? " AND COALESCE(Archos_traktSeen, 0) = 0"
                + " AND (watch_revision = 0 OR bookmark IS NOT -1)" : "";
        cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, getValuesMarkAs(library, true),
                selection + filter + (watched ? " AND (credits_start_ms < 0 OR COALESCE(bookmark,0) <= 0)" : ""), null);
        if (watched) {
            ContentValues values = new ContentValues();
            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, 1);
            cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values,
                    selection + filter + " AND credits_start_ms >= 0 AND bookmark > 0", null);
        }
    }

    @SuppressWarnings("unchecked")
    private Trakt.Status syncMoviesToDb(String library) {
        if (log.isDebugEnabled()) log.debug("syncMoviesToDb: library={}", library);
        final ContentResolver cr = getContentResolver();

        Trakt.Result result = mTrakt.getAllMovies(library, true);
        if (result.status == Trakt.Status.ERROR_NETWORK)
            return Trakt.Status.ERROR_NETWORK;
        if (result.status == Trakt.Status.SUCCESS &&
                result.objType == Trakt.Result.ObjectType.MOVIES) {
            java.util.List<BaseMovie> movies = (java.util.List<BaseMovie>) result.obj;
            if (log.isDebugEnabled()) log.debug("syncMoviesToDb: found {} movies to sync", movies.size());
            if (movies != null && !movies.isEmpty()) {
                InBuilder inBuilder = new InBuilder(VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID);
                for (BaseMovie movie : movies){
                    if (movie != null && movie.movie != null && movie.movie.ids != null && movie.movie.ids.tmdb != null) {
                        inBuilder.addParam(movie.movie.ids.tmdb);
                        if (log.isTraceEnabled()) log.trace("syncMoviesToDb: marking {}", movie.movie.title);
                    } else {
                        if (log.isDebugEnabled()) log.debug("syncMoviesToDb: skipping movie with null entry or tmdb id");
                    }
                }
                final String inSelection = inBuilder.get();
                if (inSelection != null) {
                    final String selection = "_id IN ("+
                            "SELECT video_id FROM movie WHERE " + inSelection + ")";
                    importLibraryMark(cr, library, selection);
                }
            }
        }
        return Trakt.Status.SUCCESS;
    }

    @SuppressWarnings("unchecked")
    private Trakt.Status syncShowsToDb(String library) {
        if (log.isDebugEnabled()) log.debug("syncShowsToDb: library={}", library);
        final ContentResolver cr = getContentResolver();
        Trakt.Result result = mTrakt.getAllShows(library);
        if (result.status == Trakt.Status.ERROR_NETWORK)
            return Trakt.Status.ERROR_NETWORK;
        if (result.status == Trakt.Status.SUCCESS &&
                result.objType == Trakt.Result.ObjectType.SHOWS_PER_SEASON) {
            java.util.List<BaseShow> shows = (java.util.List<BaseShow> ) result.obj;
            if (log.isDebugEnabled()) log.debug("syncShowsToDb: found {} shows to sync", shows.size());
            if (!shows.isEmpty()) {
                for (BaseShow show : shows) {
                    if (show.show == null || show.show.ids == null || show.show.ids.tmdb == null) {
                        if (log.isDebugEnabled()) log.debug("syncShowsToDb: skipping show with null tmdb id");
                        continue;
                    }
                    if (show.seasons == null) continue;
                    for (BaseSeason season : show.seasons) {
                        InBuilder inBuilder = new InBuilder("number_episode");
                        if (season.episodes == null) continue;
                        for (BaseEpisode episode : season.episodes) {
                            if (show.show.title != null && season.number != null && episode.number != null) {
                                if (log.isTraceEnabled()) log.trace("syncShowsToDb: marking {} s{}e{}", show.show.title, season.number, episode.number);
                                inBuilder.addParam(episode.number);
                            }
                        }
                        final String inSelection = inBuilder.get();
                        if (inSelection != null && season.number != null) {
                            final String selection = "_id IN ("+
                                    "SELECT video_id FROM episode where season_episode = " + season.number +
                                    " AND " + inSelection +
                                    " AND show_episode IN (SELECT _id FROM show WHERE s_online_id = " + show.show.ids.tmdb +"))";
                            importLibraryMark(cr, library, selection);
                        }
                    }
                }
            }
        }
        return Trakt.Status.SUCCESS;
    }

    private Trakt.Status syncMoviesToTrakt(String library, boolean toMark) {
        final ContentResolver cr = getContentResolver();
        final String action = Trakt.getAction(library, toMark);
        Trakt.resetLastPushedWatchedTime();

        Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                MOVIE_ONLINE_ID_PROJECTION,
                getVideoToMarkSelection(library, com.archos.mediascraper.BaseTags.MOVIE, toMark)
                        + " AND (Archos_lastTimePlayed > ? OR watch_revision > 0)",
                new String[]{String.valueOf(Trakt.getLastTimeWatchedSync(mPreferences) + 1)},
                null);
                if (c != null) {
                    if (c.getCount() > 0) {
                        final int mOnlineIdIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID);
                        final int lastPlayedIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED);
                        final int idIdx = c.getColumnIndex(BaseColumns._ID);

                TraktAPI.MovieListParam param = new TraktAPI.MovieListParam();
                ArrayList<TraktAPI.Movie> movieList = new ArrayList<TraktAPI.Movie>();

                InBuilder inBuilder = new InBuilder(VideoStore.Video.VideoColumns._ID);

                while (c.moveToNext()) {
                    final String mOnlineId = c.getString(mOnlineIdIdx);
                    final long lastTimePlayed = c.getLong(lastPlayedIdx);
                    final int id = c.getInt(idIdx);
                    if (mOnlineId != null) {
                        TraktAPI.Movie movie = new TraktAPI.Movie();
                        movie.tmdb_id = mOnlineId;
                        movie.last_played = Trakt.getDateFormat(lastTimePlayed);
                        movieList.add(movie);
                        inBuilder.addParam(id);
                        Trakt.updateLastPushedWatchedTime(lastTimePlayed);
                    }
                }
                if (!movieList.isEmpty()) {
                    param.movies = new TraktAPI.Movie[movieList.size()];
                    param.movies = movieList.toArray(param.movies);
                    ArrayList<SyncMovie> eps = new ArrayList<SyncMovie>();
                    for (TraktAPI.Movie m : param.movies){
                        SyncMovie se = new SyncMovie();
                        MovieIds ids = new MovieIds();
                        ids.tmdb =  Integer.valueOf(m.tmdb_id);
                        se.id(ids);
                        if (toMark && library.equals(Trakt.LIBRARY_WATCHED) && m.last_played != null) {
                            // Preserve original watch date instead of "today"
                            se.watchedAt(OffsetDateTime.parse(m.last_played));
                        }
                        eps.add(se);
                    }
                    SyncItems si = new SyncItems();
                    si.movies(eps);

                    Trakt.Result result = mTrakt.markAs(action,si, false);
                    if (result.status == Trakt.Status.ERROR_NETWORK) {
                        c.close();
                        return Trakt.Status.ERROR_NETWORK;
                    }
                    if (result.status == Trakt.Status.SUCCESS ||
                            result.status == Trakt.Status.SUCCESS_ALREADY) {
                        String selection = inBuilder.get();
                        if (selection != null)
                            cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                                    getValuesMarkAs(library, toMark), selection + " AND " +
                                            getVideoToMarkSelection(library, BaseTags.MOVIE, toMark), null);
                    }
                }
            }
            c.close();
        }
        return Trakt.Status.SUCCESS;
    }

    private Trakt.Status syncShowsToTrakt(String library, boolean toMark) {
        final ContentResolver cr = getContentResolver();
        Trakt.resetLastPushedWatchedTime();

        Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                SHOW_ONLINE_ID_PROJECTION,
                getVideoToMarkSelection(library, com.archos.mediascraper.BaseTags.TV_SHOW, toMark)
                        + " AND (Archos_lastTimePlayed > ? OR watch_revision > 0)",
                new String[]{String.valueOf(Trakt.getLastTimeWatchedSync(mPreferences) + 1)},
                VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID);
        if (c != null) {
            if (c.getCount() > 0) {
                final int sOnlineIdIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID);
                final int eSeasonNrIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.SCRAPER_E_SEASON);
                final int eEpisodeNrIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.SCRAPER_E_EPISODE);
                final int lastPlayedIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED);
                final int tmdbIdx = c.getColumnIndex(VideoStore.Video.VideoColumns.SCRAPER_E_ONLINE_ID);
                final int idIdx = c.getColumnIndex(BaseColumns._ID);

                TraktAPI.EpisodeListParam param = new TraktAPI.EpisodeListParam();
                ArrayList<TraktAPI.Episode> episodeList = new ArrayList<TraktAPI.Episode>();

                String sOnlineIdPrev = null;
                InBuilder inBuilder = null;
                while (c.moveToNext()) {
                    final String sOnlineId = c.getString(sOnlineIdIdx);
                    final int eSeasonNr = c.getInt(eSeasonNrIdx);
                    final int eEpisodeNr = c.getInt(eEpisodeNrIdx);
                    final String tmdbId = c.getString(tmdbIdx);
                    final long lastTimePlayed = c.getLong(lastPlayedIdx);
                    final int id = c.getInt(idIdx);

                    if (sOnlineId != null && eSeasonNr >= 0 && eEpisodeNr >= 0 && tmdbId != null) {
                        if (sOnlineIdPrev == null || !sOnlineIdPrev.equals(sOnlineId)) {
                            Trakt.Status status = syncFlushEpisodeList(library, param, episodeList, cr, inBuilder != null ? inBuilder.get() : null, toMark);
                            if (status == Trakt.Status.ERROR_NETWORK) {
                                c.close();
                                return status;
                            }
                            episodeList.clear();
                            param.tmdb_id = sOnlineId;
                            sOnlineIdPrev = sOnlineId;
                            inBuilder = new InBuilder(VideoStore.Video.VideoColumns._ID);
                        }

                        TraktAPI.Episode episode = new TraktAPI.Episode();

                        episode.season = eSeasonNr;
                        episode.episode = eEpisodeNr;
                        episode.tmdb = Integer.valueOf(tmdbId);
                        episode.last_played = Trakt.getDateFormat(lastTimePlayed);
                        episodeList.add(episode);
                        inBuilder.addParam(id);
                        Trakt.updateLastPushedWatchedTime(lastTimePlayed);
                    }
                }
                Trakt.Status status = syncFlushEpisodeList(library, param, episodeList, cr, inBuilder != null ? inBuilder.get() : null, toMark);
                if (status == Trakt.Status.ERROR_NETWORK) {
                    c.close();
                    return status;
                }
            }
            c.close();
        }
        return Trakt.Status.SUCCESS;
    }

    private static long getCurrentTraktTime() {
        return (System.currentTimeMillis() / 1000) + TRAKT_SYNC_DELAY; // add a delay in case trakt date is earlier than us.
    }

    // similar usage to simplify:
    // VideoUtils.getLastTimeVideoPlayedUtc()
    // VideoUtils.getLastTimeVideoScrapedUtc()
    // Trakt.getLastTimeMovieWatched(mPreferences)
    // Trakt.getLastTimeShowWatched(mPreferences)
    // PREFERENCE_TRAKT_LAST_TIME_SYNC_LIST PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_LIST
    // PREFERENCE_TRAKT_LAST_TIME_SYNC_PROGRESS PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS
    // PREFERENCE_TRAKT_LAST_TIME_SYNC_WATCHED PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_WATCHED
    //PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit().putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_TIME_CHECKED_UTC, System.currentTimeMillis() / 1000L).apply();

    // Design we need to capture the following scenarios with device 1 and 2 with remote network shares A and B
    // - D1 is out of date with NSA syncs on trakt, refresh NSA revealing new video files -> cannot resync on trakt since last sync because could miss resume points/watched status on the new video files -> need to sync last TRAKT_HISTORY backlog

    // design rules:
    // - only watched status is synced to trakt, not resume points because we do not want to show resume points from other devices
    // - trakt resume point is proposed when playing a video and checked at this time (TO BE VERIFIED)
    // - on multiple devices: e.g. one in the living room and one in the bedroom, if you have children binwatching cartoons you do not want to see the resume points of the other parent bedroom device. Conversely, you do not want to expose bedroom gore show to children in the living room. This means no sync of recently played resume points to fully sync devices.

    // limitations:
    // - cannot use VideoUtils.getLastTimeVideoScrapedUtc() since there could be multiple indexed folders and could have refreshed only one folder and the timestamp does not account for all indexed folders

    // improvements:
    // - VideoUtils.getLastTimeVideoScrapedUtc() < PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS -> can I do a delta time sync? -> answer is NO! (cf. limitations section)
    // - lastActivity.all.toEpochSecond() < PREFERENCE_TRAKT_LAST_TIME_SYNC_WATCHED do nothing (already the case) -> already done in the code

    // TODO verify resume checked when playing a video or network resume time (thus no sync on trakt)
    // TODO check if I need to sync with delta time (if there is really a use case) cf. improvements
    // TODO check the sync calls and getFlagsFromTraktLastActivity

    private int getFlagsFromTraktLastActivity(Trakt.Result result, long movieTime, long showTime) {
        int flag = 0;
        if (log.isDebugEnabled()) log.debug("getFlagsFromTraktLastActivity: getLastActivity input is flag={}, movieTime={}, showTime={}", flag, movieTime, showTime);
        if (result != null && result.status == Trakt.Status.SUCCESS &&
                result.objType == Trakt.Result.ObjectType.LAST_ACTIVITY) {
            LastActivities2 lastActivity = (LastActivities2) result.obj;
            if (log.isDebugEnabled()) log.debug("lastActivity: movie: {} vs {}", lastActivity.movies.watched_at.toEpochSecond(), movieTime);
            if (lastActivity.movies.watched_at.toEpochSecond()> movieTime) { // new fully watched videos more recent than last sync movies
                if (log.isDebugEnabled()) log.debug("getFlagsFromTraktLastActivity: new activity watched on movies on trakt side detected");
                flag |= FLAG_SYNC_TO_DB_WATCHED | FLAG_SYNC_MOVIES; // need to sync watched states and movies
            }
            if (log.isDebugEnabled()) log.debug("lastActivity: show: {} vs {}", lastActivity.episodes.watched_at.toEpochSecond(), showTime);
            if (lastActivity.episodes.watched_at.toEpochSecond()>showTime) { // new fully watched videos more recent than last sync shows
                if (log.isDebugEnabled()) log.debug("getFlagsFromTraktLastActivity: new activity watched on shows on trakt side detected");
                flag |= FLAG_SYNC_TO_DB_WATCHED | FLAG_SYNC_SHOWS; // need to sync watched states and shows
            }

            // Compare resume activity to the resume download watermark, not watched-state watermarks.
            long lastProgressSyncUtcSeconds = mPreferences.getLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS, 1);
            if (lastActivity.movies.paused_at.toEpochSecond() > lastProgressSyncUtcSeconds ||
                    lastActivity.episodes.paused_at.toEpochSecond() > lastProgressSyncUtcSeconds) { // new resume points more recent than last sync
                if (log.isDebugEnabled()) log.debug("getFlagsFromTraktLastActivity: new activity on progress on trakt side detected either for movie or show");
                flag |= FLAG_SYNC_PROGRESS; // need to sync resume points
            }
            // save last time in preference - discriminate between watched and paused_at (resume points)
            SharedPreferences.Editor editor = PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit();
            editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY, lastActivity.all.toEpochSecond());

            // Movies: watched and paused timestamps
            if (lastActivity.movies.watched_at != null) {
                editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_MOVIE_WATCHED, lastActivity.movies.watched_at.toEpochSecond());
            }
            if (lastActivity.movies.paused_at != null) {
                editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_MOVIE_PAUSED, lastActivity.movies.paused_at.toEpochSecond());
            }
            editor.putLong(PREFERENCE_TRACK_LAST_ACTIVITY_MOVIE, lastActivity.movies.watched_at.toEpochSecond());

            // Episodes: watched and paused timestamps
            if (lastActivity.episodes.watched_at != null) {
                editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE_WATCHED, lastActivity.episodes.watched_at.toEpochSecond());
            }
            if (lastActivity.episodes.paused_at != null) {
                editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE_PAUSED, lastActivity.episodes.paused_at.toEpochSecond());
            }
            editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_EPISODE, lastActivity.episodes.watched_at.toEpochSecond());

            //editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_LIST, lastActivity.lists.updated_at.toEpochSecond());
            editor.putLong(PREFERENCE_TRAKT_LAST_ACTIVITY_TIME_CHECKED_UTC, System.currentTimeMillis() / 1000L);
            editor.apply();
        }
        return flag;
    }

    private int getFlagsFromTraktLastActivity(Trakt.Result result) {
        return getFlagsFromTraktLastActivity(result,
                Trakt.getLastTimeMovieWatched(mPreferences),
                Trakt.getLastTimeShowWatched(mPreferences));
    }

    private Trakt.Result handleSyncStatus(Status status, int flag, String details) {
        return handleSyncStatus(status, flag, details, false);
    }

    private Trakt.Result handleSyncStatus(Status status, int flag, String details, boolean manual) {
        switch (status) {
            case ERROR_NETWORK:
                if (!manual) Trakt.setFlagSyncPreference(mPreferences, flag);
                String errorMessage = getString(R.string.trakt_toast_syncing_error);
                //try to be more precise
                if(details!=null)
                    errorMessage +=" "+details;
                if (log.isDebugEnabled()) showToast(errorMessage);
                log.warn(errorMessage);
                mPreferences.edit().putInt(PREFERENCE_TRAKT_LAST_SYNC_STATUS, SYNC_STATUS_ERROR_NETWORK).apply();
                break;
            case ERROR_ACCOUNT_LOCKED:
                // Disable Trakt and clear authentication tokens
                Trakt.disableTraktOnAccountLock(this, mPreferences);
                // Show toast notification to user
                String accountLockedMessage = getString(R.string.trakt_toast_account_locked);
                showToast(accountLockedMessage);
                log.error(accountLockedMessage);
                // Don't set flag for retry since account is locked
                mPreferences.edit().putInt(PREFERENCE_TRAKT_LAST_SYNC_STATUS, SYNC_STATUS_ERROR_ACCOUNT_LOCKED).apply();
                break;
            case ERROR_AUTH:
                log.warn("Trakt sync aborted due to authentication failure: {}", details);
                // Don't set flag for retry since auth is failed
                if (!manual) Trakt.setFlagSyncPreference(mPreferences, 0);
                mPreferences.edit().putInt(PREFERENCE_TRAKT_LAST_SYNC_STATUS, SYNC_STATUS_ERROR_AUTH).apply();
                break;
            case ERROR:
                mPreferences.edit().putInt(PREFERENCE_TRAKT_LAST_SYNC_STATUS, SYNC_STATUS_ERROR).apply();
                if (!manual) Trakt.setFlagSyncPreference(mPreferences, 0);
                break;
            case SUCCESS:
                if ((flag & FLAG_SYNC_TO_TRAKT_WATCHED) != 0 || (flag & FLAG_SYNC_TO_DB_WATCHED) != 0) {
                    final long time = getCurrentTraktTime();
                    if ((flag & FLAG_SYNC_MOVIES) != 0)
                        Trakt.setLastTimeMovieWatched(mPreferences, time);
                    if ((flag & FLAG_SYNC_SHOWS) != 0)
                        Trakt.setLastTimeShowWatched(mPreferences, time);
                }
                mPreferences.edit()
                        .putInt(PREFERENCE_TRAKT_LAST_SYNC_STATUS, SYNC_STATUS_SUCCESS)
                        .putLong(PREFERENCE_TRAKT_LAST_SYNC, System.currentTimeMillis() / 1000L)
                        .putInt(PREFERENCE_TRAKT_SKIPPED_NO_DURATION, mSyncSkippedNoDuration)
                        .apply();
            default:
                if (!manual) Trakt.setFlagSyncPreference(mPreferences, 0);
        }
        return Trakt.Result.get(status);
    }

    private Trakt.Result manualSync(boolean upload, String account) {
        if (account == null || !account.equals(Trakt.playbackAccount(mPreferences))) return Trakt.Result.get(Status.ERROR_AUTH);
        TraktManualSync transfer = new TraktManualSync(getContentResolver(), mPreferences, mTrakt, account);
        Status status = mNetworkState.isConnected() ? transfer.run(upload) : Status.ERROR_NETWORK;
        if (!account.equals(Trakt.playbackAccount(mPreferences))) return Trakt.Result.get(Status.ERROR_AUTH);
        mSyncSkippedNoDuration = transfer.skippedDuration;
        return handleSyncStatus(status, 0, upload ? "force re-upload" : "force re-import", true);
    }

    private Trakt.Result sync(int flag) {
        /*
         *  XXX hmm instead of a simple 0/1 flag, you could also take something like current time
         *  in ms and after the update set everything back to 0 where value < time. that would kill flags
         *  for items removed from trakt
         */

        mSyncSkippedNoDuration = 0;
        if (log.isDebugEnabled()) log.debug("sync with flag={}", flag);
        /*
        if ((flag & FLAG_SYNC_NOW) != 0)
            removeListener();
         */
        // When the network listener is registered we still want to allow sync.
        // Only block when explicitly waiting or offline.
        if (mWaitBeforeSync || !mNetworkState.isConnected())
            return handleSyncStatus(Trakt.Status.ERROR_NETWORK, flag, null);

        if (flag == FLAG_SYNC_AUTO) {
            // AUTO sync should also include any pending retry flags
            flag |= Trakt.getFlagSyncPreference(mPreferences);
        } else if (flag == 0) {
            // If no flag provided, reuse any pending sync flags from preferences (e.g. retry after network errors)
            flag = Trakt.getFlagSyncPreference(mPreferences);
        }

        // Disable collection sync (to avoid hitting Trakt library limits)
        flag &= ~FLAG_SYNC_TO_DB_COLLECTION;
        flag &= ~FLAG_SYNC_TO_TRAKT_COLLECTION;

        Trakt.Status playbackStatus = uploadPlaybackWatches();
        if (playbackStatus == Status.ERROR_AUTH || playbackStatus == Status.ERROR_ACCOUNT_LOCKED)
            return handleSyncStatus(playbackStatus, flag, "uploadPlaybackWatches");

        long movieTime = Trakt.getLastTimeMovieWatched(mPreferences);
        long showTime = Trakt.getLastTimeShowWatched(mPreferences);

        if (log.isDebugEnabled()) log.debug("sync: last sync time is movieTime={}, showTime={}", movieTime, showTime);

        final boolean isFirstSync = showTime == 0 && movieTime == 0 && !Trakt.isFirstSyncDone(mPreferences);
        if (isFirstSync) {
            if (log.isDebugEnabled()) log.debug("sync: first time syncing: full sync");
            flag |= FLAG_SYNC_FULL;
        }

        if ((flag & FLAG_SYNC_LAST_ACTIVITY_VETO) == 0 && (flag & FLAG_SYNC_TO_DB_WATCHED) == 0) {
            // if we don't sync from trakt to db, get last activity to check if we have to.
            if (log.isDebugEnabled()) log.debug("get lastactivity");

            Trakt.Result result = mTrakt.getLastActivity();
            if (result.status == Trakt.Status.ERROR_NETWORK || result.status == Trakt.Status.ERROR_ACCOUNT_LOCKED || result.status == Trakt.Status.ERROR_AUTH)
                return handleSyncStatus(result.status, flag, "lastActivities");
            flag |= getFlagsFromTraktLastActivity(result, movieTime, showTime);
        }
        /*
            Last activity will be used to know if we have something to sync FROM trakt to DB, not from DB to trakt
        */
        if (!Trakt.getSyncCollection(mPreferences)) {
            flag &= ~FLAG_SYNC_TO_DB_COLLECTION;
            flag &= ~FLAG_SYNC_TO_TRAKT_COLLECTION;
        }

        String libraries[] = null;

        if ((flag & FLAG_SYNC_TO_TRAKT_WATCHED) != 0 && (flag & FLAG_SYNC_TO_TRAKT_COLLECTION) != 0)
            libraries = Trakt.LIBRARIES;
        else
            libraries = new String[] {(flag & FLAG_SYNC_TO_TRAKT_COLLECTION) != 0 ?
                    Trakt.LIBRARY_COLLECTION : Trakt.LIBRARY_WATCHED};

        if (libraries != null) {
            for (String library : libraries) {
                if (Trakt.getAction(library) == null)
                    continue;
                // for markAs and unMarkAs
                for (boolean toMark : new boolean[]{ true, false } ) {
                    long maxPushedTime = -1;
                    if (log.isDebugEnabled()) log.debug("syncing movies({}) {} from DB to trakt.tv", toMark, library);
                    Trakt.Status status = syncMoviesToTrakt(library, toMark);
                    if (status == Trakt.Status.ERROR_NETWORK || status == Trakt.Status.ERROR_ACCOUNT_LOCKED || status == Trakt.Status.ERROR_AUTH)
                        return handleSyncStatus(status, flag, "syncMoviesToTrakt");
                    maxPushedTime = Math.max(maxPushedTime, Trakt.getLastPushedWatchedTime());
                    if (log.isDebugEnabled()) log.debug("syncing shows({}) {} from DB to trakt.tv", toMark, library);
                    status = syncShowsToTrakt(library, toMark);
                    if (status == Trakt.Status.ERROR_NETWORK || status == Trakt.Status.ERROR_ACCOUNT_LOCKED || status == Trakt.Status.ERROR_AUTH)
                        return handleSyncStatus(status, flag, "syncShowsToTrakt");
                    maxPushedTime = Math.max(maxPushedTime, Trakt.getLastPushedWatchedTime());
                    if (maxPushedTime > 0 && toMark && library.equals(Trakt.LIBRARY_WATCHED)) {
                        Trakt.setLastTimeWatchedSync(mPreferences, maxPushedTime);
                    }
                }
            }
        }

        // if we know we have something to sync from last activity
        final boolean syncShowsFromTrakt = (flag & FLAG_SYNC_SHOWS) != 0;
        final boolean syncMoviesFromTrakt = (flag & FLAG_SYNC_MOVIES) != 0;
        
        // HYBRID APPROACH: Use new method that preserves original logic with new architecture
        if(Trakt.getSyncPlaybackPreference(mPreferences)) {
            if (log.isDebugEnabled()) log.debug("sync: using hybrid playback sync (preserves original logic + new improvements)");
            Trakt.Status hybridStatus = syncPlaybackStatusHybrid();
            if (hybridStatus != Trakt.Status.SUCCESS) {
                return handleSyncStatus(hybridStatus, flag, "syncPlaybackStatusHybrid");
            }
        }
        syncLists();

        if (!syncShowsFromTrakt && !syncMoviesFromTrakt) {
            if (log.isDebugEnabled()) log.debug("sync: no movie/show flag, abort");
            return handleSyncStatus(Trakt.Status.SUCCESS, flag, null);
        }

        libraries = null;

        // mark as read and add to library all movies/shows from trakt.tv to DB

        if ((flag & FLAG_SYNC_TO_DB) != 0) {
            if ((flag & FLAG_SYNC_TO_DB_WATCHED) != 0 && (flag & FLAG_SYNC_TO_DB_COLLECTION) != 0)
                libraries = Trakt.LIBRARIES;
            else
                libraries = new String[] {(flag & FLAG_SYNC_TO_DB_WATCHED) != 0 ?
                        Trakt.LIBRARY_WATCHED : Trakt.LIBRARY_COLLECTION};
        }

        if (libraries != null) {
            for (String library : libraries) {

                if (syncMoviesFromTrakt) {
                    if (log.isDebugEnabled()) log.debug("syncing movies {} from trakt.tv to DB", library);
                    Trakt.Status status = syncMoviesToDb(library);
                    if (log.isDebugEnabled()) log.debug("syncing movies {} from trakt.tv to DB finished : {}", library, status);
                    if (status == Trakt.Status.ERROR_NETWORK || status == Trakt.Status.ERROR_ACCOUNT_LOCKED || status == Trakt.Status.ERROR_AUTH)
                        return handleSyncStatus(status, flag, "syncMoviesToDb");
                }
                if (syncShowsFromTrakt) {
                    if (log.isDebugEnabled()) log.debug("syncing shows {} from trakt.tv to DB", library);
                    Trakt.Status status = syncShowsToDb(library);
                    if (log.isDebugEnabled()) log.debug("syncing shows {} from trakt.tv to DB finished : {}", library, status);
                    if (status == Trakt.Status.ERROR_NETWORK || status == Trakt.Status.ERROR_ACCOUNT_LOCKED || status == Trakt.Status.ERROR_AUTH)
                        return handleSyncStatus(status, flag, "syncShowsToDb");
                }
            }
        }


        Trakt.Result finalResult = handleSyncStatus(Trakt.Status.SUCCESS, flag, null);
        if (finalResult.status == Trakt.Status.SUCCESS && isFirstSync) {
            Trakt.setFirstSyncDone(mPreferences, true);
        }
        return finalResult;
    }

    @SuppressWarnings("unchecked")
    private void syncLists() {
        if (log.isDebugEnabled()) log.debug("syncLists");
        Cursor cursor = getContentResolver().query(VideoStore.List.LIST_CONTENT_URI,VideoStore.List.Columns.COLUMNS, null, null, null);
        List<VideoStore.List.ListObj> localLists = new ArrayList<>();
        if(cursor.getCount() > 0){
            int titleCol = cursor.getColumnIndex(VideoStore.List.Columns.TITLE);
            int traktIdCol = cursor.getColumnIndex(VideoStore.List.Columns.TRAKT_ID);
            int syncStatusCol = cursor.getColumnIndex(VideoStore.List.Columns.SYNC_STATUS);
            int idCol = cursor.getColumnIndex(VideoStore.List.Columns.ID);
            while(cursor.moveToNext()){
                localLists.add(new VideoStore.List.ListObj(cursor.getInt(idCol), cursor.getString(titleCol), cursor.getLong(traktIdCol), cursor.getInt(syncStatusCol)));
            }
        }
        cursor.close();
        List<VideoStore.List.ListObj> originalLocalLists = new ArrayList<>(localLists);

        Trakt.Result result = mTrakt.getLists(0);
        List<TraktList> listLists;
        if(result.status == Status.SUCCESS){
            listLists= (List<TraktList>) result.obj;
        }else return;

        //trakt to DB
        for(TraktList list : listLists) {
            boolean isIn = false;
            boolean needsRenaming = false;
            boolean wasLocallyDeleted = false;
            for (VideoStore.List.ListObj localList : originalLocalLists) {
                if (localList.traktId == list.ids.trakt) {
                    isIn = true;
                    wasLocallyDeleted = localList.syncStatus == VideoStore.List.SyncStatus.STATUS_DELETED;
                    if (!localList.title.equals(list.name)) {
                        needsRenaming = true;
                    }
                    break;
                }
            }

            if(!isIn){
                //add to DB
                if (log.isDebugEnabled()) log.debug("add new list to DB {}", list.name);
                VideoStore.List.ListObj item = new VideoStore.List.ListObj(list.name, list.ids.trakt, VideoStore.List.SyncStatus.STATUS_OK);
                localLists.add(item);
                getContentResolver().insert(VideoStore.List.LIST_CONTENT_URI, item.toContentValues());
            }

            if(needsRenaming){
                //update DB
            }

            if(wasLocallyDeleted){
                //delete remote + remove from DB
                Trakt.Result result1 = mTrakt.deleteList(0, String.valueOf(list.ids.trakt));
                if (log.isDebugEnabled()) log.debug("delete remote list {}", list.name);
                if(result1.status == Status.SUCCESS){
                    getContentResolver().delete(VideoStore.List.LIST_CONTENT_URI, VideoStore.List.Columns.TRAKT_ID +"= ?", new String[]{String.valueOf(list.ids.trakt)});
                }
            }
        }

        // save last sync time
        PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit().putLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_LIST, System.currentTimeMillis() / 1000L).apply();

        //DB to trakt
        for (VideoStore.List.ListObj localList : originalLocalLists) {
            boolean isIn = false;
            for(TraktList list : listLists) {
                if (localList.traktId == list.ids.trakt) {
                    isIn = true;
                    break;
                }
            }
            if(!isIn) {
                //might not have been deleted, just new
                if(localList.syncStatus==VideoStore.List.SyncStatus.STATUS_NOT_SYNC){
                    //add to trakt
                    if (log.isDebugEnabled()) log.debug(" add List To Trakt {}", localList.title);
                    Trakt.Result result1 = mTrakt.addList(0,localList.title);
                    if(result1.status==Status.SUCCESS){
                        if (log.isDebugEnabled()) log.debug(" add List To Trakt Status.SUCCESS");

                        TraktList list = (TraktList) result1.obj;
                        localList.syncStatus = VideoStore.List.SyncStatus.STATUS_OK;
                        localList.traktId = list.ids.trakt;
                        if(getContentResolver().update(VideoStore.List.LIST_CONTENT_URI, localList.toContentValues(), VideoStore.List.Columns.ID +"= ?", new String[]{String.valueOf(localList.id)}) == 0){
                            //deleted by the user in the meantime: keep track of it to delete it from trakt on next sync
                            localList.syncStatus = VideoStore.List.SyncStatus.STATUS_DELETED;
                            getContentResolver().insert(VideoStore.List.LIST_CONTENT_URI, localList.toContentValues());
                        }
                    }
                } else{
                    //was deleted
                    if (log.isDebugEnabled()) log.debug(" deleting list from DB {}", localList.title);
                    getContentResolver().delete(VideoStore.List.LIST_CONTENT_URI, VideoStore.List.Columns.TRAKT_ID +"= ?", new String[]{String.valueOf(localList.traktId)});
                }
            }
        }

        // save last sync time
        PreferenceManager.getDefaultSharedPreferences(TraktService.this).edit().putLong(PREFERENCE_TRAKT_LAST_TIME_SYNC_LIST, System.currentTimeMillis() / 1000L).apply();

        //Sync videos
        //reload local and distant
        cursor = getContentResolver().query(VideoStore.List.LIST_CONTENT_URI,VideoStore.List.Columns.COLUMNS, null, null, null);
        localLists = new ArrayList<>();
        if(cursor.getCount() > 0){
            int titleCol = cursor.getColumnIndex(VideoStore.List.Columns.TITLE);
            int traktIdCol = cursor.getColumnIndex(VideoStore.List.Columns.TRAKT_ID);
            int listIdCol = cursor.getColumnIndex(VideoStore.List.Columns.ID);
            int syncStatusCol = cursor.getColumnIndex(VideoStore.List.Columns.SYNC_STATUS);
            while(cursor.moveToNext()){
                long traktId = cursor.getLong(traktIdCol);
                int localId = cursor.getInt(listIdCol);
                if(traktId>0 && cursor.getInt(syncStatusCol) != VideoStore.List.SyncStatus.STATUS_DELETED){
                    Uri listUri = VideoStore.List.getListUri(localId);
                    //sync list content
                    Trakt.Result result1 = mTrakt.getListContent(0, traktId);
                    if(result1.status == Status.SUCCESS){
                        List<ListEntry> traktListItems = (List<ListEntry>) result1.obj;
                        ArrayList<VideoStore.VideoList.VideoItem> localListItems = new ArrayList<>();

                        Cursor cursorVideos = getContentResolver().query(VideoStore.List.getListUri(localId), VideoStore.VideoList.Columns.COLUMNS, null, null, null);
                        if(cursorVideos.getCount() > 0) {
                            int movieIdCol = cursorVideos.getColumnIndex(VideoStore.VideoList.Columns.M_ONLINE_ID);
                            int episodeIdCol = cursorVideos.getColumnIndex(VideoStore.VideoList.Columns.E_ONLINE_ID);
                            int syncStatusCol2 = cursorVideos.getColumnIndex(VideoStore.List.Columns.SYNC_STATUS);
                            while (cursorVideos.moveToNext()) {
                                VideoStore.VideoList.VideoItem videoItem = new VideoStore.VideoList.VideoItem(localId,
                                        cursorVideos.getInt(movieIdCol),
                                        cursorVideos.getInt(episodeIdCol),
                                        cursorVideos.getInt(syncStatusCol2));
                                boolean isIn = false;
                                for(ListEntry onlineItem : traktListItems){
                                    if(videoItem.episodeId > 0
                                            && onlineItem.episode!=null
                                            && onlineItem.episode.ids != null
                                            && onlineItem.episode.ids.tmdb != null
                                            && onlineItem.episode.ids.tmdb.equals(videoItem.episodeId)
                                            || videoItem.movieId>0
                                            && onlineItem.movie!=null
                                            && onlineItem.movie.ids != null
                                            && onlineItem.movie.ids.tmdb != null
                                            && onlineItem.movie.ids.tmdb.equals(videoItem.movieId)){
                                        isIn = true;
                                        break;
                                    }
                                }

                                if(!isIn){
                                    //check status
                                    if(videoItem.syncStatus == VideoStore.List.SyncStatus.STATUS_NOT_SYNC){
                                        //send
                                        Trakt.Result r = mTrakt.addVideoToList(0, traktId, videoItem);
                                        if(r.status == Status.SUCCESS) {
                                            videoItem.setSyncedInDb(this);
                                        }
                                        localListItems.add(videoItem);
                                    }
                                    else {
                                        videoItem.deleteFromDb(this);
                                    }
                                }else {
                                    if(videoItem.syncStatus == VideoStore.List.SyncStatus.STATUS_NOT_SYNC){
                                        //already on trakt, nothing to send
                                        videoItem.setSyncedInDb(this);
                                    }
                                    localListItems.add(videoItem);
                                }
                            }
                        }

                        cursorVideos.close();
                        for(ListEntry onlineItem : traktListItems){
                            if(onlineItem.episode == null && onlineItem.movie == null)
                                continue; //skip everything that is not movies or episodes
                            // skip entries without valid TMDb IDs
                            if (onlineItem.movie != null && (onlineItem.movie.ids == null || onlineItem.movie.ids.tmdb == null))
                                continue;
                            if (onlineItem.episode != null && (onlineItem.episode.ids == null || onlineItem.episode.ids.tmdb == null))
                                continue;
                            boolean isIn = false;
                            for(VideoStore.VideoList.VideoItem videoItem : localListItems){
                                if(videoItem.episodeId > 0
                                        && onlineItem.episode!=null
                                        && onlineItem.episode.ids != null
                                        && onlineItem.episode.ids.tmdb != null
                                        && onlineItem.episode.ids.tmdb.equals(videoItem.episodeId)
                                        || videoItem.movieId>0
                                        && onlineItem.movie!=null
                                        && onlineItem.movie.ids != null
                                        && onlineItem.movie.ids.tmdb != null
                                        && onlineItem.movie.ids.tmdb.equals(videoItem.movieId)) {
                                    isIn = true;
                                    if(videoItem.syncStatus == VideoStore.List.SyncStatus.STATUS_DELETED) {
                                        //delete from trakt and DB
                                        Trakt.Result r = mTrakt.removeVideoFromList(0, traktId, onlineItem);
                                        // otherwise keep the deleted status to retry on next sync
                                        if(r.status == Status.SUCCESS)
                                            videoItem.deleteFromDb(this);
                                    }
                                    break;
                                }
                            }
                            if(!isIn){
                                //add to DB
                                boolean isEpisode = onlineItem.episode != null;
                                int tmdbMovieId = (onlineItem.movie != null && onlineItem.movie.ids != null && onlineItem.movie.ids.tmdb != null) ? onlineItem.movie.ids.tmdb : -1;
                                int tmdbEpisodeId = (onlineItem.episode != null && onlineItem.episode.ids != null && onlineItem.episode.ids.tmdb != null) ? onlineItem.episode.ids.tmdb : -1;
                                VideoStore.VideoList.VideoItem videoItem =
                                new VideoStore.VideoList.VideoItem(localId, !isEpisode ? tmdbMovieId : -1, isEpisode ? tmdbEpisodeId : -1, VideoStore.List.SyncStatus.STATUS_OK);

                                getContentResolver().insert(listUri, videoItem.toContentValues());
                            }
                        }
                    }
                }
            }
        }
        cursor.close();
    }

    private void showToast(final CharSequence text) {
        if (text != null) {
            mUiHandler.removeCallbacksAndMessages(null);
            mUiHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mDestroyed) return;
                    if (mToast != null) {
                        mToast.cancel();
                        mToast = null;
                    }
                    mToast = Toast.makeText(getToastContext(), "trakt.tv: " + text, Toast.LENGTH_SHORT);
                    mToast.show();
                }
            });
        }
    }

    /**
     * Context whose display hosts the UI that triggered the sync, so that Toasts are shown on
     * that display instead of the default one.
     */
    private Context getToastContext() {
        if (mToastDisplayId != Display.DEFAULT_DISPLAY) {
            DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display display = dm != null ? dm.getDisplay(mToastDisplayId) : null;
            if (display != null) return createDisplayContext(display);
        }
        return getApplicationContext();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mNetworkState = NetworkState.instance(this);
        if (sWorker == null) {
            sWorker = new HandlerThread(TAG);
            sWorker.start();
        }
        mBackgroundHandler = new TraktHandler(sWorker.getLooper(), this);
        sWorkerOwner = mBackgroundHandler;
        mUiHandler = new Handler(Looper.getMainLooper());
        mPreferences = PreferenceManager.getDefaultSharedPreferences(this);
        ProcessLifecycleOwner.get().getLifecycle().addObserver(foregroundObserver);
        ProcessLifecycleOwner.get().getLifecycle().addObserver(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    @Override
    public void onDestroy() {
        if (log.isDebugEnabled()) log.debug("onDestroy");
        mDestroyed = true;
        ProcessLifecycleOwner.get().getLifecycle().removeObserver(this);
        removeListener();
        mUiHandler.removeCallbacksAndMessages(null);
        if (mToast != null) mToast.cancel();
        mBackgroundHandler.removeCallbacksAndMessages(null);
        // Keep the current sync's state alive until it returns, without blocking input.
        mBackgroundHandler.post(() -> mUiHandler.post(() -> {
            if (sWorkerOwner == mBackgroundHandler) {
                sWorker.quit();
                sWorker = null;
                sWorkerOwner = null;
            }
        }));
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A queued command may survive a profile switch and refer to a reused video ID.
        if (intent != null && !ProfileStorage.ownsCommand(intent)) {
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (log.isDebugEnabled()) log.debug("Received start id {}: {}", startId, intent);
        if (intent != null) {
            int displayId = intent.getIntExtra("display_id", Display.DEFAULT_DISPLAY);
            if (displayId != Display.DEFAULT_DISPLAY) mToastDisplayId = displayId;
        }
        networkState = NetworkState.instance(getApplicationContext());
        if (propertyChangeListener == null)
            propertyChangeListener = new PropertyChangeListener() {
                @Override
                public void propertyChange(PropertyChangeEvent evt) {
                    if (!mDestroyed && evt.getOldValue() != evt.getNewValue()) {
                        if (log.isDebugEnabled()) log.debug("NetworkState for {} changed:{} -> {}", evt.getPropertyName(), evt.getOldValue(), evt.getNewValue());
                        if (mNetworkState.isConnected()) { // network state has changed and we are connected now
                            // anti flood mechanism
                            if (mLastTimeSync != -1 || System.currentTimeMillis() - mLastTimeSync > NETWORK_NETWORK_ON_DELAY) {
                                // sync was never done or long ago
                                mLastTimeSync = System.currentTimeMillis();
                                mBackgroundHandler.removeMessages(MSG_NETWORK_ON);
                                mBackgroundHandler.sendEmptyMessage(MSG_NETWORK_ON);
                                mWaitBeforeSync = false;
                            } else {
                                mWaitBeforeSync = true;
                            }
                        }
                    }
                }
            };
        String action = intent != null ? intent.getAction() : null;
        if (mBackgroundHandler != null && action != null)
            mBackgroundHandler.sendMessage(mBackgroundHandler.obtainMessage(MSG_INTENT, startId, 0, intent));
        return START_STICKY;
    }

    public static class Client {
        private final Context mContext;
        private final Listener mListener;
        private final Handler mHandler;
        private final Messenger mMessenger;
        private final boolean mNotify;
        public interface Listener {
            void onResult(Bundle result);
        }

        public Client(Context context, Listener listener, boolean notify) {
            mContext = context;
            mNotify = notify;
            if (listener != null) {
                mListener = listener;
                mHandler = new Handler(Looper.getMainLooper(), new Handler.Callback() {
                    @Override
                    public boolean handleMessage(Message msg) {
                        if (msg.what == MSG_RESULT) {
                            mListener.onResult((Bundle) msg.obj);
                        }
                        return false;
                    }
                });
                mMessenger = new Messenger(mHandler);
            } else {
                mMessenger = null;
                mListener = null;
                mHandler = null;
            }
        }

        private Intent prepareIntent(String action, VideoDbInfo videoInfo, float progress, String traktAction) {
            Intent intent = ProfileStorage.tagCommand(new Intent(mContext, TraktService.class));
            intent.setAction(action);
            intent.putExtra("notify", mNotify);
            intent.putExtra("display_id", getDisplayId(mContext));
            if (mNotify)
                intent.putExtra("notify_time", System.currentTimeMillis());
            if (videoInfo != null)
                intent.putExtra("video_info", videoInfo);
            if (traktAction != null)
                intent.putExtra("action", traktAction);
            if (progress != -1)
                intent.putExtra("progress", progress);
            if (mMessenger != null)
                intent.putExtra("messenger", mMessenger);
            return intent;
        }
        private Intent prepareIntent(String action, long videoID, float progress, String traktAction){
            Intent intent = ProfileStorage.tagCommand(new Intent(mContext, TraktService.class));
            intent.setAction(action);
            intent.putExtra("notify", mNotify);
            intent.putExtra("display_id", getDisplayId(mContext));
            if (mNotify)
                intent.putExtra("notify_time", System.currentTimeMillis());
            if (videoID != -1)
                intent.putExtra("video_id", videoID);
            if (traktAction != null)
                intent.putExtra("action", traktAction);
            if (progress != -1)
                intent.putExtra("progress", progress);
            if (mMessenger != null)
                intent.putExtra("messenger", mMessenger);
            return intent;
        }
        private static int getDisplayId(Context context) {
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    Display display = context.getDisplay();
                    if (display != null) return display.getDisplayId();
                } catch (UnsupportedOperationException ignored) {
                    // Non-visual Context (such as Service or Application)
                }
            }
            return Display.DEFAULT_DISPLAY;
        }
        private void startService(Intent intent, boolean checkForeground) {
            if (!checkForeground || isForeground) {
                try {
                    mContext.startService(intent);
                } catch (Exception e) {
                    log.warn("Failed to start TraktService", e);
                }
            }
        }

        public void watching(long videoID, float progress) {
            if (log.isDebugEnabled()) log.debug("watching: send INTENT_ACTION_WATCHING");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING, videoID, progress, null);
            startService(intent, true);
        }
        public void watchingStop(long videoID, float progress) {
            if (log.isDebugEnabled()) log.debug("watchingStop: send INTENT_ACTION_WATCHING_STOP");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING_STOP, videoID, progress, null);
            // Should not check if isForeGround in this specific case in order to allow posting watch status when exiting
            // video playback with home button to save state but with Android restrictions, do not do it because foreground services banned
            startService(intent, true);
        }
        public void watchingPause(long videoID, float progress) {
            if (log.isDebugEnabled()) log.debug("watchingPause: send INTENT_ACTION_WATCHING_PAUSE");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING_PAUSE, videoID, progress, null);
            startService(intent, true);
        }
        public void watching(VideoDbInfo videoInfo, float progress) {
            if (log.isDebugEnabled()) log.debug("watching: send INTENT_ACTION_WATCHING");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING, videoInfo, progress, null);
            startService(intent, true);
        }
        public void watchingStop(VideoDbInfo videoInfo, float progress) {
            if (log.isDebugEnabled()) log.debug("watchingStop: send INTENT_ACTION_WATCHING_STOP");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING_STOP, videoInfo, progress, null);
            // do not check if isForeGround in this specific case in order to allow posting watch status when exiting
            // video playback with home button to save state
            startService(intent, false);
        }
        public void watchingPause(VideoDbInfo videoInfo, float progress) {
            if (log.isDebugEnabled()) log.debug("watchingPause: send INTENT_ACTION_WATCHING_PAUSE");
            Intent intent = prepareIntent(INTENT_ACTION_WATCHING_PAUSE, videoInfo, progress, null);
            startService(intent, true);
        }
        public void markAs(VideoDbInfo videoInfo, String traktAction) {
            if (log.isDebugEnabled()) log.debug("markAs: send INTENT_ACTION_MARK_AS");
            Intent intent = prepareIntent(INTENT_ACTION_MARK_AS, videoInfo, -1, traktAction);
            startService(intent, true);
        }
        public void wipe() {
            if (log.isDebugEnabled()) log.debug("wipe: send INTENT_ACTION_WIPE");
            Intent intent = prepareIntent(INTENT_ACTION_WIPE, null, -1, null);
            startService(intent, true);
        }
        public void wipeCollection() {
            if (log.isDebugEnabled()) log.debug("wipeCollection: send INTENT_ACTION_WIPE_COLLECTION");
            Intent intent = prepareIntent(INTENT_ACTION_WIPE_COLLECTION, null, -1, null);
            startService(intent, true);
        }
        public void fullSync() {
            if (log.isDebugEnabled()) log.debug("fullSync: send INTENT_ACTION_SYNC");
            Intent intent = prepareIntent(INTENT_ACTION_SYNC, null, -1, null);
            intent.putExtra("flag_sync", FLAG_SYNC_FULL);
            startService(intent, true);
        }
        public void sync(int flag) {
            if (log.isDebugEnabled()) log.debug("sync: send INTENT_ACTION_SYNC");
            Intent intent = prepareIntent(INTENT_ACTION_SYNC, null, -1, null);
            intent.putExtra("flag_sync", flag);
            startService(intent, true);
        }

        public void forcePush() {
            if (log.isDebugEnabled()) log.debug("forcePush: send INTENT_ACTION_FORCE_PUSH");
            Intent intent = prepareIntent(INTENT_ACTION_FORCE_PUSH, null, -1, null);
            intent.putExtra("account", Trakt.playbackAccount(PreferenceManager.getDefaultSharedPreferences(mContext)));
            startService(intent, false);
        }

        public void forcePull() {
            if (log.isDebugEnabled()) log.debug("forcePull: send INTENT_ACTION_FORCE_PULL");
            Intent intent = prepareIntent(INTENT_ACTION_FORCE_PULL, null, -1, null);
            intent.putExtra("account", Trakt.playbackAccount(PreferenceManager.getDefaultSharedPreferences(mContext)));
            startService(intent, false);
        }
    }

    public static void playbackWatched(Context context) {
        Client client = new Client(context, null, false);
        client.startService(new Intent(context, TraktService.class).setAction(INTENT_ACTION_PLAYBACK_WATCHED), false);
    }

    public static void sync(Context context, int flag) {
        if (Trakt.isTraktV2Enabled(context, PreferenceManager.getDefaultSharedPreferences(context)))
            new Client(context, null, false).sync(flag);
    }

    // WARNING: this triggers a full sync thus do not use at each new video addition...
    // TODO: improvement, add a method to add a single new video
    public static synchronized void onNewVideo(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        prefs.edit().putLong(PREFERENCE_RESUME_SCAN_REVISION, getResumeScanRevision(prefs) + 1).apply();
        if (Trakt.isTraktV2Enabled(context, prefs))
            // FLAG_SYNC_PROGRESS ensures pending negative ARCHOS_TRAKT_RESUME values are uploaded
            // after a metadata repair (e.g. TMDb ID added by re-scrape). Without it the upload still
            // runs via syncPlaybackStatusHybrid() when playback sync is enabled, but the flag makes
            // the intent explicit and future-proofs against flag-gated changes.
            new Client(context, null, false).sync(FLAG_SYNC_TO_DB_WATCHED|FLAG_SYNC_TO_TRAKT|FLAG_SYNC_MOVIES|FLAG_SYNC_SHOWS|FLAG_SYNC_PROGRESS);
    }

    static long getResumeScanRevision(SharedPreferences prefs) {
        // Existing installations recorded only the last automatic scrape.
        return prefs.getLong(PREFERENCE_RESUME_SCAN_REVISION,
                prefs.getLong(AutoScrapeService.PREFERENCE_LAST_TIME_VIDEO_SCRAPED_UTC, 0));
    }

    public static void syncAtStart(Context context) {
        if (Trakt.isTraktV2Enabled(context, PreferenceManager.getDefaultSharedPreferences(context)))
            new Client(context, null, false).sync(FLAG_SYNC_TO_DB_WATCHED|FLAG_SYNC_MOVIES|FLAG_SYNC_SHOWS|FLAG_SYNC_PROGRESS);
    }

    private synchronized void addListener() {
        if (mDestroyed) return;
        if (networkState == null) networkState = NetworkState.instance(getApplicationContext());
        if (!mNetworkStateListenerAdded && propertyChangeListener != null) {
            if (log.isDebugEnabled()) log.debug("addNetworkListener: networkState.addPropertyChangeListener");
            networkState.addPropertyChangeListener(propertyChangeListener);
            mNetworkStateListenerAdded = true;
        }
    }

    private synchronized void removeListener() {
        if (networkState == null) networkState = NetworkState.instance(getApplicationContext());
        if (mNetworkStateListenerAdded && propertyChangeListener != null) {
            if (log.isDebugEnabled()) log.debug("removeListener: networkState.removePropertyChangeListener");
            networkState.removePropertyChangeListener(propertyChangeListener);
            mNetworkStateListenerAdded = false;
        }
    }

    @Override
    public void onStop(LifecycleOwner owner) {
        // App in background
        if (log.isDebugEnabled()) log.debug("onStop: LifecycleOwner App in background");
        stopSelf();
    }

    @Override
    public void onStart(LifecycleOwner owner) {
        // App in foreground
        if (log.isDebugEnabled()) log.debug("onStart: LifecycleOwner App in foreground");
        addListener();
    }

}

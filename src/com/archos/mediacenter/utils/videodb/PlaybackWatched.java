// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.videodb;

import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.OperationApplicationException;
import android.net.Uri;
import android.os.RemoteException;

import com.archos.mediacenter.utils.introdb.IntroSegments;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediaprovider.video.VideoStore.Video.VideoColumns;

import java.util.ArrayList;

/** Watched history belongs to the library. EOF and resumable position remain player state. */
public final class PlaybackWatched {
    public static final int FALLBACK_PERCENT = 90;
    public static final Uri PENDING = Uri.parse("content://" + VideoStore.AUTHORITY + "/raw/playback_watches");
    private static final Uri VIDEOS = VideoStore.Video.Media.EXTERNAL_CONTENT_URI;

    private PlaybackWatched() {}

    public static long creditsStart(IntroSegments segments, boolean episode, long duration) {
        if (segments == null) return 0;
        long start = firstStart(segments, IntroSegments.Type.CREDITS, duration);
        return start == 0 && episode ? firstStart(segments, IntroSegments.Type.OUTRO, duration) : start;
    }

    private static long firstStart(IntroSegments segments, IntroSegments.Type type, long duration) {
        long first = 0;
        for (IntroSegments.Segment segment : segments.get(type)) {
            Long start = segment.startMs;
            if (start != null && start > 0 && (duration <= 0 || start < duration)
                    && (first == 0 || start < first)) first = start;
        }
        return first;
    }

    public static boolean reached(int position, long duration, long credits, boolean completed) {
        if (completed) return true;
        if (position <= 0) return false;
        if (credits > 0 && (duration <= 0 || credits < duration)) return position >= credits;
        return duration > 0 && position * 100L >= duration * FALLBACK_PERCENT;
    }

    /** One atomic transition per viewing, including its optional, account-scoped history upload. */
    public static boolean record(ContentResolver resolver, VideoDbInfo info, String session,
                                 int position, String account) {
        if (info.id < 0 || session == null) return false;
        if (session.equals(info.watchSession)) return true;
        long now = System.currentTimeMillis() / 1000L;
        ContentValues values = new ContentValues();
        values.put(VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        values.put(VideoColumns.WATCH_SESSION, session);
        values.put(VideoColumns.CREDITS_START_MS, info.creditsStartMs);
        values.put(VideoColumns.ARCHOS_LAST_TIME_PLAYED, now);
        values.put(VideoColumns.BOOKMARK, position);
        values.put(VideoColumns.ARCHOS_TRAKT_RESUME, 0);
        values.putNull(VideoColumns.RESUME_ACCOUNT);
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        ops.add(ContentProviderOperation.newUpdate(VIDEOS).withValues(values)
                .withSelection("_id=? AND watch_revision=? AND COALESCE(watch_session,'')=?",
                        new String[]{Long.toString(info.id), Long.toString(info.watchRevision),
                                info.watchSession == null ? "" : info.watchSession})
                .withExpectedCount(1).build());
        String tmdbId = info.isShow ? info.scraperEpisodeId : info.scraperMovieId;
        int onlineId = 0;
        if (account != null && tmdbId != null) {
            try {
                onlineId = Integer.parseInt(tmdbId);
            } catch (NumberFormatException ignored) {
                // Local playback also works for files without a usable Trakt identity.
            }
        }
        if (onlineId > 0) {
            ops.add(ContentProviderOperation.newInsert(PENDING)
                    .withValue("session", session).withValue("file_id", info.id)
                    .withValue("account", account).withValue("watched_at", now)
                    .withValue("tmdb_id", onlineId).withValue("episode", info.isShow ? 1 : 0).build());
        }
        try {
            resolver.applyBatch(VideoStore.AUTHORITY, ops);
        } catch (OperationApplicationException | RemoteException e) {
            // A newer manual action can invalidate a queued transition.
            org.slf4j.LoggerFactory.getLogger(PlaybackWatched.class).warn("Unable to record playback watch", e);
            return false;
        }
        info.watchSession = session;
        info.traktSeen = 1;
        info.traktResume = 0;
        info.resumeAccount = null;
        info.lastTimePlayed = now;
        return true;
    }

    /**
     * A pending 100% resume point is a finished viewing that the player could not record. Queue it
     * as history at its original time, and clear the marker in the same transaction. The queue
     * checks Trakt history before posting, since Trakt may already hold this viewing.
     */
    public static boolean queueFinishedViewing(ContentResolver resolver, VideoDbInfo info, String account) {
        if (info.id < 0 || account == null || info.traktResume > -100 || info.lastTimePlayed <= 0) return false;
        ContentValues values = new ContentValues();
        values.put(VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        values.put(VideoColumns.ARCHOS_TRAKT_RESUME, 0);
        values.putNull(VideoColumns.RESUME_ACCOUNT);
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        ops.add(ContentProviderOperation.newUpdate(VIDEOS).withValues(values)
                .withSelection("_id=? AND " + VideoColumns.ARCHOS_TRAKT_RESUME + "=? AND watch_revision=?",
                        new String[]{Long.toString(info.id), Integer.toString(info.traktResume),
                                Long.toString(info.watchRevision)})
                .withExpectedCount(1).build());
        int onlineId = 0;
        try {
            onlineId = Integer.parseInt(info.isShow ? info.scraperEpisodeId : info.scraperMovieId);
        } catch (NumberFormatException ignored) {
            // Handled below: without a usable Trakt identity the viewing cannot be uploaded.
        }
        if (onlineId <= 0) {
            // No Trakt identity: the viewing stays watched locally, and the marker is cleared so it
            // is not reconsidered on every sync.
            org.slf4j.LoggerFactory.getLogger(PlaybackWatched.class).warn(
                    "Finished viewing of file {} has no Trakt id; not uploaded", info.id);
        } else {
            ops.add(ContentProviderOperation.newInsert(PENDING)
                    .withValue("session", "finished-" + info.id + "-" + info.lastTimePlayed)
                    .withValue("file_id", info.id).withValue("account", account)
                    .withValue("watched_at", info.lastTimePlayed).withValue("tmdb_id", onlineId)
                    .withValue("episode", info.isShow ? 1 : 0).withValue("attempted", 1).build());
        }
        try {
            resolver.applyBatch(VideoStore.AUTHORITY, ops);
        } catch (OperationApplicationException | RemoteException e) {
            org.slf4j.LoggerFactory.getLogger(PlaybackWatched.class).warn("Unable to queue finished viewing", e);
            return false;
        }
        info.traktSeen = 1;
        info.traktResume = 0;
        info.resumeAccount = null;
        return true;
    }

    public static boolean saveProgress(ContentResolver resolver, VideoDbInfo info, int percent,
                                    String account) {
        if (info.id < 0 || account == null) return false;
        ContentValues values = new ContentValues();
        values.put(VideoColumns.ARCHOS_TRAKT_RESUME, -percent);
        values.put(VideoColumns.CREDITS_START_MS, info.creditsStartMs);
        values.put(VideoColumns.RESUME_ACCOUNT, account);
        values.put(VideoColumns.ARCHOS_LAST_TIME_PLAYED, info.lastTimePlayed);
        if (resolver.update(VIDEOS, values, "_id=? AND watch_revision=? AND COALESCE(watch_session,'')=?",
                new String[]{Long.toString(info.id), Long.toString(info.watchRevision),
                        info.watchSession == null ? "" : info.watchSession}) > 0) {
            info.traktResume = -percent;
            info.resumeAccount = account;
            return true;
        }
        return false;
    }

    public static ContentValues explicitHistory(boolean watched) {
        ContentValues values = new ContentValues();
        values.put(VideoColumns.ARCHOS_TRAKT_SEEN, watched ? 1 : 0);
        values.put(VideoColumns.BOOKMARK, watched ? -2 : -1);
        return values;
    }

    /** Manual changes supersede queued writes and pending history from an older viewing. */
    public static ContentValues manualChange(boolean watched, boolean sync) {
        ContentValues values = new ContentValues();
        values.put(VideoColumns.WATCH_REVISION, System.currentTimeMillis());
        values.put(VideoColumns.BOOKMARK, watched ? -2 : -1);
        if (!watched) values.put(VideoColumns.ARCHOS_TRAKT_SEEN, sync ? 2 : 0);
        else if (!sync) values.put(VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        values.put(VideoColumns.ARCHOS_TRAKT_RESUME, 0);
        values.putNull(VideoColumns.RESUME_ACCOUNT);
        return values;
    }
}

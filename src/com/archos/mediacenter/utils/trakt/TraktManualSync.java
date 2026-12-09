// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.trakt;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;

import com.archos.mediacenter.utils.videodb.PlaybackWatched;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediaprovider.video.VideoStore.Video.VideoColumns;
import com.archos.mediascraper.BaseTags;
import com.uwetrottmann.trakt5.entities.HistoryEntry;
import com.uwetrottmann.trakt5.entities.PlaybackResponse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One signed-in, one-way transfer initiated from Settings. */
final class TraktManualSync {
    private final ContentResolver resolver;
    private final SharedPreferences preferences;
    private final Trakt trakt;
    private final String account;
    private final long startedAt = System.currentTimeMillis();
    int skippedDuration;

    private static class Title {
        long watchedAt;
        PlaybackResponse pause;
        Boolean uploadedWatch;
        boolean handledPause;
    }

    TraktManualSync(ContentResolver resolver, SharedPreferences preferences, Trakt trakt, String account) {
        this.resolver = resolver;
        this.preferences = preferences;
        this.trakt = trakt;
        this.account = account;
    }

    @SuppressWarnings("unchecked")
    Trakt.Status run(boolean upload) {
        if (upload) {
            Trakt.Status queued = TraktService.uploadPlaybackWatches(resolver, trakt, account, true);
            if (queued != Trakt.Status.SUCCESS) return queued;
        }
        // Read both lists before applying anything. An empty list is a valid account state.
        Trakt.Result history = trakt.getWatchedStatusFullHistory();
        if (history.status != Trakt.Status.SUCCESS) return history.status;
        Trakt.Result playback = trakt.getPlaybackStatusFullHistory();
        if (playback.status != Trakt.Status.SUCCESS) return playback.status;
        Map<String, Title> titles = new HashMap<>();
        for (HistoryEntry entry : (List<HistoryEntry>) history.obj) {
            String key = key(entry.movie != null && entry.movie.ids != null ? entry.movie.ids.tmdb : null,
                    entry.episode != null && entry.episode.ids != null ? entry.episode.ids.tmdb : null);
            if (key == null || entry.watched_at == null) continue;
            Title title = titles.computeIfAbsent(key, k -> new Title());
            title.watchedAt = Math.max(title.watchedAt, entry.watched_at.toEpochSecond());
        }
        for (PlaybackResponse entry : (List<PlaybackResponse>) playback.obj) {
            String key = key(entry.movie != null && entry.movie.ids != null ? entry.movie.ids.tmdb : null,
                    entry.episode != null && entry.episode.ids != null ? entry.episode.ids.tmdb : null);
            if (key == null || entry.paused_at == null || entry.progress == null
                    || !(entry.progress > 0 && entry.progress < 100)) continue;
            Title title = titles.computeIfAbsent(key, k -> new Title());
            if (title.pause == null || entry.paused_at.isAfter(title.pause.paused_at)) title.pause = entry;
        }

        // If several local cuts match a title, upload the newest local state. On import
        // each cut gets its own bookmark calculated from its own duration.
        try (Cursor rows = resolver.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, VideoDbInfo.COLUMNS,
                VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE + " > 0", null,
                upload ? VideoColumns.ARCHOS_LAST_TIME_PLAYED + " DESC, _id DESC" : "_id")) {
            if (rows == null) return Trakt.Status.ERROR;
            while (rows.moveToNext()) {
                if (!account.equals(Trakt.playbackAccount(preferences))) return Trakt.Status.ERROR_AUTH;
                boolean episode = rows.getInt(VideoDbInfo.IDX_SCRAPER_TYPE) == BaseTags.TV_SHOW;
                String key = episode ? key(null, rows.getInt(VideoDbInfo.IDX_SCRAPER_E_ONLINE_ID))
                        : key(rows.getInt(VideoDbInfo.IDX_SCRAPER_M_ONLINE_ID), null);
                if (key == null) continue;
                Title title = titles.get(key);
                if (!upload && title == null) continue;
                VideoDbInfo file = VideoDbInfo.fromCursor(rows, false);
                if (file.resumeAccount != null && !account.equals(file.resumeAccount)) continue;
                if (upload) {
                    if (title == null) {
                        title = new Title();
                        titles.put(key, title);
                    }
                    Trakt.Status status = upload(file, title);
                    if (status != Trakt.Status.SUCCESS) return status;
                } else {
                    importTitle(file, title);
                }
            }
        }
        return Trakt.Status.SUCCESS;
    }

    private static String key(Integer movie, Integer episode) {
        if (episode != null && episode > 0) return "episode:" + episode;
        return movie != null && movie > 0 ? "movie:" + movie : null;
    }

    private Trakt.Status upload(VideoDbInfo file, Title title) {
        boolean unmark = file.traktSeen == Trakt.TRAKT_DB_UNMARK;
        boolean watched = file.traktSeen == 1 || file.resume == -2 || file.traktResume <= -100;
        ContentValues acknowledged = new ContentValues();
        if (unmark || watched) {
            boolean desiredWatch = !unmark;
            if (title.uploadedWatch == null) {
                if (desiredWatch != (title.watchedAt > 0)) {
                    Trakt.Result result = unmark ? trakt.markAs(Trakt.ACTION_UNSEEN, file)
                            : trakt.postPlaybackWatch(file);
                    if (result.status != Trakt.Status.SUCCESS && result.status != Trakt.Status.SUCCESS_ALREADY)
                        return result.status;
                }
                title.uploadedWatch = desiredWatch;
            }
            if (title.uploadedWatch == desiredWatch) {
                acknowledged.put(VideoColumns.ARCHOS_TRAKT_SEEN, unmark ? 0 : 1);
                if (file.traktResume <= -100) acknowledged.put(VideoColumns.ARCHOS_TRAKT_RESUME, 0);
            }
        }
        int percent = uploadPercent(file, watched);
        if (!title.handledPause && (unmark || watched && percent == 0)) {
            if (title.pause != null && title.pause.paused_at.toEpochSecond() <= file.lastTimePlayed) {
                Trakt.Status status = trakt.clearWatchedPlayback(file);
                if (status != Trakt.Status.SUCCESS) return status;
            }
            title.handledPause = true;
        }
        if (!unmark && percent > 0 && !title.handledPause) {
            if (title.pause == null || Math.round(title.pause.progress) != percent
                    || title.pause.paused_at.toEpochSecond() < title.watchedAt) {
                Trakt.Result result = trakt.postWatchingPause(file, percent);
                if (result.status != Trakt.Status.SUCCESS && result.status != Trakt.Status.SUCCESS_ALREADY)
                    return result.status;
            }
            title.handledPause = true;
            acknowledged.put(VideoColumns.ARCHOS_TRAKT_RESUME, percent);
        }
        if (!account.equals(Trakt.playbackAccount(preferences))) return Trakt.Status.ERROR_AUTH;
        if (acknowledged.size() > 0) TraktService.updateFromRemote(resolver, file, acknowledged);
        return Trakt.Status.SUCCESS;
    }

    private static int uploadPercent(VideoDbInfo file, boolean watched) {
        if (file.resume == -2 || Math.abs(file.traktResume) >= 100) return 0;
        if (watched && (file.resume <= 0 ||
                PlaybackWatched.reached(file.resume, file.duration, file.creditsStartMs, false))) return 0;
        int percent = Math.abs(file.traktResume);
        if (percent == 0 && file.duration > 0 && file.resume > 0)
            percent = (int) (file.resume * 100L / file.duration);
        if (percent < Trakt.RESUME_THRESHOLD_PERCENT || percent >= 100) return 0;
        if (file.duration > 0 && percent * (long) file.duration < 100L * Trakt.RESUME_THRESHOLD_MS) return 0;
        return percent;
    }

    private void importTitle(VideoDbInfo file, Title title) {
        PlaybackResponse pause = title.pause;
        long pausedAt = pause == null ? 0 : pause.paused_at.toEpochSecond();
        long latest = Math.max(pausedAt, title.watchedAt);
        // Keep a newer pending local playback or manual mark for the normal sync.
        if (file.watchRevision > startedAt || file.lastTimePlayed > startedAt / 1000L) return;
        if (file.traktSeen == Trakt.TRAKT_DB_UNMARK && file.watchRevision / 1000L >= latest
                || file.traktResume < 0 && file.lastTimePlayed > latest) return;
        ContentValues values = new ContentValues();
        if (title.watchedAt > 0) values.put(VideoColumns.ARCHOS_TRAKT_SEEN, 1);
        if (pause != null && pausedAt >= title.watchedAt) {
            if (file.duration <= 0) {
                skippedDuration++;
            } else {
                int position = (int) (pause.progress * file.duration / 100.0);
                int percent = Math.min(99, (int) Math.round(pause.progress));
                values.put(VideoColumns.BOOKMARK, position);
                values.put(VideoColumns.ARCHOS_TRAKT_RESUME, percent);
                if (PlaybackWatched.reached(position, file.duration, file.creditsStartMs, false)) {
                    values.put(VideoColumns.ARCHOS_TRAKT_SEEN, 1);
                    if (file.creditsStartMs < 0) values.put(VideoColumns.BOOKMARK, -2);
                }
                values.put(VideoColumns.ARCHOS_LAST_TIME_PLAYED, pausedAt);
            }
        } else if (title.watchedAt > 0) {
            // A locally recorded credits watch retains its exact resume position.
            if (!(file.traktSeen == 1 && file.creditsStartMs >= 0
                    && PlaybackWatched.reached(file.resume, file.duration, file.creditsStartMs, false))) {
                values.put(VideoColumns.BOOKMARK, -2);
            }
            values.put(VideoColumns.ARCHOS_TRAKT_RESUME, 0);
            values.put(VideoColumns.ARCHOS_LAST_TIME_PLAYED, title.watchedAt);
        }
        if (values.size() > 0) TraktService.updateFromRemote(resolver, file, values);
    }
}

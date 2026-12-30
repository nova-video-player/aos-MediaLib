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

package com.archos.mediascraper;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.BaseColumns;

import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediascraper.xml.ShowScraper4;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Links episodes to the show of their already identified siblings.
 * <p>
 * File names such as "@ADL-Drama.Show.Name.S01E01.mkv" cannot be found online because of their
 * prefix. Once one of them has been identified (typically by hand), the files of the same folder
 * whose names differ in nothing but the episode number belong to the same show. The parsed name is
 * not enough: it is only the prefix for names such as "@ADL_Drama-E09.Show.Name.mkv".
 */
final class SiblingEpisodes {

    private static final Logger log = LoggerFactory.getLogger(SiblingEpisodes.class);

    // Files to link without searching first. The app and the scrape service share a process;
    // should it die, they are searched as usual and linked if nothing is found.
    private static final Set<Long> sQueued = ConcurrentHashMap.newKeySet();

    // tags describing the encode, which may differ between the episodes of one series
    private static final Pattern QUALITY_TAGS = Pattern.compile(
            "(?i)(?<![\\p{L}\\p{N}])(?:"
            + "480[pi]|576[pi]|720p|1080[pi]|2160p|4k|uhd"
            + "|blu[ ._-]?ray|b[dr]rip|dvdrip|hdrip|hdtv|web[ ._-]?(?:dl|rip)|(?-i:WEB)|remux"
            + "|[xh][ ._]?26[45]|hevc|avc|av1|xvid|(?:8|10)[ ._-]?bit|hdr(?:10)?"
            + "|(?:aac|e?ac3|ddp|dd\\+|dd(?=[257][ ._][01])|dts(?:[ ._-]?hd(?:[ ._-]?ma)?)?"
            + "|truehd|flac)(?:[ ._-]?[2567][ ._][01])?|atmos"
            + ")(?![\\p{L}\\p{N}])");
    // "E09", "Ep 9", "Episode 9" and "1x09"
    private static final Pattern[] EPISODE_MARKERS = {
            Pattern.compile("(?i)(?<!\\p{L})(?:episode|ep|e)[\\s._-]*(\\d{1,4})(?!\\d)"),
            Pattern.compile("(?i)(?<!\\d)\\d{1,2}x(\\d{1,4})(?!\\d)")
    };
    private static final Pattern EMPTY_BRACKETS = Pattern.compile("[\\[({][ ._-]*[\\])}]");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s._-]+");

    private SiblingEpisodes() {
    }

    static boolean isQueued(long videoId) {
        return sQueued.contains(videoId);
    }

    static void unqueue(long videoId) {
        sQueued.remove(videoId);
    }

    /** @return true if the online search worked but had no result. Errors do not count. */
    static boolean foundNothing(ScrapeDetailResult result) {
        // an OKAY result without tags is turned into ERROR by ScrapeDetailResult
        return result.status == ScrapeStatus.NOT_FOUND;
    }

    static final class Show {
        final int onlineId;
        final String name;

        Show(int onlineId, String name) {
            this.onlineId = onlineId;
            this.name = name;
        }
    }

    /**
     * @return a key identical for all episode files of one series in one folder, or null if the
     * path does not look like an episode
     */
    static String seriesKey(String path) {
        if (path == null) return null;
        int slash = path.lastIndexOf('/');
        if (slash < 0) return null;
        String filename = path.substring(slash + 1);
        Map<String, String> parsed = ShowUtils.parseShowName(filename);
        if (parsed == null) return null;
        String name = parsed.get(ShowUtils.SHOW);
        if (name == null || name.isEmpty()) return null;
        String template = nameTemplate(filename, parsed.get(ShowUtils.EPNUM));
        return template == null ? null : path.substring(0, slash + 1) + template;
    }

    /**
     * @return the file name without extension, quality tags and episode number, or null if the
     * episode number cannot be located in it
     */
    private static String nameTemplate(String filename, String episode) {
        if (episode == null) return null;
        int dot = filename.lastIndexOf('.');
        String name = dot > 0 ? filename.substring(0, dot) : filename;
        for (Pattern marker : EPISODE_MARKERS) {
            Matcher m = marker.matcher(name);
            while (m.find()) {
                if (Integer.parseInt(m.group(1)) != Integer.parseInt(episode)) continue;
                name = name.substring(0, m.start(1)) + '#' + name.substring(m.end(1));
                name = QUALITY_TAGS.matcher(name).replaceAll("");
                name = EMPTY_BRACKETS.matcher(name).replaceAll("");
                name = SEPARATORS.matcher(name).replaceAll(" ");
                return name.trim().toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    /**
     * @return the arguments of WHERE_IN_FOLDER: the LIKE patterns of everything below the folder
     * of path, and of what is in its subfolders
     */
    static String[] folderArgs(String path) {
        String folder = path.substring(0, path.lastIndexOf('/') + 1)
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return new String[] { folder + "%", folder + "%/%" };
    }

    /** Files directly in a folder, to be used with folderArgs */
    private static final String WHERE_IN_FOLDER =
            VideoStore.MediaColumns.DATA + " LIKE ? ESCAPE '\\' AND "
            + VideoStore.MediaColumns.DATA + " NOT LIKE ? ESCAPE '\\'";

    /**
     * @return the show of the identified siblings of path, or null if there is none or if they
     * do not all belong to the same show
     */
    static Show findShow(Context context, String path) {
        String key = seriesKey(path);
        if (key == null) return null;
        String[] projection = {
                VideoStore.MediaColumns.DATA,
                VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID,
                VideoStore.Video.VideoColumns.SCRAPER_S_NAME
        };
        Show show = null;
        try (Cursor c = context.getContentResolver().query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                VideoStore.Video.VideoColumns.SCRAPER_EPISODE_ID + ">0 AND " + WHERE_IN_FOLDER,
                folderArgs(path), null)) {
            while (c != null && c.moveToNext()) {
                String sibling = c.getString(0);
                int onlineId = c.getInt(1);
                // parsing is the costly part: skip rows which cannot change the outcome
                if (onlineId <= 0 || (show != null && show.onlineId == onlineId)) continue;
                if (path.equals(sibling) || !key.equals(seriesKey(sibling))) continue;
                if (show != null) return null; // ambiguous
                show = new Show(onlineId, c.getString(2));
            }
        }
        return show;
    }

    /** Fetches the given episode of a show which is already identified */
    static ScrapeDetailResult getDetails(Context context, Show show, Uri file, int season, int episode) {
        SearchResult match = new SearchResult(SearchResult.tvshow, show.name, show.onlineId);
        match.setFile(file);
        match.setScraper(new ShowScraper4(context));
        match.setOriginalTitle(show.name);
        match.setLanguage(Scraper.getLanguage(context));
        Bundle extra = new Bundle();
        extra.putString(ShowUtils.SEASON, String.valueOf(season));
        extra.putString(ShowUtils.EPNUM, String.valueOf(episode));
        match.setExtra(extra);

        Bundle options = new Bundle();
        options.putInt(Scraper.ITEM_REQUEST_BASIC_VIDEO, 1);
        options.putInt(Scraper.ITEM_REQUEST_SEASON, season);
        options.putInt(Scraper.ITEM_REQUEST_EPISODE, episode);
        options.putInt(Scraper.ITEM_REQUEST_ALL_EPISODES, season);
        return Scraper.getDetails(match, options);
    }

    /**
     * Queues the unmatched siblings of a manually matched episode to be linked to its show, and
     * puts those which automatic scraping gave up on back in line. Files whose info the user
     * deleted are left alone.
     *
     * @return the number of files queued
     */
    static int queueForLinking(Context context, long videoId) {
        ContentResolver cr = context.getContentResolver();
        String path = null;
        try (Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] { VideoStore.MediaColumns.DATA }, BaseColumns._ID + "=?",
                new String[] { String.valueOf(videoId) }, null)) {
            if (c != null && c.moveToFirst()) path = c.getString(0);
        }
        String key = seriesKey(path);
        if (key == null) return 0;

        List<Long> ids = new ArrayList<>();
        try (Cursor c = cr.query(VideoStore.Video.Media.EXTERNAL_CONTENT_URI,
                new String[] { BaseColumns._ID, VideoStore.MediaColumns.DATA },
                VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID + " IN (0,"
                        + AutoScrapeService.SCRAPER_ID_AUTO_NOT_FOUND + ") AND " + WHERE_IN_FOLDER,
                folderArgs(path), null)) {
            while (c != null && c.moveToNext()) {
                long id = c.getLong(0);
                if (id != videoId && key.equals(seriesKey(c.getString(1)))) ids.add(id);
            }
        }

        ContentValues values = new ContentValues();
        values.put(VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID, "0");
        for (long id : ids) {
            sQueued.add(id);
            cr.update(VideoStore.Video.Media.EXTERNAL_CONTENT_URI, values, BaseColumns._ID + "=?",
                    new String[] { String.valueOf(id) });
        }
        if (log.isDebugEnabled()) log.debug("queueForLinking: {} siblings of {}", ids.size(), path);
        return ids.size();
    }
}

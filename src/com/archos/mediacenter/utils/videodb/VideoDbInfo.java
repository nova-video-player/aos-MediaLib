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

package com.archos.mediacenter.utils.videodb;

import java.io.File;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Parcel;
import android.os.Parcelable;
import android.provider.BaseColumns;

import com.archos.filecorelibrary.FileUtils;
import com.archos.mediaprovider.video.VideoStore;
import com.archos.mediascraper.BaseTags;
import com.archos.mediascraper.EpisodeTags;
import com.archos.mediascraper.MovieTags;
import com.archos.mediascraper.ScrapeDetailResult;
import com.archos.mediascraper.ScrapeStatus;
import com.archos.mediascraper.ShowTags;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class VideoDbInfo implements Parcelable {

    private static final Logger log = LoggerFactory.getLogger(VideoDbInfo.class);

    public VideoDbInfo() {}

    public VideoDbInfo(String path) {
        setPath(path);
    }


    public VideoDbInfo(Uri uri) {
        setFile(uri);
    }

    public void setPath(String path) {
            uri = Uri.parse(path);
    }

    public void setFile(Uri uri) {
        this.uri = uri;
    }
    public int scraperId = -1;
    public long id = -1;
    public Uri uri = null;
    public String title = null;
    public int duration = -1;
    public int resume = -1;
    public int bookmark = -1;
    public int audioTrack = -1;
    public int subtitleTrack = -1;
    public int subtitleDelay = 0;
    public int subtitleRatio = 0;
    public String subtitleLanguage = null;
    public long lastTimePlayed = -1;
    public int nbSubtitles = 0;
    public boolean isScraped = false;
    public ScrapeStatus scrapeStatus = null;
    public boolean isShow = false;
    public String scraperTitle = null;
    public String scraperCover = null;
    public int scraperEpisodeNr = -1;
    public int scraperSeasonNr = -1;
    public String scraperEpisodeName = null;
    public String scraperMovieId = null;
    public String scraperShowId = null;
    public String scraperEpisodeId = null;
    public String scraperMovieImdbId = null;
    public String scraperShowImdbId = null;
    public String scraperOriginalLanguage = null;
    public String scraperTitleLanguage = null;
    public int traktSeen = -1;
    public long providerCreditsMs;
    public long providerDurationMs;

    public long cachedCredits(long duration) {
        return duration <= 0 || duration == providerDurationMs ? providerCreditsMs : 0;
    }

    public long creditsStartMs = -1; // -1 legacy row, 0 evaluated without a marker
    public String watchSession;
    public long watchRevision;
    public String resumeAccount;
    public int traktLibrary = -1;
    public int traktResume = 0; // a negative value means -> has been set but not synchronized with trakt
    public int videoStereo = -1;
    public int videoDefinition = -1;
    public int scraperCollectionID = -1;
    public int scraperMovieYear = -1;

    public static final Uri URI = VideoStore.Video.Media.EXTERNAL_CONTENT_URI;
    public static final String SELECTION_ID = BaseColumns._ID + "=?";
    public static final String SELECTION_PATH = VideoStore.MediaColumns.DATA + "=?";

    public static final String[] COLUMNS = {
            BaseColumns._ID,                                            //  0
            VideoStore.MediaColumns.DATA,                               //  1
            VideoStore.MediaColumns.TITLE,                              //  2
            VideoStore.Video.VideoColumns.DURATION,                     //  3
            VideoStore.Video.VideoColumns.BOOKMARK,                     //  4
            VideoStore.Video.VideoColumns.ARCHOS_BOOKMARK,              //  5
            VideoStore.Video.VideoColumns.ARCHOS_PLAYER_PARAMS,         //  6
            VideoStore.Video.VideoColumns.ARCHOS_PLAYER_SUBTITLE_DELAY, //  7
            VideoStore.Video.VideoColumns.ARCHOS_PLAYER_SUBTITLE_RATIO, //  8
            VideoStore.Video.VideoColumns.ARCHOS_NUMBER_OF_SUBTITLE_TRACKS, // 9
            VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED,      //  10
            VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN,            //  11
            VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY,         //  12
            VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME,            //	13
            VideoStore.Video.VideoColumns.ARCHOS_VIDEO_STEREO,          //  14
            VideoStore.Video.VideoColumns.ARCHOS_VIDEO_DEFINITION,      //  15
            VideoStore.Video.VideoColumns.ARCHOS_SUBTITLE_LANGUAGE,     //  16
            // scraper infos
            VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE,    // 17
            VideoStore.Video.VideoColumns.SCRAPER_TITLE,                // 18
            VideoStore.Video.VideoColumns.SCRAPER_COVER,                // 19
            VideoStore.Video.VideoColumns.SCRAPER_E_EPISODE,            // 20
            VideoStore.Video.VideoColumns.SCRAPER_E_SEASON,             // 21
            VideoStore.Video.VideoColumns.SCRAPER_E_NAME,               // 22
            VideoStore.Video.VideoColumns.SCRAPER_M_ONLINE_ID,          // 23
            VideoStore.Video.VideoColumns.SCRAPER_S_ONLINE_ID,          // 24
            VideoStore.Video.VideoColumns.SCRAPER_E_ONLINE_ID,          // 25
            VideoStore.Video.VideoColumns.ARCHOS_MEDIA_SCRAPER_ID,      // 26
            VideoStore.Video.VideoColumns.SCRAPER_C_ID,                 // 27
            VideoStore.Video.VideoColumns.SCRAPER_M_IMDB_ID,            // 28
            VideoStore.Video.VideoColumns.SCRAPER_S_IMDB_ID,            // 29
            VideoStore.Video.VideoColumns.SCRAPER_ORIGINAL_LANGUAGE,    // 30
            VideoStore.Video.VideoColumns.SCRAPER_TITLE_LANGUAGE,       // 31
            VideoStore.Video.VideoColumns.CREDITS_START_MS,
            VideoStore.Video.VideoColumns.WATCH_SESSION,
            VideoStore.Video.VideoColumns.WATCH_REVISION,
            VideoStore.Video.VideoColumns.RESUME_ACCOUNT,
            VideoStore.Video.VideoColumns.PROVIDER_CREDITS_MS,
            VideoStore.Video.VideoColumns.PROVIDER_DURATION_MS,
            VideoStore.Video.VideoColumns.SCRAPER_M_YEAR,
    };

    public static final int IDX_ID =                     0;
    public static final int IDX_DATA =                   1;
    public static final int IDX_TITLE =                  2;
    public static final int IDX_DURATION =               3;
    public static final int IDX_BOOKMARK =               4;
    public static final int IDX_ARCHOS_BOOKMARK =        5;
    public static final int IDX_PLAYER_PARAMS =          6;
    public static final int IDX_SUBTITLE_DELAY =         7;
    public static final int IDX_SUBTITLE_RATIO =         8;
    public static final int IDX_NB_SUBTITLES =           9;
    public static final int IDX_LAST_TIME_PLAYED =      10;
    public static final int IDX_TRAKT_SEEN =            11;
    public static final int IDX_TRAKT_LIBRARY =         12;
    public static final int IDX_TRAKT_RESUME =			13;
    public static final int IDX_VIDEO_STEREO =          14;
    public static final int IDX_VIDEO_DEFINITION =      15;
    public static final int IDX_SUBTITLE_LANGUAGE =     16;
    public static final int IDX_SCRAPER_TYPE =          17;
    public static final int IDX_SCRAPER_TITLE =         18;
    public static final int IDX_SCRAPER_COVER =         19;
    public static final int IDX_SCRAPER_EPISODE_NR =    20;
    public static final int IDX_SCRAPER_SEASON_NR =     21;
    public static final int IDX_SCRAPER_EPISODE_NAME =  22;
    public static final int IDX_SCRAPER_M_ONLINE_ID =   23;
    public static final int IDX_SCRAPER_S_ONLINE_ID =   24;
    public static final int IDX_SCRAPER_E_ONLINE_ID =   25;
    public static final int IDX_SCRAPER_ID =            26;
    public static final int IDX_SCRAPER_M_COLLECTION_ID = 27;
    public static final int IDX_SCRAPER_M_IMDB_ID =     28;
    public static final int IDX_SCRAPER_S_IMDB_ID =     29;
    public static final int IDX_SCRAPER_ORIGINAL_LANGUAGE = 30;
    public static final int IDX_SCRAPER_TITLE_LANGUAGE = 31;
    private static final int IDX_CREDITS_START_MS = 32;
    private static final int IDX_WATCH_SESSION = 33;
    private static final int IDX_WATCH_REVISION = 34;
    private static final int IDX_RESUME_ACCOUNT = 35;
    private static final int IDX_PROVIDER_CREDITS_MS = 36;
    private static final int IDX_PROVIDER_DURATION_MS = 37;
    private static final int IDX_SCRAPER_M_YEAR = 38;

    public static VideoDbInfo fromId(ContentResolver cr, long id) {
        if (id >= 0) {
            String[] selectionArgs = { String.valueOf(id) };
            return fromArgs(cr, SELECTION_ID, selectionArgs);
        }
        return null;
    }

    public static VideoDbInfo fromUri(ContentResolver cr, Uri uri) {
        if (uri == null) return null;
        String rawPath = uri.toString();
        VideoDbInfo result = fromArgs(cr, SELECTION_PATH, new String[] { rawPath });
        if (result == null) {
            String mediaDbPath = FileUtils.getMediaDbPath(uri);
            if (!mediaDbPath.equals(rawPath)) {
                result = fromArgs(cr, SELECTION_PATH, new String[] { mediaDbPath });
            }
        }
        return result;
    }

    private static VideoDbInfo fromArgs(ContentResolver cr, String selection, String[] selectionArgs) {
        VideoDbInfo result = null;
        Cursor c = cr.query(URI, COLUMNS, selection, selectionArgs, null);
        if (c != null) {
            result = fromCursor(c,true);
            c.close();
        }
        return result;
    }

    public static VideoDbInfo fromParams(String path, int resume, int bookmark, int duration,
            int audioTrack, int subtitleTrack, int subtitleDelay, int subtitleRatio) {
        VideoDbInfo result = new VideoDbInfo(path);
        result.duration = duration;
        result.resume = resume;
        result.bookmark = bookmark;
        result.audioTrack = audioTrack;
        result.subtitleTrack = subtitleTrack;
        result.subtitleDelay = subtitleDelay;
        result.subtitleRatio = subtitleRatio;

        return result;
    }

    /** Note: does not close the cursor so it can be used with a Loader */
    public static VideoDbInfo fromCursor(Cursor c, boolean shouldMoveToNext) {
        VideoDbInfo result = null;
        boolean moveToNext = true;
        if(shouldMoveToNext)
        	moveToNext= c.moveToNext();
        if (c != null && moveToNext) {
            result = new VideoDbInfo(c.getString(IDX_DATA));
            result.id = c.getLong(IDX_ID);
            result.title = c.getString(IDX_TITLE);
            result.duration = c.getInt(IDX_DURATION);
            result.resume = c.getInt(IDX_BOOKMARK);
            result.bookmark = c.getInt(IDX_ARCHOS_BOOKMARK);
            result.lastTimePlayed = c.getLong(IDX_LAST_TIME_PLAYED);
            int playerParams = c.getInt(IDX_PLAYER_PARAMS);
            // ensure that audioTrack is -1 if not played before (playParams is 0 if not played before but 0 could be a valid audioTrack if played before)
            if (result.lastTimePlayed > 0) result.audioTrack = VideoStore.paramsToAudioTrack(playerParams);
            else result.audioTrack = -1;
            if (log.isDebugEnabled()) log.debug("fromCursor: lastTimePlayed={}, playerParams={}, paramsToAudioTrack={}, audioTrack={}", result.lastTimePlayed, playerParams, VideoStore.paramsToAudioTrack(playerParams), result.audioTrack);
            // ensure that audioTrack is -1 if not played before (playParams is 0 if not played before but 0 could be a valid audioTrack if played before)
            if (result.lastTimePlayed > 0) result.subtitleTrack = VideoStore.paramsToSubtitleTrack(playerParams);
            else result.subtitleTrack = -1;
            if (log.isDebugEnabled()) log.debug("fromCursor: result.lastTimePlayed={}, playerParams={}, paramsToSubtitleTrack={}, subtitleTrack={}", result.lastTimePlayed, playerParams, VideoStore.paramsToSubtitleTrack(playerParams), result.subtitleTrack);
            result.subtitleDelay = c.getInt(IDX_SUBTITLE_DELAY);
            result.subtitleRatio = c.getInt(IDX_SUBTITLE_RATIO);
            result.subtitleLanguage = c.getString(IDX_SUBTITLE_LANGUAGE);
            result.nbSubtitles = c.getInt(IDX_NB_SUBTITLES);
            result.traktSeen = c.getInt(IDX_TRAKT_SEEN);
            result.providerCreditsMs = c.getLong(IDX_PROVIDER_CREDITS_MS);
            result.providerDurationMs = c.getLong(IDX_PROVIDER_DURATION_MS);
            result.creditsStartMs = c.getLong(IDX_CREDITS_START_MS);
            result.watchSession = c.getString(IDX_WATCH_SESSION);
            result.watchRevision = c.getLong(IDX_WATCH_REVISION);
            result.resumeAccount = c.getString(IDX_RESUME_ACCOUNT);
            result.traktLibrary = c.getInt(IDX_TRAKT_LIBRARY);
            result.traktResume = c.getInt(IDX_TRAKT_RESUME);
            result.videoStereo = c.getInt(IDX_VIDEO_STEREO);
            result.videoDefinition = c.getInt(IDX_VIDEO_DEFINITION);
            int scraperType = c.getInt(IDX_SCRAPER_TYPE);
            result.scraperId = c.getInt(IDX_SCRAPER_ID);
            result.isScraped = scraperType > 0;
            if (result.isScraped)
                result.scrapeStatus = ScrapeStatus.OKAY;
            result.isShow = scraperType == BaseTags.TV_SHOW;
            result.scraperTitle = c.getString(IDX_SCRAPER_TITLE);
            result.scraperCover = c.getString(IDX_SCRAPER_COVER);
            result.scraperEpisodeNr = c.getInt(IDX_SCRAPER_EPISODE_NR);
            result.scraperSeasonNr = c.getInt(IDX_SCRAPER_SEASON_NR);
            result.scraperEpisodeName = c.getString(IDX_SCRAPER_EPISODE_NAME);
            result.scraperMovieId = c.getString(IDX_SCRAPER_M_ONLINE_ID);
            result.scraperShowId = c.getString(IDX_SCRAPER_S_ONLINE_ID);
            result.scraperEpisodeId = c.getString(IDX_SCRAPER_E_ONLINE_ID);
            result.scraperMovieImdbId = c.getString(IDX_SCRAPER_M_IMDB_ID);
            result.scraperShowImdbId = c.getString(IDX_SCRAPER_S_IMDB_ID);
            result.scraperOriginalLanguage = c.getString(IDX_SCRAPER_ORIGINAL_LANGUAGE);
            result.scraperTitleLanguage = c.getString(IDX_SCRAPER_TITLE_LANGUAGE);
            result.scraperCollectionID = c.getInt(IDX_SCRAPER_M_COLLECTION_ID);
            result.scraperMovieYear = c.getInt(IDX_SCRAPER_M_YEAR);
        }
        return result;
    }

    public void updateFromScraper(ScrapeDetailResult result) {
        if (result != null) {
            scrapeStatus = result.status;
            if (result.tag != null) {
                isScraped = true; // at least if you called tags.save()
                isShow = result.tag instanceof EpisodeTags; // there is not getType() or so..
                scraperTitle = result.tag.getTitle();       // for episodes, we may need to add show title
                File cover = result.tag.getCover(); // might work, not sure, covers was complicated
                if (cover != null)
                    scraperCover = cover.getPath();
                if (isShow) {
                    EpisodeTags etags = (EpisodeTags) result.tag;
                    scraperEpisodeNr = etags.getEpisode();
                    scraperSeasonNr = etags.getSeason();
                    // show title is inside showtags inside episode tags
                    ShowTags showTags = etags.getShowTags();
                    if (showTags != null) {
                        scraperTitle = showTags.getTitle();
                        scraperShowId = String.valueOf(showTags.getOnlineId());
                    }
                    scraperEpisodeName = etags.getTitle();
                    scraperEpisodeId = String.valueOf(etags.getOnlineId());
                } else {
                    scraperMovieId = String.valueOf(result.tag.getOnlineId());
                    if (result.tag instanceof MovieTags) {
                        scraperMovieYear = ((MovieTags) result.tag).getYear();
                    }
                }
            }
        }
    }

    public ContentValues toContentValues() {
        ContentValues values = new ContentValues();

        if (bookmark != 1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_BOOKMARK, bookmark);

        if (resume != 1)
            values.put(VideoStore.Video.VideoColumns.BOOKMARK, resume);

        if (duration > 0)
            values.put(VideoStore.Video.VideoColumns.DURATION, duration);
        if (lastTimePlayed > 0)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_LAST_TIME_PLAYED, lastTimePlayed);

        if (subtitleTrack >= 0 && audioTrack >= 0) {
            int archosParams = VideoStore.paramsFromTracks(audioTrack, subtitleTrack);
            values.put(VideoStore.Video.VideoColumns.ARCHOS_PLAYER_PARAMS, archosParams);
        }

        if (subtitleDelay >= 0)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_PLAYER_SUBTITLE_DELAY, subtitleDelay);

        if (subtitleRatio >= 0)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_PLAYER_SUBTITLE_RATIO, subtitleRatio);

        // Always write subtitleLanguage, even if null, to keep DB in sync with in-memory state
        if (subtitleLanguage != null && !subtitleLanguage.isEmpty())
            values.put(VideoStore.Video.VideoColumns.ARCHOS_SUBTITLE_LANGUAGE, subtitleLanguage);
        else
            values.putNull(VideoStore.Video.VideoColumns.ARCHOS_SUBTITLE_LANGUAGE);

        if (nbSubtitles > 0)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_NUMBER_OF_SUBTITLE_TRACKS, nbSubtitles);
        if (traktSeen != -1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_SEEN, traktSeen);
        if (traktLibrary != -1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_LIBRARY, traktLibrary);
        if (traktResume != -1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_TRAKT_RESUME, traktResume);

        if (videoStereo != -1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_VIDEO_STEREO, videoStereo);

        if (videoDefinition != -1)
            values.put(VideoStore.Video.VideoColumns.ARCHOS_VIDEO_DEFINITION, videoDefinition);

        return values;
    }

    public VideoDbInfo(VideoDbInfo another) {
        id = another.id;
        uri = another.uri;
        title = another.title;
        duration = another.duration;
        resume = another.resume;
        bookmark = another.bookmark;
        audioTrack = another.audioTrack;
        subtitleTrack = another.subtitleTrack;
        subtitleDelay = another.subtitleDelay;
        subtitleRatio = another.subtitleRatio;
        subtitleLanguage = another.subtitleLanguage;
        lastTimePlayed = another.lastTimePlayed;
        nbSubtitles = another.nbSubtitles;
        isScraped = another.isScraped;
        scrapeStatus = another.scrapeStatus;
        isShow = another.isShow;
        scraperTitle = another.scraperTitle;
        scraperCover = another.scraperCover;
        scraperEpisodeNr = another.scraperEpisodeNr;
        scraperSeasonNr = another.scraperSeasonNr;
        scraperEpisodeName = another.scraperEpisodeName;
        scraperMovieId = another.scraperMovieId;
        scraperShowId = another.scraperShowId;
        scraperEpisodeId = another.scraperEpisodeId;
        traktSeen = another.traktSeen;
        traktLibrary = another.traktLibrary;
        traktResume = another.traktResume;
        videoStereo = another.videoStereo;
        videoDefinition = another.videoDefinition;
        scraperCollectionID = another.scraperCollectionID;
        scraperMovieYear = another.scraperMovieYear;
        scraperOriginalLanguage = another.scraperOriginalLanguage;
        scraperTitleLanguage = another.scraperTitleLanguage;
        creditsStartMs = another.creditsStartMs;
        providerCreditsMs = another.providerCreditsMs;
        providerDurationMs = another.providerDurationMs;
        watchSession = another.watchSession;
        watchRevision = another.watchRevision;
        resumeAccount = another.resumeAccount;
    }

    @SuppressWarnings("deprecation") // readParcelable: API 33+ branch uses typed form; else branch suppressed
    public VideoDbInfo(Parcel in) {
        id = in.readLong();
        if (Build.VERSION.SDK_INT >= 33) {
            uri = in.readParcelable(Uri.class.getClassLoader(), Uri.class);
        } else {
            uri = in.readParcelable(Uri.class.getClassLoader());
        }
        title = in.readString();
        duration = in.readInt();
        resume = in.readInt();
        bookmark = in.readInt();
        audioTrack = in.readInt();
        subtitleTrack = in.readInt();
        subtitleDelay = in.readInt();
        subtitleRatio = in.readInt();
        subtitleLanguage = in.readString();
        lastTimePlayed = in.readLong();
        nbSubtitles = in.readInt();
        isScraped = in.readByte() != 0;
        int ordinal = in.readInt();
        scrapeStatus = ordinal >= 0 ? ScrapeStatus.values()[ordinal] : null;
        isShow = in.readByte() != 0;
        scraperTitle = in.readString();
        scraperCover = in.readString();
        scraperEpisodeNr = in.readInt();
        scraperSeasonNr = in.readInt();
        scraperEpisodeName = in.readString();
        scraperMovieId = in.readString();
        scraperShowId = in.readString();
        scraperEpisodeId = in.readString();
        traktSeen = in.readInt();
        traktLibrary = in.readInt();
        traktResume = in.readInt();
        videoStereo = in.readInt();
        videoDefinition = in.readInt();
        scraperCollectionID = in.readInt();
        scraperOriginalLanguage = in.readString();
        scraperTitleLanguage = in.readString();
        creditsStartMs = in.readLong();
        providerCreditsMs = in.readLong();
        providerDurationMs = in.readLong();
        watchSession = in.readString();
        watchRevision = in.readLong();
        resumeAccount = in.readString();
        scraperMovieYear = in.readInt();
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeLong(id);
        dest.writeParcelable(uri, flags);
        dest.writeString(title);
        dest.writeInt(duration);
        dest.writeInt(resume);
        dest.writeInt(bookmark);
        dest.writeInt(audioTrack);
        dest.writeInt(subtitleTrack);
        dest.writeInt(subtitleDelay);
        dest.writeInt(subtitleRatio);
        dest.writeString(subtitleLanguage);
        dest.writeLong(lastTimePlayed);
        dest.writeInt(nbSubtitles);
        dest.writeByte((byte)(isScraped ? 1 : 0));
        dest.writeInt(scrapeStatus != null ? scrapeStatus.ordinal() : -1);
        dest.writeByte((byte)(isShow ? 1 : 0));
        dest.writeString(scraperTitle);
        dest.writeString(scraperCover);
        dest.writeInt(scraperEpisodeNr);
        dest.writeInt(scraperSeasonNr);
        dest.writeString(scraperEpisodeName);
        dest.writeString(scraperMovieId);
        dest.writeString(scraperShowId);
        dest.writeString(scraperEpisodeId);
        dest.writeInt(traktSeen);
        dest.writeInt(traktLibrary);
        dest.writeInt(traktResume);
        dest.writeInt(videoStereo);
        dest.writeInt(videoDefinition);
        dest.writeInt(scraperCollectionID);
        dest.writeString(scraperOriginalLanguage);
        dest.writeString(scraperTitleLanguage);
        dest.writeLong(creditsStartMs);
        dest.writeLong(providerCreditsMs);
        dest.writeLong(providerDurationMs);
        dest.writeString(watchSession);
        dest.writeLong(watchRevision);
        dest.writeString(resumeAccount);
        dest.writeInt(scraperMovieYear);
    }

    public static final Parcelable.Creator<VideoDbInfo> CREATOR = new Parcelable.Creator<VideoDbInfo>() {
        public VideoDbInfo createFromParcel(Parcel in) {
            return new VideoDbInfo(in);
        }
        public VideoDbInfo[] newArray(int size) {
            return new VideoDbInfo[size];
        }
    };
}

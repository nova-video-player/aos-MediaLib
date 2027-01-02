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

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.provider.BaseColumns;
import android.provider.MediaStore.Files.FileColumns;

import com.archos.mediaprovider.ArchosMediaCommon;
import com.archos.mediaprovider.CustomCursorFactory;
import com.archos.mediaprovider.SQLiteUtils;
import com.archos.mediaprovider.DeleteOnDowngradeSQLiteOpenHelper;
import com.archos.mediaprovider.video.VideoStore.MediaColumns;
import com.archos.mediaprovider.video.VideoStore.Video.VideoColumns;
import com.archos.mediascraper.ScraperImage;
import com.archos.mediascraper.ScraperImage.Type;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Creates the video database
 */
public class VideoOpenHelper extends DeleteOnDowngradeSQLiteOpenHelper {
    private static final Logger log = LoggerFactory.getLogger(VideoOpenHelper.class);

    // that is what onCreate creates
    private static final int DATABASE_CREATE_VERSION = 36; // initial version for v1.0 of nova (archos was 10)
    // that is the current version
    private static final int DATABASE_VERSION = 68;
    private static final String DATABASE_NAME = "media.db";

    // (Integer.MAX_VALUE / 2) rounded to human readable form
    /* package */ static final long SCANNED_ID_OFFSET = ArchosMediaCommon.SCANNED_ID_OFFSET;

    /* ---------------------------------------------------------------------- */
    /* --                 GENERAL files database part                         */
    /* ---------------------------------------------------------------------- */

    // files table defined later
    public static final String FILES_TABLE_NAME = "files";

    // ------------- ---##[ Imported Files       ]## ---------------------------
    // files_import table holds the imported data, but updates data in files table
    public static final String FILES_IMPORT_TABLE_NAME = "files_import";
    private static final String CREATE_FILES_IMPORT_TABLE_V21 =
            "CREATE TABLE " + FILES_IMPORT_TABLE_NAME + " (\n" +
            "    local_id            INTEGER PRIMARY KEY AUTOINCREMENT,\n" +
            "    inserted            INTEGER DEFAULT ( strftime( '%s', 'now' )  ),\n" +
            // ON CONFLICT REPLACE is the magic that allows to simply overwrite data
            "    _id                 INTEGER UNIQUE ON CONFLICT REPLACE,\n" +
            // ON CONFLICT REPLACE for _data as well since files can change id
            "    _data               TEXT UNIQUE ON CONFLICT REPLACE,\n" +
            "    _display_name       TEXT,\n" +
            "    _size               INTEGER,\n" +
            "    date_added          INTEGER,\n" +
            "    date_modified       INTEGER,\n" +
            "    bucket_id           TEXT,\n" +
            "    bucket_display_name TEXT,\n" +
            "    format              INTEGER,\n" +
            "    parent              INTEGER,\n" +
            "    storage_id          INTEGER,\n" +
            "    volume_hidden       INTEGER DEFAULT (0)\n" +
            ")";
    // trigger to insert + update the corresponding entry in files after inserting
    // or replacing data in files_import
    private static final String CREATE_FILES_IMPORT_TRIGGER_INSERT_V21 =
            "CREATE TRIGGER IF NOT EXISTS after_insert_files_import " +
            "AFTER INSERT ON " + FILES_IMPORT_TABLE_NAME + " " +
            "BEGIN \n"+
                "INSERT INTO " + FILES_TABLE_NAME + "(_data) VALUES (NEW._data);\n" +
                "UPDATE " + FILES_TABLE_NAME + " SET\n" +
                "_id = NEW._id , \n" +
                "remote_id = NEW._id , \n" +
                "_display_name = NEW._display_name , \n" +
                "_size = NEW._size , \n" +
                "date_added = NEW.date_added , \n" +
                "date_modified = NEW.date_modified , \n" +
                "bucket_id = NEW.bucket_id , \n" +
                "bucket_display_name = NEW.bucket_display_name , \n" +
                "format = NEW.format , \n" +
                "parent = NEW.parent , \n" +
                "storage_id = NEW.storage_id , \n" +
                "Archos_smbserver = 0 , \n" +
                "volume_hidden = 0\n" + // NEW - set hidden to false
                "WHERE _data=NEW._data;\n" +
             "END";
    // trigger to delete from files table if the corresponding id was deleted in files_import
    private static final String CREATE_FILES_IMPORT_TRIGGER_DELETE_V20 =
            "CREATE TRIGGER IF NOT EXISTS after_delete_files_import " +
            "AFTER DELETE ON " + FILES_IMPORT_TABLE_NAME + " " +
            "BEGIN "+
                "DELETE FROM " + FILES_TABLE_NAME + " WHERE _data=OLD._data; "+
             "END";
    // forwards updates of volume hidden to files table
    private static final String CREATE_FILES_IMPORT_TRIGGER_UPDATE_V21 =
            "CREATE TRIGGER IF NOT EXISTS after_update_files_import " +
            "AFTER UPDATE OF volume_hidden ON " + FILES_IMPORT_TABLE_NAME + " " +
            "BEGIN "+
                "UPDATE " + FILES_TABLE_NAME + " SET volume_hidden = NEW.volume_hidden WHERE _id = OLD._id; "+
             "END";

    /**
     * View that when inserted a storage_id hides data for that volume.
     * Queries on that view lists all the storage_ids that exist in files_import.
     **/
    public static final String HIDE_VOLUMES_VIEW_NAME = "hide_volume_cmd";
    private static final String CREATE_HIDE_VOLUMES_VIEW =
            "CREATE VIEW " + HIDE_VOLUMES_VIEW_NAME + " AS SELECT DISTINCT storage_id FROM " + FILES_IMPORT_TABLE_NAME;
    private static final String CREATE_HIDE_VOLUMES_TRIGGER =
            "CREATE TRIGGER hide_volume_cmd_trigger INSTEAD OF INSERT ON " + HIDE_VOLUMES_VIEW_NAME + " \n" +
            "BEGIN\n" +
            // delete all files that are already hidden and have that state since at least a month
            "    DELETE FROM " + FILES_IMPORT_TABLE_NAME + " WHERE storage_id = NEW.storage_id AND volume_hidden > 0 AND volume_hidden < strftime('%s', 'now', '-1 month');\n" +
            // then set all visible files to hidden
            "    UPDATE " + FILES_IMPORT_TABLE_NAME + " SET volume_hidden = strftime('%s', 'now') WHERE volume_hidden == 0 AND storage_id == NEW.storage_id;\n" + 
            "END";
    // V57: expiry cleanup is explicit and batched in VideoStoreImportImpl.
    private static final String CREATE_HIDE_VOLUMES_TRIGGER_V57 =
            "CREATE TRIGGER hide_volume_cmd_trigger INSTEAD OF INSERT ON " + HIDE_VOLUMES_VIEW_NAME + " \n" +
            "BEGIN\n" +
            "    UPDATE " + FILES_IMPORT_TABLE_NAME + " SET volume_hidden = strftime('%s', 'now') WHERE volume_hidden == 0 AND storage_id == NEW.storage_id;\n" +
            "END";
    // ------------- ---##[ Scanned Files (SMB)  ]## ---------------------------
    // files_scanned holds data for network scanned files, but updates data in files table
    public static final String FILES_SCANNED_TABLE_NAME = "files_scanned";
    // V18 drops the UNIQUE contraint on _data
    private static final String CREATE_FILES_SCANNED_TABLE_V32 =
            "CREATE TABLE " + FILES_SCANNED_TABLE_NAME + " (\n" +
            // debugging
            "    inserted            INTEGER DEFAULT ( strftime( '%s', 'now' ) ),\n" +
            // data, _id + magic number used to avoid conflicts in files table
            "    _id                 INTEGER PRIMARY KEY AUTOINCREMENT,\n" +
            "    _data               TEXT,\n" +
            "    _display_name       TEXT,\n" +
            "    _size               INTEGER,\n" +
            "    date_added          INTEGER DEFAULT ( strftime( '%s', 'now' )  ),\n" +
            "    date_modified       INTEGER,\n" +
            "    mime_type           TEXT,\n" + // ++
            "    title               TEXT,\n" + // ++
            "    media_type          INTEGER,\n" + // ++
            "    bucket_id           TEXT,\n" +
            "    bucket_display_name TEXT,\n" +
            "    format              INTEGER,\n" +
            "    parent              INTEGER DEFAULT ( -1 ),\n" +
            "    storage_id          INTEGER,\n" +
            "    Archos_smbserver    INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_videoStereo  INTEGER DEFAULT (0),\n" +
            "    Archos_videoDefinition INTEGER DEFAULT (0),\n" +
            VideoColumns.ARCHOS_UNIQUE_ID + " STRING DEFAULT (''),\n" +
            VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT + " STRING,\n" +
            VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT +" STRING\n" +
            ")";

    // trigger to insert + update the corresponding entry in files after inserting
    // or replacing data in files_scanned
    private static final String CREATE_FILES_SCANNED_TRIGGER_INSERT_V32 =
            "CREATE TRIGGER IF NOT EXISTS after_insert_files_scanned " +
            "AFTER INSERT ON " + FILES_SCANNED_TABLE_NAME + " " +
            "BEGIN " +
                // new entry with id + magic number, does nothing if entry exists
                "INSERT INTO " + FILES_TABLE_NAME + "(remote_id) VALUES (NEW._id + " + SCANNED_ID_OFFSET + ");" +
                // update files with data just inserted
                "UPDATE " + FILES_TABLE_NAME + " SET\n" +
                "_id = (NEW._id + " + SCANNED_ID_OFFSET + "), \n" +
                "_data = NEW._data , \n" +
                "_display_name = NEW._display_name , \n" +
                "_size = NEW._size , \n" +
                "date_added = NEW.date_added , \n" +
                "date_modified = NEW.date_modified , \n" +
                "mime_type = NEW.mime_type , \n" +
                "title = NEW.title , \n" +
                "media_type = NEW.media_type , \n" +
                "bucket_id = NEW.bucket_id , \n" +
                "bucket_display_name = NEW.bucket_display_name , \n" +
                "format = NEW.format , \n" +
                "parent = NEW.parent , \n" +
                "storage_id = NEW.storage_id , \n" +
                "Archos_smbserver = NEW.Archos_smbserver , \n" +
                "Archos_videoStereo = NEW.Archos_videoStereo , \n" +
                "Archos_videoDefinition = NEW.Archos_videoDefinition, \n" +
                VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT+" = NEW."+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT+", \n" + // new
                VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+" = NEW."+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+"\n" + // new
                "WHERE remote_id=(NEW._id + " + SCANNED_ID_OFFSET + ");" +
            "END";
    // trigger to delete from files_extra if the corresponding id was deleted in files_scanned
    private static final String CREATE_FILES_SCANNED_TRIGGER_DELETE =
            "CREATE TRIGGER IF NOT EXISTS after_delete_files_scanned " +
            "AFTER DELETE ON " + FILES_SCANNED_TABLE_NAME + " " +
            "BEGIN " +
                "DELETE FROM " + FILES_TABLE_NAME + " WHERE remote_id=(OLD._id + " + SCANNED_ID_OFFSET + ");" +
            "END";

    // indexes for network scanner performance optimization
    private static final String CREATE_FILES_SCANNED_IDX_UNIQUE_ID =
            "CREATE INDEX IF NOT EXISTS idx_archos_unique_id ON " + FILES_SCANNED_TABLE_NAME + "(archos_unique_id)";

    private static final String CREATE_FILES_SCANNED_IDX_DATA =
            "CREATE INDEX IF NOT EXISTS idx_data_prefix ON " + FILES_SCANNED_TABLE_NAME + "(_data)";


    // ------------- ---##[ All Files            ]## ---------------------------
    // files table holds all data that for each file that
    // is determined after scanning / importing
    private static final String CREATE_FILES_TABLE_V32 =
            "CREATE TABLE " + FILES_TABLE_NAME + " ( \n" +
            "    local_id                        INTEGER PRIMARY KEY AUTOINCREMENT,\n" +
            "    inserted                        INTEGER DEFAULT ( strftime( '%s', 'now' ) ),\n" +
            "    _id                             INTEGER UNIQUE ON CONFLICT REPLACE,\n" +
            // _data is now  UNIQUE ON CONFLICT IGNORE since that column is now used by
            // files_import to detect insert or updates of data
            "    _data                           TEXT UNIQUE ON CONFLICT IGNORE,\n" +
            "    _display_name                   TEXT,\n" +
            "    title                           TEXT,\n" +
            "    _size                           INTEGER,\n" +
            "    date_added                      INTEGER,\n" +
            "    date_modified                   INTEGER,\n" +
            "    bucket_id                       TEXT,\n" +
            "    bucket_display_name             TEXT,\n" +
            "    format                          INTEGER,\n" +
            "    parent                          INTEGER DEFAULT ( -1 ),\n" +
            "    storage_id                      INTEGER,\n" +
            "    Archos_smbserver                INTEGER DEFAULT ( 0 ), \n" +
            "    remote_id                       INTEGER UNIQUE ON CONFLICT IGNORE,\n" +
            "    scan_state                      INTEGER DEFAULT ( 0 ),\n" +
            "    mime_type                       TEXT,\n" +
            "    media_type                      INTEGER,\n" +
            "    is_drm                          INTEGER,\n" +
            "    title_key                       TEXT,\n" +
            "    artist_id                       INTEGER,\n" +
            "    composer                        TEXT,\n" +
            "    album_id                        INTEGER,\n" +
            "    artist                          TEXT,\n" +
            "    album                           TEXT,\n" +
            "    track                           INTEGER,\n" +
            "    number_of_tracks                INTEGER DEFAULT 1,\n" +
            // stupid CHECK ( year != 0 ) is gone for year
            "    year                            INTEGER,\n" +
            "    is_ringtone                     INTEGER,\n" +
            "    is_music                        INTEGER,\n" +
            "    is_alarm                        INTEGER,\n" +
            "    is_notification                 INTEGER,\n" +
            "    is_podcast                      INTEGER,\n" +
            "    album_artist                    TEXT,\n" +
            "    duration                        INTEGER,\n" +
            "    width                           INTEGER,\n" +
            "    height                          INTEGER,\n" +
            "    mini_thumb_data                 TEXT,\n" +
            "    mini_thumb_magic                INTEGER,\n" +
            "    bookmark                        INTEGER,\n" +
            "    Archos_favorite_track           INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_bookmark                 INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_lastTimePlayed           INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_playerParams             INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_playerSubtitleDelay      INTEGER DEFAULT ( 0 ),\n" +
            "    ArchosMediaScraper_id           INTEGER DEFAULT ( 0 ),\n" +
            "    ArchosMediaScraper_type         INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_numberOfSubtitleTracks   INTEGER DEFAULT ( -1 ),\n" +
            "    Archos_numberOfAudioTracks      INTEGER DEFAULT ( -1 ),\n" +
            "    Archos_sampleRate               INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_numberOfChannels         INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_audioWaveCodec           INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_audioBitRate             INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_videoFourCCCodec         INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_videoBitRate             INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_framesPerThousandSeconds INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_encodingProfile          TEXT    DEFAULT ( NULL ),\n" +
            "    Archos_playerSubtitleRatio      INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_thumbTry                 INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_hideFile                 INTEGER DEFAULT ( 0 ),\n" +
            "    Archos_title                    TEXT    DEFAULT ( NULL ),\n" +
            "    subtitle_count_ext INTEGER DEFAULT (0),\n" +
            "    autoscrape_status INTEGER DEFAULT (0)\n," +
            "    volume_hidden INTEGER DEFAULT (0)\n," +
            "    Archos_traktSeen INTEGER DEFAULT (0)\n," +
            "    Archos_traktLibrary INTEGER DEFAULT (0)\n," +
            "    Archos_videoStereo INTEGER DEFAULT (0)\n," +
            "    Archos_videoDefinition INTEGER DEFAULT (0),\n" +
            "    Archos_traktResume INTEGER DEFAULT (0),\n" +
            "    Archos_hiddenByUser INTEGER DEFAULT (0),\n" +
            VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT + " STRING,\n" +
            VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT + " STRING,\n" +
            VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT + " STRING,\n" +
            VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT +" STRING\n" +
            ")";


    private static final String CREATE_FILES_SCANNED_TRIGGER_UPDATE_URI =
            "CREATE TRIGGER after_update_uri_files_scanned " +
                    "AFTER UPDATE OF _data ON " + FILES_SCANNED_TABLE_NAME + " " +
                    "BEGIN " +
                    "UPDATE " + FILES_TABLE_NAME + " SET _data= NEW._data WHERE remote_id=(OLD._id + " + SCANNED_ID_OFFSET + ");" +
                    "END";

    private static final String CREATE_FILES_SCANNED_TRIGGER_STORAGE_ID =
            "CREATE TRIGGER after_update_storage_id_files_scanned " +
                    "AFTER UPDATE OF storage_id ON " + FILES_SCANNED_TABLE_NAME + " " +
                    "BEGIN " +
                    "UPDATE " + FILES_TABLE_NAME + " SET storage_id = NEW.storage_id;" +
                    "END";
    private static final String DROP_TRIGGER_STORAGE_ID =
            "DROP TRIGGER after_update_storage_id_files_scanned";

    // triggers to remove scraper data on scraper id change
    private static final String CREATE_FILES_TRIGGER_SCRAPER_MOVIE_CLEANUP =
            "CREATE TRIGGER scraper_movie_cleanup AFTER UPDATE OF ArchosMediaScraper_id ON " +
            FILES_TABLE_NAME + " WHEN OLD.ArchosMediaScraper_type=" + ScraperStore.SCRAPER_TYPE_MOVIE +
            " AND NEW.ArchosMediaScraper_id != OLD.ArchosMediaScraper_id " +
            "BEGIN " +
            "DELETE FROM movie WHERE _id = OLD.ArchosMediaScraper_id; " +
            "END";
    private static final String CREATE_FILES_TRIGGER_SCRAPER_EPISODE_CLEANUP =
            "CREATE TRIGGER scraper_episode_cleanup AFTER UPDATE OF ArchosMediaScraper_id ON " +
            FILES_TABLE_NAME + " WHEN OLD.ArchosMediaScraper_type=" + ScraperStore.SCRAPER_TYPE_SHOW +
            " AND NEW.ArchosMediaScraper_id != OLD.ArchosMediaScraper_id " +
            "BEGIN " +
            "DELETE FROM episode WHERE _id = OLD.ArchosMediaScraper_id; " +
            "END";
    /* VOB file detection to trigger code that hides unwanted vobs */
    // trigger to callback java VobHandler when a new vob is inserted
    private static final String CREATE_FILES_TRIGGER_VOB_INSERT =
            "CREATE TRIGGER vob_insert_import AFTER INSERT ON " + FILES_TABLE_NAME + " WHEN " +
            "NEW.bucket_id IS NOT NULL AND NEW.date_modified > 0 AND ( " +
            "NEW._data LIKE '%/vts!___!__.vob' ESCAPE '!' OR " +
            "NEW._data LIKE '%/video!_ts.vob' ESCAPE '!') " +
            "BEGIN INSERT INTO vob_insert(name) VALUES(NEW.bucket_id);END";
    private static final String DROP_FILES_TRIGGER_VOB_INSERT =
            "DROP TRIGGER IF EXISTS vob_insert_import";
    // trigger to callback java VobHandler when a vob is updated
    private static final String CREATE_FILES_TRIGGER_VOB_UPDATE =
            "CREATE TRIGGER vob_update_import AFTER UPDATE OF date_modified ON " + FILES_TABLE_NAME + " WHEN " +
            "NEW.date_modified > 0 AND (" +
            "NEW._data LIKE '%/vts!___!__.vob' ESCAPE '!' OR " +
            "NEW._data LIKE '%/video!_ts.vob' ESCAPE '!') " +
            "BEGIN INSERT INTO vob_insert(name) VALUES(NEW.bucket_id);END";
    private static final String DROP_FILES_TRIGGER_VOB_UPDATE =
            "DROP TRIGGER IF EXISTS vob_update_import";
    private static final String CREATE_FILES_TRIGGER_VOB_DELETE =
            "CREATE TRIGGER vob_delete_import AFTER DELETE ON " + FILES_TABLE_NAME + " WHEN " +
            "OLD._data LIKE '%/vts!___!__.vob' ESCAPE '!' OR " +
            "OLD._data LIKE '%/video!_ts.vob' ESCAPE '!' " +
            "BEGIN INSERT INTO vob_insert(name) VALUES(OLD.bucket_id);END";
    private static final String DROP_FILES_TRIGGER_VOB_DELETE =
            "DROP TRIGGER IF EXISTS vob_delete_import";
    // indices TODO: test how these affect performance, just copied from android db.
    private static final String CREATE_FILES_IDX_MEDIA_TYPE =
            "CREATE INDEX media_type_index ON " + FILES_TABLE_NAME + " (media_type)";
    private static final String CREATE_FILES_IDX_TITLE =
            "CREATE INDEX title_idx ON " + FILES_TABLE_NAME + " (title)";
    private static final String CREATE_FILES_IDX_PARENT =
            "CREATE INDEX parent_index ON " + FILES_TABLE_NAME + " (parent)";
    private static final String CREATE_FILES_IDX_BUCKET_NAME =
            "CREATE INDEX bucket_name ON " + FILES_TABLE_NAME + " (bucket_id, media_type, bucket_display_name)";
    private static final String CREATE_FILES_IDX_BUCKET_INDEX =
            "CREATE INDEX bucket_index ON " + FILES_TABLE_NAME + " (bucket_id, media_type" /*TODO ?? + ", datetaken"*/ + ", _id)";
    private static final String CREATE_FILES_IDX_PATH =
            "CREATE INDEX path_index ON " + FILES_TABLE_NAME + "(_data)";
    // should speed up most queries on Video that contain the typical Archos_hideFile = 0
    private static final String CREATE_FILES_HIDDEN_IDX =
            "CREATE INDEX files_hidden ON " + FILES_TABLE_NAME + " (volume_hidden, media_type, Archos_hideFile)";

    // ------------- ---##[ SMB Server mechanism ]## ---------------------------
    // smb_server table holds server identifier and active state
    // used to hide content from servers that are inactive
    public static final String SMB_SERVER_TABLE_NAME = "smb_server";
    private static final String CREATE_SMB_SERVER_TABLE =
            "CREATE TABLE " + SMB_SERVER_TABLE_NAME + "(" +
                    "_id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL DEFAULT 1," +
                    "_data TEXT UNIQUE NOT NULL," +
                    "last_seen INTEGER NOT NULL DEFAULT 0," +
                    "active INTEGER NOT NULL DEFAULT 0" +
                    ")";

    // smb_server_acitve view shows ids of active servers
    public static final String SMB_SERVER_ACTIVE_VIEW_NAME = "smb_server_acitve";
    private static final String CREATE_SMB_SERVER_ACTIVE_VIEW =
            "CREATE VIEW " + SMB_SERVER_ACTIVE_VIEW_NAME + " AS " +
            "SELECT _id AS Archos_smbserver FROM smb_server WHERE active != 0";

    /* ---------------------------------------------------------------------- */
    /* --                       VIDEO database part                           */
    /* ---------------------------------------------------------------------- */

    // ------------- ---##[ Video Files          ]## ---------------------------
    public static final String VIDEO_VIEW_NAME = "video";
    private static final String CREATE_VIDEO_VIEW_V32 =
            "CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
                    "    f._id,\n" +
                    "    _data,\n" +
                    "    _display_name,\n" +
                    "    _size,\n" +
                    "    mime_type,\n" +
                    "    date_added,\n" +
                    "    date_modified,\n" +
                    "    inserted,\n" +
                    "    coalesce( archos_title, title ) AS title,\n" +
                    "    title AS android_title,\n" +
                    "    archos_title,\n" +
                    "    duration,\n" +
                    "    artist,\n" +
                    "    album,\n" +
                    "    NULL AS resolution,\n" +
                    "    NULL AS description,\n" +
                    "    NULL AS isprivate,\n" +
                    "    NULL AS tags,\n" +
                    "    NULL AS category,\n" +
                    "    NULL AS language,\n" +
                    "    mini_thumb_data,\n" +
                    "    NULL AS latitude,\n" +
                    "    NULL AS longitude,\n" +
                    "    NULL AS datetaken,\n" +
                    "    mini_thumb_magic,\n" +
                    "    bucket_id,\n" +
                    "    bucket_display_name,\n" +
                    "    bookmark,\n" +
                    "    width,\n" +
                    "    height,\n" +
                    "    Archos_favorite_track,\n" +
                    "    Archos_bookmark,\n" +
                    "    Archos_lastTimePlayed,\n" +
                    "    Archos_playerParams,\n" +
                    "    Archos_playerSubtitleDelay,\n" +
                    "    ArchosMediaScraper_id,\n" +
                    "    ArchosMediaScraper_type,\n" +
                    "    Archos_numberOfSubtitleTracks,\n" +
                    "    subtitle_count_ext,\n" +
                    "    Archos_numberOfAudioTracks,\n" +
                    "    Archos_sampleRate,\n" +
                    "    Archos_numberOfChannels,\n" +
                    "    Archos_audioWaveCodec,\n" +
                    "    Archos_audioBitRate,\n" +
                    "    Archos_videoFourCCCodec,\n" +
                    "    Archos_videoBitRate,\n" +
                    "    Archos_framesPerThousandSeconds,\n" +
                    "    Archos_encodingProfile,\n" +
                    "    Archos_playerSubtitleRatio,\n" +
                    "    Archos_thumbTry,\n" +
                    "    Archos_hideFile,\n" +
                    "    Archos_hiddenByUser,\n" +  //NEW hidden by user feature
                    "    m._id AS m_id,\n" +
                    "    s._id AS s_id,\n" +
                    "    e._id AS e_id,\n" +
                    "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    name_movie AS m_name,\n" +
                    "    name_show AS s_name,\n" +
                    "    name_episode AS e_name,\n" +
                    "    season_episode AS e_season,\n" +
                    "    number_episode AS e_episode,\n" +
                    "    aired_episode AS e_aired,\n" +
                    "    premiered_show AS s_premiered,\n" +
                    "    year_movie AS m_year,\n" +
                    "    coalesce(rating_movie, rating_episode) AS rating,\n" +
                    "    rating_movie AS m_rating,\n" +
                    "    rating_episode AS e_rating,\n" +
                    "    rating_show AS s_rating,\n" +
                    "    coalesce(m_online_id, s_online_id) AS online_id,\n" +
                    "    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
                    "    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
                    "    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
                    "    m_online_id,\n" +
                    "    m_imdb_id,\n" +
                    "    m_content_rating,\n" +
                    "    s_online_id,\n" +
                    "    s_imdb_id,\n" +
                    "    s_content_rating,\n" +
                    "    e_online_id,\n" +
                    "    e_imdb_id,\n" +
                    "    coalesce(plot_movie, plot_episode) AS plot,\n" +
                    "    plot_movie AS m_plot,\n" +
                    "    plot_episode AS e_plot,\n" +
                    "    plot_show AS s_plot,\n" +
                    "    coalesce(m_actors, s_actors) AS actors,\n" +
                    "    m_actors,\n" +
                    "    s_actors,\n" +
                    "    e_actors,\n" +
                    "    coalesce(m_directors, e_directors) AS directors,\n" +
                    "    m_directors,\n" +
                    "    e_directors,\n" +
                    "    s_directors,\n" +
                    "    coalesce(m_genres, s_genres) AS genres,\n" +
                    "    m_genres,\n" +
                    "    s_genres,\n" +
                    "    coalesce(m_studios, s_studios) AS studios,\n" +
                    "    m_studios,\n" +
                    "    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
                    "    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
                    "    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
                    "    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
                    "    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
                    "    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
                    "    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
                    "    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
                    "    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
                    "    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
                    "    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
                    "    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
                    "    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
                    "    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
                    "    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
                    "    ep._id AS e_poster_id,\n" +
                    "    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
                    "    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
                    "    ep.s_po_large_url AS e_po_large_url,\n" +
                    "    ep.s_po_large_file AS e_po_large_file,\n" +
                    "    ep.s_po_season AS e_po_season,\n" +
                    "    sp._id AS s_poster_id,\n" +
                    "    sp.s_po_thumb_url,\n" +
                    "    sp.s_po_thumb_file,\n" +
                    "    sp.s_po_large_url,\n" +
                    "    sp.s_po_large_file,\n" +
                    "    sb._id AS s_backdrop_id,\n" +
                    "    sb.s_bd_thumb_url,\n" +
                    "    sb.s_bd_thumb_file,\n" +
                    "    sb.s_bd_large_url,\n" +
                    "    sb.s_bd_large_file,\n" +
                    "    mp._id AS m_poster_id,\n" +
                    "    mp.m_po_thumb_url,\n" +
                    "    mp.m_po_thumb_file,\n" +
                    "    mp.m_po_large_url,\n" +
                    "    mp.m_po_large_file,\n" +
                    "    mb._id AS m_backdrop_id,\n" +
                    "    mb.m_bd_thumb_url,\n" +
                    "    mb.m_bd_thumb_file,\n" +
                    "    mb.m_bd_large_url,\n" +
                    "    mb.m_bd_large_file,\n" +
                    "    autoscrape_status,\n" +
                    "    Archos_traktSeen,\n" +
                    "    Archos_traktLibrary,\n" +
                    "    Archos_videoStereo,\n" +
                    "    Archos_videoDefinition,\n" +
                    "    Archos_traktResume,\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
                    "    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+" \n"+
                    "FROM\n" +
                    "files AS f\n" +
                    "LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
                    "       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
                    "       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
                    "LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
                    "       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
                    "   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
                    "       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
                    "       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
                    "WHERE\n" +
                    "    volume_hidden == 0 AND\n" +
                    "    media_type == 3 AND\n" +
                    "    (Archos_smbserver == 0 OR\n" +
                    "    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";

	private static final String CREATE_VIDEO_VIEW_V37 =
			"CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
					"    f._id,\n" +
					"    _data,\n" +
					"    _display_name,\n" +
					"    _size,\n" +
					"    mime_type,\n" +
					"    date_added,\n" +
					"    date_modified,\n" +
					"    inserted,\n" +
					"    coalesce( archos_title, title ) AS title,\n" +
					"    title AS android_title,\n" +
					"    archos_title,\n" +
					"    duration,\n" +
					"    artist,\n" +
					"    album,\n" +
					"    NULL AS resolution,\n" +
					"    NULL AS description,\n" +
					"    NULL AS isprivate,\n" +
					"    NULL AS tags,\n" +
					"    NULL AS category,\n" +
					"    NULL AS language,\n" +
					"    mini_thumb_data,\n" +
					"    NULL AS latitude,\n" +
					"    NULL AS longitude,\n" +
					"    NULL AS datetaken,\n" +
					"    mini_thumb_magic,\n" +
					"    bucket_id,\n" +
					"    bucket_display_name,\n" +
					"    bookmark,\n" +
					"    width,\n" +
					"    height,\n" +
					"    Archos_favorite_track,\n" +
					"    Archos_bookmark,\n" +
					"    Archos_lastTimePlayed,\n" +
					"    Archos_playerParams,\n" +
					"    Archos_playerSubtitleDelay,\n" +
					"    ArchosMediaScraper_id,\n" +
					"    ArchosMediaScraper_type,\n" +
					"    Archos_numberOfSubtitleTracks,\n" +
					"    subtitle_count_ext,\n" +
					"    Archos_numberOfAudioTracks,\n" +
					"    Archos_sampleRate,\n" +
					"    Archos_numberOfChannels,\n" +
					"    Archos_audioWaveCodec,\n" +
					"    Archos_audioBitRate,\n" +
					"    Archos_videoFourCCCodec,\n" +
					"    Archos_videoBitRate,\n" +
					"    Archos_framesPerThousandSeconds,\n" +
					"    Archos_encodingProfile,\n" +
					"    Archos_playerSubtitleRatio,\n" +
					"    Archos_thumbTry,\n" +
					"    Archos_hideFile,\n" +
					"    Archos_hiddenByUser,\n" +  //NEW hidden by user feature
					"    m._id AS m_id,\n" +
					"    s._id AS s_id,\n" +
					"    e._id AS e_id,\n" +
					"    coalesce(name_movie, name_show) AS scraper_name,\n" +
					"    name_movie AS m_name,\n" +
					"    name_show AS s_name,\n" +
					"    name_episode AS e_name,\n" +
					"    season_episode AS e_season,\n" +
					"    number_episode AS e_episode,\n" +
					"    aired_episode AS e_aired,\n" +
					"    premiered_show AS s_premiered,\n" +
					"    year_movie AS m_year,\n" +
					"    coalesce(rating_movie, rating_episode) AS rating,\n" +
					"    rating_movie AS m_rating,\n" +
					"    rating_episode AS e_rating,\n" +
					"    rating_show AS s_rating,\n" +
					"    coalesce(m_online_id, s_online_id) AS online_id,\n" +
					"    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
					"    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
					"    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
					"    m_online_id,\n" +
					"    m_imdb_id,\n" +
					"    m_content_rating,\n" +
					"    s_online_id,\n" +
					"    s_imdb_id,\n" +
					"    s_content_rating,\n" +
					"    e_online_id,\n" +
					"    e_imdb_id,\n" +
					"    coalesce(plot_movie, plot_episode) AS plot,\n" +
					"    plot_movie AS m_plot,\n" +
					"    plot_episode AS e_plot,\n" +
					"    plot_show AS s_plot,\n" +
					"    coalesce(m_actors, s_actors) AS actors,\n" +
					"    m_actors,\n" +
					"    s_actors,\n" +
					"    e_actors,\n" +
					"    coalesce(m_directors, e_directors) AS directors,\n" +
					"    m_directors,\n" +
					"    e_directors,\n" +
					"    s_directors,\n" +
					"    coalesce(m_genres, s_genres) AS genres,\n" +
					"    m_genres,\n" +
					"    s_genres,\n" +
					"    coalesce(m_studios, s_studios) AS studios,\n" +
					"    m_studios,\n" +
					"    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
					"    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
					"    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
					"    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
					"    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
					"    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
					"    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
					"    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
					"    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
					"    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
					"    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
					"    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
					"    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
					"    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
					"    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
					"    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
					"    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
					"    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
					"    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
					"    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
					"    ep._id AS e_poster_id,\n" +
					"    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
					"    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
					"    ep.s_po_large_url AS e_po_large_url,\n" +
					"    ep.s_po_large_file AS e_po_large_file,\n" +
					"    ep.s_po_season AS e_po_season,\n" +
					"    sp._id AS s_poster_id,\n" +
					"    sp.s_po_thumb_url,\n" +
					"    sp.s_po_thumb_file,\n" +
					"    sp.s_po_large_url,\n" +
					"    sp.s_po_large_file,\n" +
					"    sb._id AS s_backdrop_id,\n" +
					"    sb.s_bd_thumb_url,\n" +
					"    sb.s_bd_thumb_file,\n" +
					"    sb.s_bd_large_url,\n" +
					"    sb.s_bd_large_file,\n" +
					"    mp._id AS m_poster_id,\n" +
					"    mp.m_po_thumb_url,\n" +
					"    mp.m_po_thumb_file,\n" +
					"    mp.m_po_large_url,\n" +
					"    mp.m_po_large_file,\n" +
					"    mb._id AS m_backdrop_id,\n" +
					"    mb.m_bd_thumb_url,\n" +
					"    mb.m_bd_thumb_file,\n" +
					"    mb.m_bd_large_url,\n" +
					"    mb.m_bd_large_file,\n" +
					"    autoscrape_status,\n" +
					"    Archos_traktSeen,\n" +
					"    Archos_traktLibrary,\n" +
					"    Archos_videoStereo,\n" +
					"    Archos_videoDefinition,\n" +
					"    Archos_traktResume,\n" +
					"    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
					"    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
					"    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
					"    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
					"    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+",\n"+
					"    coalesce(m." + VideoColumns.NOVA_PINNED + ", s." + VideoColumns.NOVA_PINNED + ") AS " + VideoColumns.NOVA_PINNED + " \n" +
					"FROM\n" +
					"files AS f\n" +
					"LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
					"       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
					"       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
					"LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
					"       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
					"   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
					"       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
					"       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
					"WHERE\n" +
					"    volume_hidden == 0 AND\n" +
					"    media_type == 3 AND\n" +
					"    (Archos_smbserver == 0 OR\n" +
					"    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";

	// add movie collection information
    private static final String CREATE_VIDEO_VIEW_V38 =
            "CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
                    "    f._id,\n" +
                    "    _data,\n" +
                    "    _display_name,\n" +
                    "    _size,\n" +
                    "    mime_type,\n" +
                    "    date_added,\n" +
                    "    date_modified,\n" +
                    "    inserted,\n" +
                    "    coalesce( archos_title, title ) AS title,\n" +
                    "    title AS android_title,\n" +
                    "    archos_title,\n" +
                    "    duration,\n" +
                    "    artist,\n" +
                    "    album,\n" +
                    "    NULL AS resolution,\n" +
                    "    NULL AS description,\n" +
                    "    NULL AS isprivate,\n" +
                    "    NULL AS tags,\n" +
                    "    NULL AS category,\n" +
                    "    NULL AS language,\n" +
                    "    mini_thumb_data,\n" +
                    "    NULL AS latitude,\n" +
                    "    NULL AS longitude,\n" +
                    "    NULL AS datetaken,\n" +
                    "    mini_thumb_magic,\n" +
                    "    bucket_id,\n" +
                    "    bucket_display_name,\n" +
                    "    bookmark,\n" +
                    "    width,\n" +
                    "    height,\n" +
                    "    Archos_favorite_track,\n" +
                    "    Archos_bookmark,\n" +
                    "    Archos_lastTimePlayed,\n" +
                    "    Archos_playerParams,\n" +
                    "    Archos_playerSubtitleDelay,\n" +
                    "    ArchosMediaScraper_id,\n" +
                    "    ArchosMediaScraper_type,\n" +
                    "    Archos_numberOfSubtitleTracks,\n" +
                    "    subtitle_count_ext,\n" +
                    "    Archos_numberOfAudioTracks,\n" +
                    "    Archos_sampleRate,\n" +
                    "    Archos_numberOfChannels,\n" +
                    "    Archos_audioWaveCodec,\n" +
                    "    Archos_audioBitRate,\n" +
                    "    Archos_videoFourCCCodec,\n" +
                    "    Archos_videoBitRate,\n" +
                    "    Archos_framesPerThousandSeconds,\n" +
                    "    Archos_encodingProfile,\n" +
                    "    Archos_playerSubtitleRatio,\n" +
                    "    Archos_thumbTry,\n" +
                    "    Archos_hideFile,\n" +
                    "    Archos_hiddenByUser,\n" +  //NEW hidden by user feature
                    "    m._id AS m_id,\n" +
                    "    s._id AS s_id,\n" +
                    "    e._id AS e_id,\n" +
                    "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    name_movie AS m_name,\n" +
                    "    name_show AS s_name,\n" +
                    "    name_episode AS e_name,\n" +
                    "    season_episode AS e_season,\n" +
                    "    number_episode AS e_episode,\n" +
                    "    aired_episode AS e_aired,\n" +
                    "    premiered_show AS s_premiered,\n" +
                    "    year_movie AS m_year,\n" +
                    "    coalesce(rating_movie, rating_episode) AS rating,\n" +
                    "    rating_movie AS m_rating,\n" +
                    "    rating_episode AS e_rating,\n" +
                    "    rating_show AS s_rating,\n" +
                    "    coalesce(m_online_id, s_online_id) AS online_id,\n" +
                    "    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
                    "    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
                    "    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
                    "    m_online_id,\n" +
                    "    m_imdb_id,\n" +
                    "    m_content_rating,\n" +
                    "    s_online_id,\n" +
                    "    s_imdb_id,\n" +
                    "    s_content_rating,\n" +
                    "    e_online_id,\n" +
                    "    e_imdb_id,\n" +
                    "    coalesce(plot_movie, plot_episode) AS plot,\n" +
                    "    plot_movie AS m_plot,\n" +
                    "    plot_episode AS e_plot,\n" +
                    "    plot_show AS s_plot,\n" +
                    "    coalesce(m_actors, s_actors) AS actors,\n" +
                    "    m_actors,\n" +
                    "    s_actors,\n" +
                    "    e_actors,\n" +
                    "    coalesce(m_directors, e_directors) AS directors,\n" +
                    "    m_directors,\n" +
                    "    e_directors,\n" +
                    "    s_directors,\n" +
                    "    coalesce(m_genres, s_genres) AS genres,\n" +
                    "    m_genres,\n" +
                    "    s_genres,\n" +
                    "    coalesce(m_studios, s_studios) AS studios,\n" +
                    "    m_studios,\n" +
                    "    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
                    "    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
                    "    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
                    "    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
                    "    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
                    "    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
                    "    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
                    "    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
                    "    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
                    "    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
                    "    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
                    "    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
                    "    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
                    "    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
                    "    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
                    "    ep._id AS e_poster_id,\n" +
                    "    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
                    "    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
                    "    ep.s_po_large_url AS e_po_large_url,\n" +
                    "    ep.s_po_large_file AS e_po_large_file,\n" +
                    "    ep.s_po_season AS e_po_season,\n" +
                    "    sp._id AS s_poster_id,\n" +
                    "    sp.s_po_thumb_url,\n" +
                    "    sp.s_po_thumb_file,\n" +
                    "    sp.s_po_large_url,\n" +
                    "    sp.s_po_large_file,\n" +
                    "    sb._id AS s_backdrop_id,\n" +
                    "    sb.s_bd_thumb_url,\n" +
                    "    sb.s_bd_thumb_file,\n" +
                    "    sb.s_bd_large_url,\n" +
                    "    sb.s_bd_large_file,\n" +
                    "    mp._id AS m_poster_id,\n" +
                    "    mp.m_po_thumb_url,\n" +
                    "    mp.m_po_thumb_file,\n" +
                    "    mp.m_po_large_url,\n" +
                    "    mp.m_po_large_file,\n" +
                    "    mb._id AS m_backdrop_id,\n" +
                    "    mb.m_bd_thumb_url,\n" +
                    "    mb.m_bd_thumb_file,\n" +
                    "    mb.m_bd_large_url,\n" +
                    "    mb.m_bd_large_file,\n" +
                    "    autoscrape_status,\n" +
                    "    Archos_traktSeen,\n" +
                    "    Archos_traktLibrary,\n" +
                    "    Archos_videoStereo,\n" +
                    "    Archos_videoDefinition,\n" +
                    "    Archos_traktResume,\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
                    "    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+",\n"+
                    "    coalesce(m." + VideoColumns.NOVA_PINNED + ", s." + VideoColumns.NOVA_PINNED + ") AS " + VideoColumns.NOVA_PINNED + ",\n" +
                    "    c.m_coll_id AS m_coll_id,\n" +
                    "    c.m_coll_name AS m_coll_name,\n" +
                    "    c.m_coll_description AS m_coll_description,\n" +
                    "    c.m_coll_po_large_url AS m_coll_po_large_url,\n" +
                    "    c.m_coll_po_large_file AS m_coll_po_large_file,\n" +
                    "    c.m_coll_bd_large_url AS m_coll_bd_large_url,\n" +
                    "    c.m_coll_bd_large_file AS m_coll_bd_large_file,\n" +
                    "    c.m_coll_po_thumb_url AS m_coll_po_thumb_url,\n" +
                    "    c.m_coll_po_thumb_file AS m_coll_po_thumb_file,\n" +
                    "    c.m_coll_bd_thumb_url AS m_coll_bd_thumb_url,\n" +
                    "    c.m_coll_bd_thumb_file AS m_coll_bd_thumb_file\n" +
                    "FROM\n" +
                    "files AS f\n" +
                    "LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
                    "       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
                    "       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
                    "LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
                    "       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
                    "   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
                    "       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
                    "       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
                    "LEFT JOIN movie_collection AS c ON (c.m_coll_id = m.m_coll_id) \n" +
                    "WHERE\n" +
                    "    volume_hidden == 0 AND\n" +
                    "    media_type == 3 AND\n" +
                    "    (Archos_smbserver == 0 OR\n" +
                    "    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";


    // add movie collection information
    private static final String CREATE_VIDEO_VIEW_V41 =
            "CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
                    "    f._id,\n" +
                    "    _data,\n" +
                    "    _display_name,\n" +
                    "    _size,\n" +
                    "    mime_type,\n" +
                    "    date_added,\n" +
                    "    date_modified,\n" +
                    "    inserted,\n" +
                    "    coalesce( archos_title, title ) AS title,\n" +
                    "    title AS android_title,\n" +
                    "    archos_title,\n" +
                    "    duration,\n" +
                    "    artist,\n" +
                    "    album,\n" +
                    "    NULL AS resolution,\n" +
                    "    NULL AS description,\n" +
                    "    NULL AS isprivate,\n" +
                    "    NULL AS tags,\n" +
                    "    NULL AS category,\n" +
                    "    NULL AS language,\n" +
                    "    mini_thumb_data,\n" +
                    "    NULL AS latitude,\n" +
                    "    NULL AS longitude,\n" +
                    "    NULL AS datetaken,\n" +
                    "    mini_thumb_magic,\n" +
                    "    bucket_id,\n" +
                    "    bucket_display_name,\n" +
                    "    bookmark,\n" +
                    "    width,\n" +
                    "    height,\n" +
                    "    Archos_favorite_track,\n" +
                    "    Archos_bookmark,\n" +
                    "    Archos_lastTimePlayed,\n" +
                    "    Archos_playerParams,\n" +
                    "    Archos_playerSubtitleDelay,\n" +
                    "    ArchosMediaScraper_id,\n" +
                    "    ArchosMediaScraper_type,\n" +
                    "    Archos_numberOfSubtitleTracks,\n" +
                    "    subtitle_count_ext,\n" +
                    "    Archos_numberOfAudioTracks,\n" +
                    "    Archos_sampleRate,\n" +
                    "    Archos_numberOfChannels,\n" +
                    "    Archos_audioWaveCodec,\n" +
                    "    Archos_audioBitRate,\n" +
                    "    Archos_videoFourCCCodec,\n" +
                    "    Archos_videoBitRate,\n" +
                    "    Archos_framesPerThousandSeconds,\n" +
                    "    Archos_encodingProfile,\n" +
                    "    Archos_playerSubtitleRatio,\n" +
                    "    Archos_thumbTry,\n" +
                    "    Archos_hideFile,\n" +
                    "    Archos_hiddenByUser,\n" +  //NEW hidden by user feature
                    "    m._id AS m_id,\n" +
                    "    s._id AS s_id,\n" +
                    "    e._id AS e_id,\n" +
                    "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    name_movie AS m_name,\n" +
                    "    name_show AS s_name,\n" +
                    "    name_episode AS e_name,\n" +
                    "    season_episode AS e_season,\n" +
                    "    number_episode AS e_episode,\n" +
                    "    aired_episode AS e_aired,\n" +
                    "    premiered_show AS s_premiered,\n" +
                    "    year_movie AS m_year,\n" +
                    "    coalesce(rating_movie, rating_episode) AS rating,\n" +
                    "    rating_movie AS m_rating,\n" +
                    "    rating_episode AS e_rating,\n" +
                    "    rating_show AS s_rating,\n" +
                    "    coalesce(m_online_id, s_online_id) AS online_id,\n" +
                    "    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
                    "    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
                    "    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
                    "    m_online_id,\n" +
                    "    m_imdb_id,\n" +
                    "    m_content_rating,\n" +
                    "    s_online_id,\n" +
                    "    s_imdb_id,\n" +
                    "    s_content_rating,\n" +
                    "    e_online_id,\n" +
                    "    e_imdb_id,\n" +
                    "    coalesce(plot_movie, plot_episode) AS plot,\n" +
                    "    plot_movie AS m_plot,\n" +
                    "    plot_episode AS e_plot,\n" +
                    "    plot_show AS s_plot,\n" +
                    "    coalesce(m_actors, s_actors) AS actors,\n" +
                    "    m_actors,\n" +
                    "    s_actors,\n" +
                    "    e_actors,\n" +
                    "    coalesce(m_directors, e_directors) AS directors,\n" +
                    "    m_directors,\n" +
                    "    e_directors,\n" +
                    "    s_directors,\n" +
                    "    coalesce(m_writers, e_writers) AS writers,\n" +
                    "    m_writers,\n" +
                    "    e_writers,\n" +
                    "    s_writers,\n" +
                    "    coalesce(m_genres, s_genres) AS genres,\n" +
                    "    m_genres,\n" +
                    "    s_genres,\n" +
                    "    coalesce(m_studios, s_studios) AS studios,\n" +
                    "    m_studios,\n" +
                    "    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
                    "    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
                    "    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
                    "    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
                    "    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
                    "    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
                    "    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
                    "    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
                    "    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
                    "    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
                    "    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
                    "    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
                    "    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
                    "    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
                    "    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
                    "    ep._id AS e_poster_id,\n" +
                    "    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
                    "    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
                    "    ep.s_po_large_url AS e_po_large_url,\n" +
                    "    ep.s_po_large_file AS e_po_large_file,\n" +
                    "    ep.s_po_season AS e_po_season,\n" +
                    "    sp._id AS s_poster_id,\n" +
                    "    sp.s_po_thumb_url,\n" +
                    "    sp.s_po_thumb_file,\n" +
                    "    sp.s_po_large_url,\n" +
                    "    sp.s_po_large_file,\n" +
                    "    sb._id AS s_backdrop_id,\n" +
                    "    sb.s_bd_thumb_url,\n" +
                    "    sb.s_bd_thumb_file,\n" +
                    "    sb.s_bd_large_url,\n" +
                    "    sb.s_bd_large_file,\n" +
                    "    mp._id AS m_poster_id,\n" +
                    "    mp.m_po_thumb_url,\n" +
                    "    mp.m_po_thumb_file,\n" +
                    "    mp.m_po_large_url,\n" +
                    "    mp.m_po_large_file,\n" +
                    "    mb._id AS m_backdrop_id,\n" +
                    "    mb.m_bd_thumb_url,\n" +
                    "    mb.m_bd_thumb_file,\n" +
                    "    mb.m_bd_large_url,\n" +
                    "    mb.m_bd_large_file,\n" +
                    "    autoscrape_status,\n" +
                    "    Archos_traktSeen,\n" +
                    "    Archos_traktLibrary,\n" +
                    "    Archos_videoStereo,\n" +
                    "    Archos_videoDefinition,\n" +
                    "    Archos_traktResume,\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
                    "    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+",\n"+
                    "    coalesce(m." + VideoColumns.NOVA_PINNED + ", s." + VideoColumns.NOVA_PINNED + ") AS " + VideoColumns.NOVA_PINNED + ",\n" +
                    "    c.m_coll_id AS m_coll_id,\n" +
                    "    c.m_coll_name AS m_coll_name,\n" +
                    "    c.m_coll_description AS m_coll_description,\n" +
                    "    c.m_coll_po_large_url AS m_coll_po_large_url,\n" +
                    "    c.m_coll_po_large_file AS m_coll_po_large_file,\n" +
                    "    c.m_coll_bd_large_url AS m_coll_bd_large_url,\n" +
                    "    c.m_coll_bd_large_file AS m_coll_bd_large_file,\n" +
                    "    c.m_coll_po_thumb_url AS m_coll_po_thumb_url,\n" +
                    "    c.m_coll_po_thumb_file AS m_coll_po_thumb_file,\n" +
                    "    c.m_coll_bd_thumb_url AS m_coll_bd_thumb_url,\n" +
                    "    c.m_coll_bd_thumb_file AS m_coll_bd_thumb_file\n" +
                    "FROM\n" +
                    "files AS f\n" +
                    "LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
                    "       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
                    "       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
                    "LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
                    "       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
                    "   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
                    "       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
                    "       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
                    "LEFT JOIN movie_collection AS c ON (c.m_coll_id = m.m_coll_id) \n" +
                    "WHERE\n" +
                    "    volume_hidden == 0 AND\n" +
                    "    media_type == 3 AND\n" +
                    "    (Archos_smbserver == 0 OR\n" +
                    "    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";

    // add movie release_date column for improved sorting
    private static final String CREATE_VIDEO_VIEW_V49 =
            "CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
                    "    f._id,\n" +
                    "    _data,\n" +
                    "    _display_name,\n" +
                    "    _size,\n" +
                    "    mime_type,\n" +
                    "    date_added,\n" +
                    "    date_modified,\n" +
                    "    inserted,\n" +
                    "    coalesce( archos_title, title ) AS title,\n" +
                    "    title AS android_title,\n" +
                    "    archos_title,\n" +
                    "    duration,\n" +
                    "    artist,\n" +
                    "    album,\n" +
                    "    NULL AS resolution,\n" +
                    "    NULL AS description,\n" +
                    "    NULL AS isprivate,\n" +
                    "    NULL AS tags,\n" +
                    "    NULL AS category,\n" +
                    "    NULL AS language,\n" +
                    "    mini_thumb_data,\n" +
                    "    NULL AS latitude,\n" +
                    "    NULL AS longitude,\n" +
                    "    NULL AS datetaken,\n" +
                    "    mini_thumb_magic,\n" +
                    "    bucket_id,\n" +
                    "    bucket_display_name,\n" +
                    "    bookmark,\n" +
                    "    width,\n" +
                    "    height,\n" +
                    "    Archos_favorite_track,\n" +
                    "    Archos_bookmark,\n" +
                    "    Archos_lastTimePlayed,\n" +
                    "    Archos_playerParams,\n" +
                    "    Archos_playerSubtitleDelay,\n" +
                    "    ArchosMediaScraper_id,\n" +
                    "    ArchosMediaScraper_type,\n" +
                    "    Archos_numberOfSubtitleTracks,\n" +
                    "    subtitle_count_ext,\n" +
                    "    Archos_numberOfAudioTracks,\n" +
                    "    Archos_sampleRate,\n" +
                    "    Archos_numberOfChannels,\n" +
                    "    Archos_audioWaveCodec,\n" +
                    "    Archos_audioBitRate,\n" +
                    "    Archos_videoFourCCCodec,\n" +
                    "    Archos_videoBitRate,\n" +
                    "    Archos_framesPerThousandSeconds,\n" +
                    "    Archos_encodingProfile,\n" +
                    "    Archos_playerSubtitleRatio,\n" +
                    "    Archos_thumbTry,\n" +
                    "    Archos_hideFile,\n" +
                    "    Archos_hiddenByUser,\n" +
                    "    m._id AS m_id,\n" +
                    "    s._id AS s_id,\n" +
                    "    e._id AS e_id,\n" +
                    "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    name_movie AS m_name,\n" +
                    "    name_show AS s_name,\n" +
                    "    name_episode AS e_name,\n" +
                    "    season_episode AS e_season,\n" +
                    "    number_episode AS e_episode,\n" +
                    "    aired_episode AS e_aired,\n" +
                    "    premiered_show AS s_premiered,\n" +
                    "    year_movie AS m_year,\n" +
                    "    release_date_movie AS m_release_date,\n" +
                    "    coalesce(rating_movie, rating_episode) AS rating,\n" +
                    "    rating_movie AS m_rating,\n" +
                    "    rating_episode AS e_rating,\n" +
                    "    rating_show AS s_rating,\n" +
                    "    coalesce(m_online_id, s_online_id) AS online_id,\n" +
                    "    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
                    "    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
                    "    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
                    "    m_online_id,\n" +
                    "    m_imdb_id,\n" +
                    "    m_content_rating,\n" +
                    "    s_online_id,\n" +
                    "    s_imdb_id,\n" +
                    "    s_content_rating,\n" +
                    "    e_online_id,\n" +
                    "    e_imdb_id,\n" +
                    "    coalesce(plot_movie, plot_episode) AS plot,\n" +
                    "    plot_movie AS m_plot,\n" +
                    "    plot_episode AS e_plot,\n" +
                    "    plot_show AS s_plot,\n" +
                    "    coalesce(m_actors, s_actors) AS actors,\n" +
                    "    m_actors,\n" +
                    "    s_actors,\n" +
                    "    e_actors,\n" +
                    "    coalesce(m_directors, e_directors) AS directors,\n" +
                    "    m_directors,\n" +
                    "    e_directors,\n" +
                    "    s_directors,\n" +
                    "    coalesce(m_writers, e_writers) AS writers,\n" +
                    "    m_writers,\n" +
                    "    e_writers,\n" +
                    "    s_writers,\n" +
                    "    coalesce(m_genres, s_genres) AS genres,\n" +
                    "    m_genres,\n" +
                    "    s_genres,\n" +
                    "    coalesce(m_studios, s_studios) AS studios,\n" +
                    "    m_studios,\n" +
                    "    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
                    "    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
                    "    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
                    "    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
                    "    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
                    "    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
                    "    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
                    "    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
                    "    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
                    "    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
                    "    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
                    "    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
                    "    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
                    "    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
                    "    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
                    "    ep._id AS e_poster_id,\n" +
                    "    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
                    "    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
                    "    ep.s_po_large_url AS e_po_large_url,\n" +
                    "    ep.s_po_large_file AS e_po_large_file,\n" +
                    "    ep.s_po_season AS e_po_season,\n" +
                    "    sp._id AS s_poster_id,\n" +
                    "    sp.s_po_thumb_url,\n" +
                    "    sp.s_po_thumb_file,\n" +
                    "    sp.s_po_large_url,\n" +
                    "    sp.s_po_large_file,\n" +
                    "    sb._id AS s_backdrop_id,\n" +
                    "    sb.s_bd_thumb_url,\n" +
                    "    sb.s_bd_thumb_file,\n" +
                    "    sb.s_bd_large_url,\n" +
                    "    sb.s_bd_large_file,\n" +
                    "    mp._id AS m_poster_id,\n" +
                    "    mp.m_po_thumb_url,\n" +
                    "    mp.m_po_thumb_file,\n" +
                    "    mp.m_po_large_url,\n" +
                    "    mp.m_po_large_file,\n" +
                    "    mb._id AS m_backdrop_id,\n" +
                    "    mb.m_bd_thumb_url,\n" +
                    "    mb.m_bd_thumb_file,\n" +
                    "    mb.m_bd_large_url,\n" +
                    "    mb.m_bd_large_file,\n" +
                    "    autoscrape_status,\n" +
                    "    Archos_traktSeen,\n" +
                    "    Archos_traktLibrary,\n" +
                    "    Archos_videoStereo,\n" +
                    "    Archos_videoDefinition,\n" +
                    "    Archos_traktResume,\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
                    "    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+",\n"+
                    "    coalesce(m." + VideoColumns.NOVA_PINNED + ", s." + VideoColumns.NOVA_PINNED + ") AS " + VideoColumns.NOVA_PINNED + ",\n" +
                    "    c.m_coll_id AS m_coll_id,\n" +
                    "    c.m_coll_name AS m_coll_name,\n" +
                    "    c.m_coll_description AS m_coll_description,\n" +
                    "    c.m_coll_po_large_url AS m_coll_po_large_url,\n" +
                    "    c.m_coll_po_large_file AS m_coll_po_large_file,\n" +
                    "    c.m_coll_bd_large_url AS m_coll_bd_large_url,\n" +
                    "    c.m_coll_bd_large_file AS m_coll_bd_large_file,\n" +
                    "    c.m_coll_po_thumb_url AS m_coll_po_thumb_url,\n" +
                    "    c.m_coll_po_thumb_file AS m_coll_po_thumb_file,\n" +
                    "    c.m_coll_bd_thumb_url AS m_coll_bd_thumb_url,\n" +
                    "    c.m_coll_bd_thumb_file AS m_coll_bd_thumb_file\n" +
                    "FROM\n" +
                    "files AS f\n" +
                    "LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
                    "       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
                    "       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
                    "LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
                    "       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
                    "   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
                    "       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
                    "       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
                    "LEFT JOIN movie_collection AS c ON (c.m_coll_id = m.m_coll_id) \n" +
                    "WHERE\n" +
                    "    volume_hidden == 0 AND\n" +
                    "    media_type == 3 AND\n" +
                    "    (Archos_smbserver == 0 OR\n" +
                    "    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";

    // add subtitle language column for track validation
    private static final String CREATE_VIDEO_VIEW_V50 =
            "CREATE VIEW " + VIDEO_VIEW_NAME + " AS SELECT \n" +
                    "    f._id,\n" +
                    "    _data,\n" +
                    "    _display_name,\n" +
                    "    _size,\n" +
                    "    mime_type,\n" +
                    "    date_added,\n" +
                    "    date_modified,\n" +
                    "    inserted,\n" +
                    "    coalesce( archos_title, title ) AS title,\n" +
                    "    coalesce( archos_title, title ) AS name,\n" +
                    "    title AS android_title,\n" +
                    "    archos_title,\n" +
                    "    duration,\n" +
                    "    artist,\n" +
                    "    album,\n" +
                    "    NULL AS resolution,\n" +
                    "    NULL AS description,\n" +
                    "    NULL AS isprivate,\n" +
                    "    NULL AS tags,\n" +
                    "    NULL AS category,\n" +
                    "    NULL AS language,\n" +
                    "    mini_thumb_data,\n" +
                    "    NULL AS latitude,\n" +
                    "    NULL AS longitude,\n" +
                    "    NULL AS datetaken,\n" +
                    "    mini_thumb_magic,\n" +
                    "    bucket_id,\n" +
                    "    bucket_display_name,\n" +
                    "    bookmark,\n" +
                    "    width,\n" +
                    "    height,\n" +
                    "    Archos_favorite_track,\n" +
                    "    Archos_bookmark,\n" +
                    "    Archos_lastTimePlayed,\n" +
                    "    Archos_playerParams,\n" +
                    "    Archos_playerSubtitleDelay,\n" +
                    "    Archos_subtitleLanguage,\n" +
                    "    ArchosMediaScraper_id,\n" +
                    "    ArchosMediaScraper_type,\n" +
                    "    Archos_numberOfSubtitleTracks,\n" +
                    "    subtitle_count_ext,\n" +
                    "    Archos_numberOfAudioTracks,\n" +
                    "    Archos_sampleRate,\n" +
                    "    Archos_numberOfChannels,\n" +
                    "    Archos_audioWaveCodec,\n" +
                    "    Archos_audioBitRate,\n" +
                    "    Archos_videoFourCCCodec,\n" +
                    "    Archos_videoBitRate,\n" +
                    "    Archos_framesPerThousandSeconds,\n" +
                    "    Archos_encodingProfile,\n" +
                    "    Archos_playerSubtitleRatio,\n" +
                    "    Archos_thumbTry,\n" +
                    "    Archos_hideFile,\n" +
                    "    Archos_hiddenByUser,\n" +
                    "    m._id AS m_id,\n" +
                    "    s._id AS s_id,\n" +
                    "    e._id AS e_id,\n" +
                    "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    name_movie AS m_name,\n" +
                    "    name_show AS s_name,\n" +
                    "    name_episode AS e_name,\n" +
                    "    season_episode AS e_season,\n" +
                    "    number_episode AS e_episode,\n" +
                    "    aired_episode AS e_aired,\n" +
                    "    premiered_show AS s_premiered,\n" +
                    "    year_movie AS m_year,\n" +
                    "    release_date_movie AS m_release_date,\n" +
                    "    coalesce(rating_movie, rating_episode) AS rating,\n" +
                    "    rating_movie AS m_rating,\n" +
                    "    rating_episode AS e_rating,\n" +
                    "    rating_show AS s_rating,\n" +
                    "    coalesce(m_online_id, s_online_id) AS online_id,\n" +
                    "    coalesce(m_online_id, e_online_id) AS "+VideoStore.Video.VideoColumns.SCRAPER_VIDEO_ONLINE_ID+",\n" +
                    "    coalesce(m_imdb_id, s_imdb_id) AS imdb_id,\n" +
                    "    coalesce(m_content_rating, s_content_rating) AS content_rating,\n" +
                    "    m_online_id,\n" +
                    "    m_imdb_id,\n" +
                    "    m_content_rating,\n" +
                    "    s_online_id,\n" +
                    "    s_imdb_id,\n" +
                    "    s_content_rating,\n" +
                    "    e_online_id,\n" +
                    "    e_imdb_id,\n" +
                    "    coalesce(plot_movie, plot_episode) AS plot,\n" +
                    "    plot_movie AS m_plot,\n" +
                    "    plot_episode AS e_plot,\n" +
                    "    plot_show AS s_plot,\n" +
                    "    coalesce(m_actors, s_actors) AS actors,\n" +
                    "    m_actors,\n" +
                    "    s_actors,\n" +
                    "    e_actors,\n" +
                    "    coalesce(m_directors, e_directors) AS directors,\n" +
                    "    m_directors,\n" +
                    "    e_directors,\n" +
                    "    s_directors,\n" +
                    "    coalesce(m_writers, e_writers) AS writers,\n" +
                    "    m_writers,\n" +
                    "    e_writers,\n" +
                    "    s_writers,\n" +
                    "    coalesce(m_genres, s_genres) AS genres,\n" +
                    "    m_genres,\n" +
                    "    s_genres,\n" +
                    "    coalesce(m_studios, s_studios) AS studios,\n" +
                    "    m_studios,\n" +
                    "    s_studios,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie, ep.s_po_large_file, cover_episode, sp.s_po_large_file, cover_show) AS cover,\n" +
                    "    coalesce(mp.m_po_large_file, cover_movie) AS m_cover,\n" +
                    "    coalesce(ep.s_po_large_file, cover_episode) AS e_cover,\n" +
                    "    coalesce(sp.s_po_large_file, cover_show) AS s_cover,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie, sb.s_bd_large_url, backdrop_url_show) AS bd_url,\n" +
                    "    coalesce(mb.m_bd_large_url, backdrop_url_movie) AS m_bd_url,\n" +
                    "    coalesce(sb.s_bd_large_url, backdrop_url_show) AS s_bd_url,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie, sb.s_bd_large_file, backdrop_show) AS bd_file,\n" +
                    "    coalesce(mb.m_bd_large_file, backdrop_movie) AS m_bd_file,\n" +
                    "    coalesce(sb.s_bd_large_file, backdrop_show) AS s_bd_file,\n" +
                    "    coalesce(mp._id, ep._id, sp._id) AS poster_id,\n" +
                    "    coalesce(mp.m_po_thumb_url, ep.s_po_thumb_url, sp.s_po_thumb_url) AS po_thumb_url,\n" +
                    "    coalesce(mp.m_po_thumb_file, ep.s_po_thumb_file, sp.s_po_thumb_file) AS po_thumb_file,\n" +
                    "    coalesce(mp.m_po_large_url, ep.s_po_large_url, sp.s_po_large_url) AS po_large_url,\n" +
                    "    coalesce(mp.m_po_large_file, ep.s_po_large_file, sp.s_po_large_file) AS po_large_file,\n" +
                    "    coalesce(mb._id, sb._id) AS backdrop_id,\n" +
                    "    coalesce(mb.m_bd_thumb_url, sb.s_bd_thumb_url) AS bd_thumb_url,\n" +
                    "    coalesce(mb.m_bd_thumb_file, sb.s_bd_thumb_file) AS bd_thumb_file,\n" +
                    "    coalesce(mb.m_bd_large_url, sb.s_bd_large_url) AS bd_large_url,\n" +
                    "    coalesce(mb.m_bd_large_file, sb.s_bd_large_file) AS bd_large_file,\n" +
                    "    ep._id AS e_poster_id,\n" +
                    "    ep.s_po_thumb_url AS e_po_thumb_url,\n" +
                    "    ep.s_po_thumb_file AS e_po_thumb_file,\n" +
                    "    ep.s_po_large_url AS e_po_large_url,\n" +
                    "    ep.s_po_large_file AS e_po_large_file,\n" +
                    "    ep.s_po_season AS e_po_season,\n" +
                    "    sp._id AS s_poster_id,\n" +
                    "    sp.s_po_thumb_url,\n" +
                    "    sp.s_po_thumb_file,\n" +
                    "    sp.s_po_large_url,\n" +
                    "    sp.s_po_large_file,\n" +
                    "    sb._id AS s_backdrop_id,\n" +
                    "    sb.s_bd_thumb_url,\n" +
                    "    sb.s_bd_thumb_file,\n" +
                    "    sb.s_bd_large_url,\n" +
                    "    sb.s_bd_large_file,\n" +
                    "    mp._id AS m_poster_id,\n" +
                    "    mp.m_po_thumb_url,\n" +
                    "    mp.m_po_thumb_file,\n" +
                    "    mp.m_po_large_url,\n" +
                    "    mp.m_po_large_file,\n" +
                    "    mb._id AS m_backdrop_id,\n" +
                    "    mb.m_bd_thumb_url,\n" +
                    "    mb.m_bd_thumb_file,\n" +
                    "    mb.m_bd_large_url,\n" +
                    "    mb.m_bd_large_file,\n" +
                    "    autoscrape_status,\n" +
                    "    Archos_traktSeen,\n" +
                    "    Archos_traktLibrary,\n" +
                    "    Archos_videoStereo,\n" +
                    "    Archos_videoDefinition,\n" +
                    "    Archos_traktResume,\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_VIDEO_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_CALCULATED_BEST_AUDIOTRACK_FORMAT +",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_VIDEO_FORMAT+",\n" +
                    "    "+VideoColumns.ARCHOS_GUESSED_AUDIO_FORMAT +",\n" +
                    "    "+ScraperStore.Episode.PICTURE+" AS "+ VideoColumns.SCRAPER_E_PICTURE+",\n"+
                    "    coalesce(m." + VideoColumns.NOVA_PINNED + ", s." + VideoColumns.NOVA_PINNED + ") AS " + VideoColumns.NOVA_PINNED + ",\n" +
                    "    c.m_coll_id AS m_coll_id,\n" +
                    "    c.m_coll_name AS m_coll_name,\n" +
                    "    c.m_coll_description AS m_coll_description,\n" +
                    "    c.m_coll_po_large_url AS m_coll_po_large_url,\n" +
                    "    c.m_coll_po_large_file AS m_coll_po_large_file,\n" +
                    "    c.m_coll_bd_large_url AS m_coll_bd_large_url,\n" +
                    "    c.m_coll_bd_large_file AS m_coll_bd_large_file,\n" +
                    "    c.m_coll_po_thumb_url AS m_coll_po_thumb_url,\n" +
                    "    c.m_coll_po_thumb_file AS m_coll_po_thumb_file,\n" +
                    "    c.m_coll_bd_thumb_url AS m_coll_bd_thumb_url,\n" +
                    "    c.m_coll_bd_thumb_file AS m_coll_bd_thumb_file\n" +
                    "FROM\n" +
                    "files AS f\n" +
                    "LEFT JOIN movie AS m ON (m.video_id = f._id)\n" +
                    "       LEFT JOIN movie_posters AS mp ON ( m.m_poster_id = mp._id ) \n" +
                    "       LEFT JOIN movie_backdrops AS mb ON ( m.m_backdrop_id = mb._id )\n" +
                    "LEFT JOIN episode AS e ON (e.video_id = f._id)\n" +
                    "       LEFT JOIN show_posters AS ep ON ( e.e_poster_id = ep._id )\n" +
                    "   LEFT JOIN show AS s on (e.show_episode = s._id)\n" +
                    "       LEFT JOIN show_posters AS sp ON ( s.s_poster_id = sp._id ) \n" +
                    "       LEFT JOIN show_backdrops AS sb ON ( s.s_backdrop_id = sb._id )\n" +
                    "LEFT JOIN movie_collection AS c ON (c.m_coll_id = m.m_coll_id) \n" +
                    "WHERE\n" +
                    "    volume_hidden == 0 AND\n" +
                    "    media_type == 3 AND\n" +
                    "    (Archos_smbserver == 0 OR\n" +
                    "    Archos_smbserver IN (SELECT _id FROM smb_server WHERE active == 1))";

    // Expose v58's movie/show original language through the common video view.
    private static final String CREATE_VIDEO_VIEW_V58 = CREATE_VIDEO_VIEW_V50.replace(
            "    coalesce(name_movie, name_show) AS scraper_name,\n",
            "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    coalesce(original_language_movie, original_language_show) AS " +
                    VideoColumns.SCRAPER_ORIGINAL_LANGUAGE + ",\n");

    private static final String CREATE_VIDEO_VIEW_V59 = CREATE_VIDEO_VIEW_V58.replace(
            "    coalesce(original_language_movie, original_language_show) AS " +
                    VideoColumns.SCRAPER_ORIGINAL_LANGUAGE + ",\n",
            "    coalesce(original_language_movie, original_language_show) AS " +
                    VideoColumns.SCRAPER_ORIGINAL_LANGUAGE + ",\n" +
                    "    coalesce(title_language_movie, title_language_show) AS " +
                    VideoColumns.SCRAPER_TITLE_LANGUAGE + ",\n");

    private static final String CREATE_VIDEO_VIEW_V60 = CREATE_VIDEO_VIEW_V59.replace(
            "    coalesce(name_movie, name_show) AS scraper_name,\n",
            "    coalesce(name_movie, name_show) AS scraper_name,\n" +
                    "    coalesce(sort_name_movie, sort_name_show) AS " + VideoColumns.SCRAPER_SORT_NAME + ",\n" +
                    "    sort_name_movie AS " + VideoColumns.SCRAPER_M_SORT_NAME + ",\n" +
                    "    sort_name_show AS " + VideoColumns.SCRAPER_S_SORT_NAME + ",\n")
            .replace(
            "    c.m_coll_name AS m_coll_name,\n",
            "    c.m_coll_name AS m_coll_name,\n" +
                    "    c.m_coll_sort_name AS " + VideoColumns.SCRAPER_C_SORT_NAME + ",\n");

    // Expose language-independent TMDB genre ids (delimiter wrapped) through the common video view.
    // Built via a guarded helper because String.replace() silently returns the source unchanged when
    // the anchor is not found, which would drop the genre id columns without any error.
    private static final String CREATE_VIDEO_VIEW_V62 = createVideoViewV62();

    private static String createVideoViewV62() {
        final String anchor = "    coalesce(m_genres, s_genres) AS genres,\n" +
                "    m_genres,\n" +
                "    s_genres,\n";
        final String view = CREATE_VIDEO_VIEW_V60.replace(anchor, anchor +
                "    coalesce(m_genre_ids, s_genre_ids) AS genre_ids,\n" +
                "    m_genre_ids,\n" +
                "    s_genre_ids,\n");
        if (view.equals(CREATE_VIDEO_VIEW_V60)) {
            throw new IllegalStateException(
                    "Video view v62 anchor not found; genre id columns would be silently missing");
        }
        return view;
    }

    private static String addPlaybackViewColumns(String view, String columns) {
        String anchor = "    Archos_traktResume,";
        if (!view.contains(anchor)) throw new IllegalStateException("Missing playback columns anchor in video view");
        return view.replace(anchor, columns + ",\n" + anchor);
    }

    private static final String CREATE_VIDEO_VIEW_V63 = addPlaybackViewColumns(CREATE_VIDEO_VIEW_V62,
            "    credits_start_ms, watch_session, watch_revision, resume_account");

    // ------------- ---##[ Video Thumbnails     ]## ---------------------------
    public static final String VIDEOTHUMBNAIL_TABLE_NAME = "videothumbnails";
    private static final String CREATE_VIDEOTHUMBNAIL_TABLE =
            "CREATE TABLE " + VIDEOTHUMBNAIL_TABLE_NAME + " " +
            "(_id INTEGER PRIMARY KEY,_data TEXT,video_id INTEGER,kind INTEGER,width INTEGER,height INTEGER)";
    // trigger to delete thumb files when removing the db entry
    private static final String CREATE_VIDEOTHUMBNAIL_TRIGGER_CLEANUP =
            "CREATE TRIGGER videothumbnails_cleanup DELETE ON " + VIDEOTHUMBNAIL_TABLE_NAME + " " +
            "BEGIN SELECT _DELETE_FILE_J(old._data);END";
    private static final String DROP_VIDEOTHUMBNAIL_TRIGGER_CLEANUP =
            "DROP TRIGGER IF EXISTS videothumbnails_cleanup";
    private static final String CREATE_VIDEOTHUMBNAIL_IDX_VIDEO_ID =
            "CREATE INDEX video_id_index on videothumbnails(video_id)";

    // Performance indexes for core video functionality
    private static final String CREATE_VIDEO_IDX_LAST_PLAYED =
            "CREATE INDEX IF NOT EXISTS idx_video_last_played_desc ON " + FILES_TABLE_NAME + 
            "(Archos_lastTimePlayed DESC) WHERE Archos_lastTimePlayed > 0";
    private static final String CREATE_VIDEO_IDX_DATE_ADDED =
            "CREATE INDEX IF NOT EXISTS idx_video_date_added ON " + FILES_TABLE_NAME + 
            "(date_added DESC) WHERE date_added IS NOT NULL";
    
    // Core filtering indexes - CRITICAL for all loader performance
    private static final String CREATE_FILES_HIDDEN_BY_USER_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_hidden_by_user ON " + FILES_TABLE_NAME + 
            "(Archos_hiddenByUser) WHERE Archos_hiddenByUser = 0";
    private static final String CREATE_FILES_BOOKMARK_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_bookmark ON " + FILES_TABLE_NAME + 
            "(bookmark) WHERE bookmark IS NOT NULL";
    private static final String CREATE_FILES_TRAKT_SEEN_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_trakt_seen ON " + FILES_TABLE_NAME + 
            "(Archos_traktSeen)";
    
    // Composite indexes for common query patterns - HIGH PRIORITY
    private static final String CREATE_FILES_HIDDEN_BOOKMARK_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_hidden_bookmark ON " + FILES_TABLE_NAME + 
            "(Archos_hiddenByUser, bookmark, Archos_traktSeen)";
    private static final String CREATE_FILES_DATE_ADDED_FILTERED_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_date_added_filtered ON " + FILES_TABLE_NAME + 
            "(date_added DESC, Archos_hiddenByUser, bookmark) WHERE date_added IS NOT NULL";
    private static final String CREATE_FILES_LAST_PLAYED_FILTERED_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_last_played_filtered ON " + FILES_TABLE_NAME + 
            "(Archos_lastTimePlayed DESC, Archos_hiddenByUser, bookmark) WHERE Archos_lastTimePlayed > 0";
    
    // Search performance indexes
    private static final String CREATE_FILES_TITLE_SEARCH_IDX =
            "CREATE INDEX IF NOT EXISTS idx_files_title_search ON " + FILES_TABLE_NAME + 
            "(title COLLATE NOCASE)";

    public static final String SUBTITLES_TABLE_NAME = "subtitles";
    private static final String CREATE_SUBTITLES_TABLE_V17 =
            "CREATE TABLE " + SUBTITLES_TABLE_NAME + " (\n" +
            "    _id      INTEGER PRIMARY KEY AUTOINCREMENT,\n" +
            "    _data    TEXT,\n" +
            "    lang     TEXT,\n" +
            "    _size     INTEGER,\n" +
            "    video_id INTEGER REFERENCES files ( _id ) ON DELETE CASCADE\n" +
            "                                              ON UPDATE CASCADE,\n" +
            "    file_id  INTEGER NOT NULL\n" +
            "                     REFERENCES files ( _id ) ON DELETE CASCADE\n" +
            "                                              ON UPDATE CASCADE,\n" +
            "    UNIQUE ( video_id, file_id )  ON CONFLICT IGNORE \n" +
            ")";
    private static final String CREATE_SUBTITLES_INSERT_TRIGGER =
            "CREATE TRIGGER subtitle_insert\n" +
            "       AFTER INSERT ON " + SUBTITLES_TABLE_NAME + "\n" +
            "       WHEN NEW.video_id > 0\n" +
            "BEGIN\n" +
            "    UPDATE files\n" +
            "       SET subtitle_count_ext = ( \n" +
            "               SELECT count( * )\n" +
            "                 FROM subtitles\n" +
            "                WHERE video_id = NEW.video_id \n" +
            "           )\n" +
            "     WHERE _id = NEW.video_id;\n" +
            "END";
    private static final String CREATE_SUBTITLES_DELETE_TRIGGER =
            "CREATE TRIGGER subtitle_delete\n" +
            "       AFTER DELETE ON " + SUBTITLES_TABLE_NAME + "\n" +
            "       WHEN OLD.video_id > 0\n" +
            "BEGIN\n" +
            "    UPDATE files\n" +
            "       SET subtitle_count_ext = ( \n" +
            "               SELECT count( * )\n" +
            "                 FROM subtitles\n" +
            "                WHERE video_id = OLD.video_id \n" +
            "           )\n" +
            "     WHERE _id = OLD.video_id;\n" +
            "END";

    private static final String CREATE_FILES_DELETE_TABLE =
            "CREATE TABLE IF NOT EXISTS delete_files (_id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE ON CONFLICT REPLACE, use_count INTEGER);";

    private static final String CREATE_VOB_INSERT_TABLE =
            "CREATE TABLE IF NOT EXISTS vob_insert (_id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE ON CONFLICT REPLACE);";

    /* ---------------------------------------------------------------------- */
    /* --                    STUFF TO DROP - AUDIO REMOVED                    */
    /* ---------------------------------------------------------------------- */
    public static String[] DROP_TABLES = {
        "album_art",
        "albums",
        "artists",
        "audio_genres",
        "audio_genres_map",
        "audio_playlists",
        "audio_playlists_map",
    };
    public static String[] DROP_INDEXES = {
        "format_index",
        "titlekey_index",
        "artist_id_idx",
        "album_id_idx",
    };
    public static String[] DROP_TRIGGERS = {
        "audio_meta_cleanup",
    };
    public static String[] DROP_VIEWS = {
        "album_info",
        "artist_info",
        "artists_albums_map",
        "audio",
        "audio_genres_map_noid",
        "audio_meta",
        "search",
        "search_archos",
        "searchhelpertitle",
    };
    public static void dropOldStuff(SQLiteDatabase db) {
        for (String drop : DROP_TABLES) {
            SQLiteUtils.dropTable(db, drop);
        }
        for (String drop : DROP_INDEXES) {
            SQLiteUtils.dropIndex(db, drop);
        }
        for (String drop : DROP_TRIGGERS) {
            SQLiteUtils.dropTrigger(db, drop);
        }
        for (String drop : DROP_VIEWS) {
            SQLiteUtils.dropView(db, drop);
        }
    }

    private final Context mContext;
    private final int mTargetVersion;

    public VideoOpenHelper(Context context) {
        this(context, DATABASE_NAME, DATABASE_VERSION);
    }

    protected VideoOpenHelper(Context context, String name, int version) {
        super(context, name, new CustomCursorFactory(), version);
        mContext = context;
        mTargetVersion = version;
    }

    /**
     * Get the current database version.
     * This is used by backup/restore services to validate database compatibility.
     */
    public static int getDatabaseVersion() {
        return DATABASE_VERSION;
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        // Turn on WAL optimization
        // TODO: test if that is good for us or not.
        db.enableWriteAheadLogging();
        // turn on foreign key support used in scraper tables
        db.execSQL("PRAGMA foreign_keys = ON");
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        if (log.isDebugEnabled()) log.debug("Creating Database at version {}", DATABASE_CREATE_VERSION);
        // create table for imported files
        db.execSQL(CREATE_FILES_IMPORT_TABLE_V21);
        db.execSQL(CREATE_FILES_IMPORT_TRIGGER_INSERT_V21);
        db.execSQL(CREATE_FILES_IMPORT_TRIGGER_DELETE_V20);
        // create table for files scanned locally
        db.execSQL(CREATE_FILES_SCANNED_TABLE_V32);
        db.execSQL(CREATE_FILES_SCANNED_TRIGGER_INSERT_V32);
        db.execSQL(CREATE_FILES_SCANNED_TRIGGER_DELETE);
        db.execSQL(CREATE_FILES_SCANNED_IDX_UNIQUE_ID);
        db.execSQL(CREATE_FILES_SCANNED_IDX_DATA);
        // create table that holds scanned/imported + added information about imported & scanned files
        db.execSQL(CREATE_FILES_TABLE_V32);

        // these are new tables starting v35 and are required for the CREATE_FILES_TRIGGER_VOB_*
        db.execSQL(CREATE_FILES_DELETE_TABLE);
        db.execSQL(CREATE_VOB_INSERT_TABLE);

        db.execSQL(CREATE_FILES_TRIGGER_VOB_INSERT);
        db.execSQL(CREATE_FILES_TRIGGER_VOB_DELETE);
        db.execSQL(CREATE_FILES_TRIGGER_VOB_UPDATE);
        // add triggers that delete scraper info
        db.execSQL(CREATE_FILES_TRIGGER_SCRAPER_MOVIE_CLEANUP);
        db.execSQL(CREATE_FILES_TRIGGER_SCRAPER_EPISODE_CLEANUP);
        // trigger to update upnp data
        db.execSQL(CREATE_FILES_SCANNED_TRIGGER_UPDATE_URI);
        // indices for files extra
        db.execSQL(CREATE_FILES_IDX_MEDIA_TYPE);
        db.execSQL(CREATE_FILES_IDX_TITLE);
        db.execSQL(CREATE_FILES_IDX_BUCKET_INDEX);
        db.execSQL(CREATE_FILES_IDX_BUCKET_NAME);
        db.execSQL(CREATE_FILES_IDX_PARENT);
        db.execSQL(CREATE_FILES_IDX_PATH);

        // create table that has info about video thumbs
        db.execSQL(CREATE_VIDEOTHUMBNAIL_TABLE);
        db.execSQL(CREATE_VIDEOTHUMBNAIL_TRIGGER_CLEANUP);
        db.execSQL(CREATE_VIDEOTHUMBNAIL_IDX_VIDEO_ID);

        // create table that has info about smb servers
        db.execSQL(CREATE_SMB_SERVER_TABLE);
        db.execSQL(CREATE_SMB_SERVER_ACTIVE_VIEW);
        // also create an index for smb_server to avoid auto index of the same
        db.execSQL("CREATE INDEX smb_server_active_idx ON smb_server (active)");

        // also create all the scraper tables.
        ScraperTables.create(db);

        // video view that includes scraper data
        db.execSQL(CREATE_VIDEO_VIEW_V32);

        // no longer unique _data column, bucket_id added.
        db.execSQL(CREATE_SUBTITLES_TABLE_V17);
        // also recreate triggers
        db.execSQL(CREATE_SUBTITLES_INSERT_TRIGGER);
        db.execSQL(CREATE_SUBTITLES_DELETE_TRIGGER);

        // V17 also add trigger that forwards update of volume hidden from files_import to files
        db.execSQL(CREATE_FILES_IMPORT_TRIGGER_UPDATE_V21);

        // V21 set up a view that when inserting a storage_id deletes & update volume hidden
        db.execSQL(CREATE_HIDE_VOLUMES_VIEW);
        db.execSQL(CREATE_HIDE_VOLUMES_TRIGGER);
        // add in index that covers the hidden states that are typical for queries on Video
        db.execSQL(CREATE_FILES_HIDDEN_IDX);

        ListTables.upgradeTo(db, 34);

        db.execSQL(ScraperTables.VIEW_SEASONS_CREATE);

        onUpgrade(db, DATABASE_CREATE_VERSION, mTargetVersion);
    }

    // Lifecycle:: onConfigure, onCreate/Upgrade/Downgrade/BeforeDelete then onOpen
    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // create db sets initial version to 10
        // TODO: nova first release is has db version 34, reimport upgrade into create, do not forget mirror action on ScraperTables
        if (log.isDebugEnabled()) log.debug("onUpgrade: upgrading Database from {} to {}", oldVersion, newVersion);
        if (oldVersion < DATABASE_CREATE_VERSION) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: upgrade not supported for version {}, recreating the database.", oldVersion);
            // triggers database deletion
            deleteDatabase();
        }
        if (oldVersion < 37 && newVersion >= 37) {
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 37);
            db.execSQL(CREATE_VIDEO_VIEW_V37);
        }
        if (oldVersion < 38 && newVersion >= 38) {
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 38);
            db.execSQL(CREATE_VIDEO_VIEW_V38);
        }
        if (oldVersion < 39 && newVersion >= 39) {
            ScraperTables.upgradeTo(db, 39);
        }
        if (oldVersion < 40 && newVersion >= 40) {
            ScraperTables.upgradeTo(db, 40);
        }
        if (oldVersion < 41 && newVersion >= 41) {
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            db.execSQL(CREATE_VIDEO_VIEW_V41);
        }
        if (oldVersion < 43 && newVersion >= 42) { // needed for 42 and 43 due to cleanup issue
            SQLiteUtils.dropTriggersCompat(db,
                    "after_update_uri_files_scanned",
                    "after_delete_files_scanned",
                    "after_insert_files_scanned");
            // move away smb files to 2e9 _ids since Android 13 as of January 2022 (with apex) can use insanely high 1e9 file _ids
            // Note that PRAGMA foreign_keys = "ON" to allow ON UPDATE CASCADE does not work in onUpgrade --> need to propagate modifications by hand
            // move smb files away from latest google local storage insane _id (1e9) at 2e9+ for video_id that are in files for episode, movie, subtitles, videothumbnails
            String[] tables = new String[] {"EPISODE", "MOVIE", "subtitles", "videothumbnails"};
            for (String table : tables){
                db.execSQL("UPDATE " + table + " " +
                        "SET video_id = video_id + 1000000000 " +
                                "WHERE video_id IN " +
                                "(SELECT _id " +
                                "FROM files " +
                                "WHERE (_id < 2000000000 AND (_data LIKE 'smb://%' OR _data LIKE 'upnp://%' OR _data LIKE 'ftp://%' OR _data LIKE 'sftp://%' OR _data LIKE 'ftps://%')));");
            }
            // do it too on subtitles file_id since it references the subs file_id contrary to video_id which is the video the sub is associated with
            db.execSQL("UPDATE subtitles " +
                    "SET file_id = file_id + 1000000000 " +
                    "WHERE video_id IN " +
                    "(SELECT _id " +
                    "FROM files " +
                    "WHERE (_id < 2000000000 AND (_data LIKE 'smb://%' OR _data LIKE 'upnp://%' OR _data LIKE 'ftp://%' OR _data LIKE 'sftp://%' OR _data LIKE 'ftps://%')));");
            // move smb files away from latest google local storage insane _id (1e9) at 2e9+
            db.execSQL("UPDATE files " +
                    "SET _id = _id + 1000000000, remote_id = remote_id + 1000000000 " +
                    "WHERE (_id < 2000000000 AND (_data LIKE 'smb://%' OR _data LIKE 'upnp://%' OR _data LIKE 'ftp://%' OR _data LIKE 'sftp://%' OR _data LIKE 'ftps://%'));");
            // remove local storage files from files_import with _id that have been overridden via smb import. It will trigger rescan of these files.
            db.execSQL("DELETE FROM files_import WHERE _id NOT IN (SELECT _id FROM files);");
            // delete subs files with file_id not in files because overridden by smb
            db.execSQL("DELETE FROM subtitles WHERE file_id NOT IN (SELECT _id FROM files);");
            // delete subs files with file_id not in files because overridden by smb
            // remove because it creates issues with _DELETE_FILE_J trigger
            //db.execSQL("DELETE FROM videothumbnails WHERE video_id NOT IN (SELECT _id FROM files);");
            // recreate triggers with correct offset
            db.execSQL(CREATE_FILES_SCANNED_TRIGGER_INSERT_V32);
            db.execSQL(CREATE_FILES_SCANNED_TRIGGER_DELETE);
            db.execSQL(CREATE_FILES_SCANNED_TRIGGER_UPDATE_URI);
            // cleanup delete netwok videos from MOVIE, EPISODE, identified in files not in files_scanned
            // leave out "videothumbnails" not to create _DELETE_FILE_J trigger issue
            tables = new String[] {"EPISODE", "MOVIE", "subtitles"};
            for (String table : tables) {
                db.execSQL("DELETE FROM " + table + " WHERE video_id IN (SELECT _id FROM files WHERE (_data NOT IN (SELECT _data FROM files_scanned)) AND (_data LIKE 'smb://%' OR _data LIKE 'upnp://%' OR _data LIKE 'ftp://%' OR _data LIKE 'sftp://%' OR _data LIKE 'ftps://%'));");
            }
            // cleanup: delete network videos in files not in files_scanned
            db.execSQL("DELETE FROM files WHERE (_data NOT IN (SELECT _data FROM files_scanned)) AND (_data LIKE 'smb://%' OR _data LIKE 'upnp://%' OR _data LIKE 'ftp://%' OR _data LIKE 'sftp://%' OR _data LIKE 'ftps://%');");
        }
        if (oldVersion < 44 && newVersion >= 44) { // assign correct storage_id for /storage/AAAA-BBBB instead of 1
            processStorageIdInDB(db);
        }
        if (oldVersion < 45 && newVersion >= 45) { // add performance indexes for core video functionality
            db.execSQL(CREATE_VIDEO_IDX_LAST_PLAYED);
            db.execSQL(CREATE_VIDEO_IDX_DATE_ADDED);
            // Scraper-related indexes are handled by ScraperTables.upgradeTo()
            ScraperTables.upgradeTo(db, 45);
        }
        if (oldVersion < 46 && newVersion >= 46) { // add critical filtering and search indexes
            // Core filtering indexes - CRITICAL for all loader performance
            db.execSQL(CREATE_FILES_HIDDEN_BY_USER_IDX);
            db.execSQL(CREATE_FILES_BOOKMARK_IDX);
            db.execSQL(CREATE_FILES_TRAKT_SEEN_IDX);
            
            // Composite indexes for common query patterns
            db.execSQL(CREATE_FILES_HIDDEN_BOOKMARK_IDX);
            db.execSQL(CREATE_FILES_DATE_ADDED_FILTERED_IDX);
            db.execSQL(CREATE_FILES_LAST_PLAYED_FILTERED_IDX);
            
            // Search performance indexes
            db.execSQL(CREATE_FILES_TITLE_SEARCH_IDX);
            
            // Scraper-related indexes are handled by ScraperTables.upgradeTo()
            ScraperTables.upgradeTo(db, 46);
        }
        if (oldVersion < 47 && newVersion >= 47) { // add WatchingUpNextLoader performance optimizations
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - optimizing WatchingUpNextLoader performance", 47);
            ScraperTables.upgradeTo(db, 47);
        }
        if (oldVersion < 48 && newVersion >= 48) { // add network scanner performance indexes
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding indexes for network scanner performance", 48);
            db.execSQL(CREATE_FILES_SCANNED_IDX_UNIQUE_ID);
            db.execSQL(CREATE_FILES_SCANNED_IDX_DATA);
        }
        if (oldVersion < 49 && newVersion >= 49) { // add movie release_date column
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding movie release_date column for improved sorting", 49);
            ScraperTables.upgradeTo(db, 49);
            // Recreate video view to include m_release_date column
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            db.execSQL(CREATE_VIDEO_VIEW_V49);
        }
        if (oldVersion < 50 && newVersion >= 50) { // add subtitle language column for subtitle track validation
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding subtitle language column for subtitle track validation", 50);
            db.execSQL("ALTER TABLE " + FILES_TABLE_NAME +
                    " ADD COLUMN Archos_subtitleLanguage TEXT DEFAULT (NULL)");
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            db.execSQL(CREATE_VIDEO_VIEW_V50);
        }
        if (oldVersion < 51 && newVersion >= 51 && newVersion < 56) { // add global UNIQUE constraints to movie poster/backdrop tables
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding UNIQUE constraints to movie poster/backdrop tables to prevent duplicates", 51);
            // The video view references both tables rebuilt by migration 51. Some SQLite versions
            // validate every view during ALTER TABLE RENAME and reject the temporarily broken view.
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 51);
            db.execSQL(CREATE_VIDEO_VIEW_V50);
        }
        if (oldVersion < 52 && newVersion >= 52) { // migrate UPNP/HTTP unique_id to new hash format
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - migrating UPNP/HTTP unique_id to new hash format", 52);
            migrateUniqueIdHashFormat(db);
        }
        if (oldVersion < 53 && newVersion >= 53) { // reset stale mini-thumb magic to allow regeneration
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - resetting stale mini_thumb_magic to regenerate missing thumbnails", 53);
            db.execSQL("UPDATE " + FILES_TABLE_NAME + " " +
                    "SET mini_thumb_magic = 0, Archos_thumbTry = 0 " +
                    "WHERE mini_thumb_magic IS NOT NULL AND mini_thumb_magic <> 0 " +
                    "AND _id NOT IN (SELECT video_id FROM " + VIDEOTHUMBNAIL_TABLE_NAME + " WHERE _data IS NOT NULL AND trim(_data) != '')");
        }
        if (oldVersion < 54 && newVersion >= 54) { // add performance indexes for metadata protection
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding performance indexes for metadata protection", 54);
            ScraperTables.upgradeTo(db, 54);
        }
        if (oldVersion < 55 && newVersion >= 55) { // recreate triggers with 0/0 reset
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - recreating triggers with 0/0 reset to fix unscraped trap", 55);
            ScraperTables.upgradeTo(db, 55);
        }
        if (oldVersion < 56 && newVersion >= 56) { // make artwork rows owner-specific
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - migrating artwork tables to owner-aware uniqueness", 56);
            // Direct upgrades from v36-v50 intentionally skip v51 above: its global
            // deduplication can discard one owner's artwork before this migration can
            // preserve it. Databases already on v51-v55 are repaired from the selected
            // image rows and the direct cover/backdrop columns.
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 56);
            db.execSQL(CREATE_VIDEO_VIEW_V50);
        }
        if (oldVersion < 57 && newVersion >= 57) {
            SQLiteUtils.replaceTriggersCompat(db,
                    new String[] { "hide_volume_cmd_trigger" },
                    CREATE_HIDE_VOLUMES_TRIGGER_V57);
        }
        if (oldVersion < 58 && newVersion >= 58) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding original language and title metadata", 58);
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 58);
            db.execSQL(CREATE_VIDEO_VIEW_V58);
        }
        if (oldVersion < 59 && newVersion >= 59) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding localized title language metadata", 59);
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 59);
            db.execSQL(CREATE_VIDEO_VIEW_V59);
        }
        if (oldVersion < 60 && newVersion >= 60) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding sort_name columns and updating video view", 60);
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 60);
            db.execSQL(CREATE_VIDEO_VIEW_V60);
        }
        if (oldVersion < 61 && newVersion >= 61) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - cleaning orphan movie collections", 61);
            ScraperTables.upgradeTo(db, 61);
        }
        if (oldVersion < 62 && newVersion >= 62) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding language-independent genre ids", 62);
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 62);
            ScraperTables.backfillGenreIds(db, mContext);
            db.execSQL(CREATE_VIDEO_VIEW_V62);
        }
        if (oldVersion < 63 && newVersion >= 63) {
            db.execSQL("ALTER TABLE files ADD COLUMN credits_start_ms INTEGER NOT NULL DEFAULT -1");
            db.execSQL("ALTER TABLE files ADD COLUMN watch_session TEXT");
            db.execSQL("ALTER TABLE files ADD COLUMN watch_revision INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE files ADD COLUMN resume_account TEXT");
            db.execSQL("CREATE TABLE playback_watches (session TEXT PRIMARY KEY, file_id INTEGER NOT NULL "
                    + "REFERENCES files(_id) ON UPDATE CASCADE ON DELETE CASCADE, watched_at INTEGER NOT NULL, "
                    + "account TEXT NOT NULL, tmdb_id INTEGER NOT NULL, episode INTEGER NOT NULL, attempted INTEGER NOT NULL DEFAULT 0)");
            db.execSQL("CREATE TRIGGER cancel_playback_watches AFTER UPDATE OF watch_revision ON files "
                    + "WHEN NEW.bookmark = -1 BEGIN "
                    + "DELETE FROM playback_watches WHERE file_id = NEW._id; END");
            db.execSQL("CREATE TRIGGER supersede_pending_unmark AFTER UPDATE OF watch_revision ON files "
                    + "WHEN NEW.bookmark = -2 AND NEW.Archos_traktSeen = 2 BEGIN "
                    + "UPDATE files SET Archos_traktSeen = 0 WHERE _id = NEW._id; END");
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            db.execSQL(CREATE_VIDEO_VIEW_V63);
        }
        if (oldVersion < 64 && newVersion >= 64) {
            db.execSQL("ALTER TABLE playback_watches ADD COLUMN retry_after INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE files ADD COLUMN provider_credits_ms INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE files ADD COLUMN provider_duration_ms INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE files SET provider_credits_ms=credits_start_ms, provider_duration_ms=COALESCE(duration,0) "
                    + "WHERE credits_start_ms>0");
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            db.execSQL(addPlaybackViewColumns(CREATE_VIDEO_VIEW_V63, "    provider_credits_ms, provider_duration_ms"));
        }
        if (oldVersion < 65 && newVersion >= 65) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: {} - adding show last air date and status", 65);
            ScraperTables.upgradeTo(db, 65);
        }
        if (oldVersion < 66 && newVersion >= 66) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: 66 - collection artwork choices");
            // The v64 video view joins movie_collection, which is rebuilt in this step.
            SQLiteUtils.dropView(db, VIDEO_VIEW_NAME);
            ScraperTables.upgradeTo(db, 66);
            db.execSQL(addPlaybackViewColumns(CREATE_VIDEO_VIEW_V63, "    provider_credits_ms, provider_duration_ms"));
        }
        if (oldVersion < 67 && newVersion >= 67) {
            if (log.isDebugEnabled()) log.debug("onUpgrade: 67 - library grid indexes");
            ScraperTables.upgradeTo(db, 67);
            // Episode and collection counts need only visibility, watch state and date per file.
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_files_grid ON files("
                    + "_id,volume_hidden,media_type,Archos_hiddenByUser,Archos_smbserver,"
                    + "bookmark,Archos_traktSeen,date_added)");
        }
        if (oldVersion < 68 && newVersion >= 68) {
            // Keep existing file IDs and metadata while removing AC3 from the video view.
            String reclassifyAc3 = " SET media_type=" + FileColumns.MEDIA_TYPE_AUDIO
                    + ", mime_type='audio/ac3' WHERE mime_type='video/avos-ac3'";
            db.execSQL("UPDATE " + FILES_SCANNED_TABLE_NAME + reclassifyAc3);
            db.execSQL("UPDATE " + FILES_TABLE_NAME + reclassifyAc3);
        }
    }

    /**
     * Migrates UPNP/HTTP unique_id hash format from old algorithm to new algorithm.
     * Old format: String.format("%016x", getUri().getHost().hashCode()+length() +getName().hashCode())
     * New format: "H" + String.format("%018x", Math.abs(getUri().hashCode()) + length() * Math.abs(getName().hashCode()))
     * This ensures existing files don't need to be rescanned.
     */
    private void migrateUniqueIdHashFormat(SQLiteDatabase db) {
        Cursor cursor = null;
        try {
            cursor = db.query(FILES_TABLE_NAME,
                new String[] {BaseColumns._ID, MediaColumns.DATA, MediaColumns.SIZE},
                MediaColumns.DATA + " LIKE 'upnp://%' OR " +
                MediaColumns.DATA + " LIKE 'http://%' OR " +
                MediaColumns.DATA + " LIKE 'https://%'",
                null, null, null, null);

            int count = 0;
            while (cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String uriString = cursor.getString(1);
                long length = cursor.getLong(2);

                // Extract name from URI path
                String name = "";
                int lastSlash = uriString.lastIndexOf('/');
                if (lastSlash >= 0 && lastSlash < uriString.length() - 1) {
                    name = uriString.substring(lastSlash + 1);
                }

                // Compute new hash using the new algorithm
                // New format: "H" + String.format("%018x", Math.abs(uri.hashCode()) + length * Math.abs(name.hashCode()))
                long hashValue = Math.abs((long)uriString.hashCode()) + length * Math.abs((long)name.hashCode());
                String newHash = "H" + String.format(Locale.ROOT, "%018x", hashValue);

                ContentValues cv = new ContentValues();
                cv.put(VideoColumns.ARCHOS_UNIQUE_ID, newHash);
                db.update(FILES_TABLE_NAME, cv, BaseColumns._ID + "=?",
                    new String[] {String.valueOf(id)});
                count++;
            }
            if (log.isDebugEnabled()) log.debug("migrateUniqueIdHashFormat: migrated {} UPNP/HTTP files to new hash format", count);
        } catch (Exception e) {
            log.error("migrateUniqueIdHashFormat: error migrating unique_id hash format", e);
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    private static final String[] PROJECTION = {
        MediaColumns.DATA,                      //0
        VideoColumns.ARCHOS_MEDIA_SCRAPER_ID,   //1
        VideoColumns.ARCHOS_MEDIA_SCRAPER_TYPE, //2
        VideoColumns.SCRAPER_S_NAME,            //3
        VideoColumns.SCRAPER_BACKDROP_URL,      //4
    };
    private static final String SELECTION = VideoColumns.SCRAPER_BACKDROP_URL + " IS NOT NULL AND " +
            VideoColumns.ARCHOS_MEDIA_SCRAPER_ID + " > 0";
    private static final String SELECTION_ID = BaseColumns._ID + "=?";

    private static final String SHOW_LARGE = ScraperImage.TMPL;
    private static final String SHOW_THUMB = ScraperImage.TMPT;
    private static final String MOVIE_LARGE = ScraperImage.TMPL;
    private static final String MOVIE_THUMB = ScraperImage.TMPT;

    /** Converts all backdrop urls already in the db to the new format */
    private static void convertBackdrops(SQLiteDatabase db, Context context) {
        if (log.isDebugEnabled()) log.debug("convertBackdrops");
        Cursor c = db.query(VIDEO_VIEW_NAME, PROJECTION, SELECTION, null, null, null, null);
        if (c != null) {
            if (log.isDebugEnabled()) log.debug("convertBackdrops - found {}", c.getCount());
            while (c.moveToNext()) {
                String data = c.getString(0);
                long id = c.getLong(1);
                int type = c.getInt(2);
                String sName = c.getString(3);
                String bdUrl = c.getString(4);
                if (type == ScraperStore.SCRAPER_TYPE_MOVIE) {
                    ScraperImage image = new ScraperImage(Type.MOVIE_BACKDROP, data);
                    image.setLargeUrl(bdUrl);
                    String bdTUrl = bdUrl;
                    if (bdTUrl.startsWith(MOVIE_LARGE)) {
                        bdTUrl = MOVIE_THUMB + bdTUrl.substring(MOVIE_LARGE.length());
                    }
                    image.setThumbUrl(bdTUrl);
                    image.generateFileNames(context);
                    ContentValues cv = image.toContentValues(id);
                    long imageId = db.insert(ScraperTables.MOVIE_BACKDROPS_TABLE_NAME,
                            BaseColumns._ID, cv);
                    if (log.isDebugEnabled()) log.debug("convertBackdrops - {} imageId:{}", image.toString(), imageId);
                    if (imageId > 0) {
                        ContentValues update = new ContentValues();
                        update.put(ScraperStore.Movie.BACKDROP_ID, Long.valueOf(imageId));
                        update.put(ScraperStore.Movie.BACKDROP, image.getLargeFile());
                        String[] whereArgs = { String.valueOf(id) };
                        int upd = db.update(ScraperTables.MOVIE_TABLE_NAME, update, SELECTION_ID, whereArgs);
                        if (log.isDebugEnabled()) log.debug("convertBackdrops - update table result:{}", upd);
                    }
                } else if (type == ScraperStore.SCRAPER_TYPE_SHOW) {
                    ScraperImage image = new ScraperImage(Type.SHOW_BACKDROP, sName);
                    image.setLargeUrl(bdUrl);
                    String bdTUrl = bdUrl;
                    if (bdTUrl.startsWith(SHOW_LARGE)) {
                        bdTUrl = SHOW_THUMB + bdTUrl.substring(SHOW_LARGE.length());
                    }
                    image.setThumbUrl(bdTUrl);
                    image.generateFileNames(context);
                    ContentValues cv = image.toContentValues(id);
                    long imageId = db.insert(ScraperTables.SHOW_BACKDROPS_TABLE_NAME,
                            BaseColumns._ID, cv);
                    if (log.isDebugEnabled()) log.debug("convertBackdrops - {} imageId:{}", image.toString(), imageId);
                    if (imageId > 0) {
                        ContentValues update = new ContentValues();
                        update.put(ScraperStore.Show.BACKDROP_ID, Long.valueOf(imageId));
                        update.put(ScraperStore.Show.BACKDROP, image.getLargeFile());
                        String[] whereArgs = { String.valueOf(id) };
                        int upd = db.update(ScraperTables.SHOW_TABLE_NAME, update, SELECTION_ID, whereArgs);
                        if (log.isDebugEnabled()) log.debug("convertBackdrops - update table result:{}", upd);
                    }
                }
            }
            c.close();
        }
    }

    // match two first directories like /storage/AAAA-BBBB
    private static final Pattern TWODIRS_PATTERN = Pattern.compile("^(/[^/]+/[^/]+)/.*$");

    private void processStorageIdInDB(SQLiteDatabase db) {

        // select columns starting with /storage but not with /storage/emulated
        Cursor c = db.query(FILES_TABLE_NAME, new String[] {MediaColumns.DATA, "_id", "storage_id"}, "_data like '/storage/%' and _data not like '/storage/emulated/%'", null, null, null, null);
        if (c == null) {
            return;
        }

        while (c.moveToNext()) {
            String path = c.getString(0);
            long id = c.getLong(1);
            long storageId = c.getLong(2);
            if (storageId == 1) { // fix only the storage_id = 1 (prehistoric android versions ok)
                Matcher m = TWODIRS_PATTERN.matcher(path);
                Integer storage_id = 1;
                if (m.matches()) {
                    storage_id = m.group(1).hashCode();
                    if (log.isTraceEnabled()) log.trace("processStorageIdInDB: path={} -> {} storage_id={}", path, m.group(1), storage_id);
                }
                ContentValues update = new ContentValues();
                update.put("storage_id", Long.valueOf(storage_id));
                db.update(FILES_TABLE_NAME, update, SELECTION_ID, new String[]{String.valueOf(id)});
            }
        }

        if (c != null) {
            c.close();
        }
    }

    private void processVideoNamesInDB(SQLiteDatabase db) {
        Cursor c = db.query(FILES_TABLE_NAME, new String[] {MediaColumns.DATA, "_id"}, "media_type like " + FileColumns.MEDIA_TYPE_VIDEO, null, null, null, null);
        if (c == null) {
            return;
        }

        while (c.moveToNext()) {
            String path = c.getString(0);
            long id = c.getLong(1);
            ContentValues cvExtra = VideoNameProcessor.extractValuesFromPath(path);
            db.update(FILES_TABLE_NAME, cvExtra, SELECTION_ID, new String[] { String.valueOf(id) });
        }

        if (c != null) {
            c.close();
        }
    }

    /**
     * To be used for debug only
     * @param context
     * @return the SQL DB file
     */
    static public File getDatabaseFile(Context context) {
        return context.getDatabasePath(DATABASE_NAME);
    }
}

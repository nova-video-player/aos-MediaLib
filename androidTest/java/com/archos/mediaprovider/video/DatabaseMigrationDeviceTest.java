// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.Map;
import java.util.TreeMap;

/** Exercise the platform SQLite engine in the standalone MediaLib test package. */
@RunWith(AndroidJUnit4.class)
public class DatabaseMigrationDeviceTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getContext();
    private static final String FRESH = "migration-fresh.db";
    private static final String UPGRADE = "migration-upgrade.db";

    @Test
    public void freshAndPopulatedUpgradeAgree() {
        context.deleteDatabase(UPGRADE);
        try (VideoOpenHelper source = new VideoOpenHelper(context, UPGRADE, 65)) {
            SQLiteDatabase db = source.getWritableDatabase();
            db.execSQL("INSERT INTO movie_collection(m_coll_id,m_coll_name,m_coll_po_large_file)"
                    + " VALUES(10,'Saga','chosen.jpg')");
            db.execSQL("INSERT INTO files(_id,remote_id,_data,media_type,volume_hidden,bookmark)"
                    + " VALUES(5,5,'/movie.mkv',3,0,12345)");
            db.execSQL("INSERT INTO movie(_id,video_id,name_movie,m_coll_id) VALUES(6,5,'Movie',10)");
        }
        checkUpgrade(UPGRADE);
    }

    /** Optional disposable copy from an installed v65 build, including its WAL if present. */
    @Test
    public void upgradeFieldCopy() {
        String copy = "migration-field-copy.db";
        assumeTrue(context.getDatabasePath(copy).isFile());
        checkUpgrade(copy);
    }

    private void checkUpgrade(String name) {
        context.deleteDatabase(FRESH);
        int target = VideoOpenHelper.getDatabaseVersion();
        try (VideoOpenHelper fresh = new VideoOpenHelper(context, FRESH, target);
             VideoOpenHelper upgrade = new VideoOpenHelper(context, name, target)) {
            Map<String, String> expected = schema(fresh.getWritableDatabase());
            String before;
            try (SQLiteDatabase source = SQLiteDatabase.openDatabase(
                    context.getDatabasePath(name).getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
                assertEquals(65, source.getVersion());
                before = libraryCounts(source);
            }
            SQLiteDatabase db = upgrade.getWritableDatabase();
            Log.i("NovaMigration", "SQLite " + scalar(db, "SELECT sqlite_version()") + ", " + before);
            assertEquals(target, db.getVersion());
            assertEquals(before, libraryCounts(db));
            assertEquals(expected, schema(db));
            assertEquals("0", scalar(db, "SELECT count(*) FROM movie_collection c"
                    + " LEFT JOIN movie_collection_posters p ON c.m_coll_poster_id=p._id"
                    + " LEFT JOIN movie_collection_backdrops b ON c.m_coll_backdrop_id=b._id"
                    + " WHERE NULLIF(c.m_coll_po_large_file,'') IS NOT NULL AND"
                    + " (p.m_coll_id IS NOT c.m_coll_id OR p.m_coll_po_large_file IS NOT c.m_coll_po_large_file)"
                    + " OR NULLIF(c.m_coll_bd_large_file,'') IS NOT NULL AND"
                    + " (b.m_coll_id IS NOT c.m_coll_id OR b.m_coll_bd_large_file IS NOT c.m_coll_bd_large_file)"));
            db.execSQL("INSERT INTO files(_id,remote_id,_data,media_type,volume_hidden)"
                    + " VALUES(-98765,-98765,'/migration-test.mkv',3,0)");
            assertEquals("1", scalar(db, "SELECT count(*) FROM video WHERE _id=-98765"));
        } finally {
            context.deleteDatabase(FRESH);
            context.deleteDatabase(name);
        }
    }

    private static String libraryCounts(SQLiteDatabase db) {
        return scalar(db, "SELECT count(*)||' videos, '||count(bookmark)||' bookmarks, '"
                + "||(SELECT count(*) FROM movie_collection)||' collections' FROM video");
    }

    private static String scalar(SQLiteDatabase db, String sql) {
        return DatabaseUtils.stringForQuery(db, sql, null);
    }

    private static Map<String, String> schema(SQLiteDatabase db) {
        assertEquals("ok", scalar(db, "PRAGMA integrity_check"));
        assertEquals("0", scalar(db, "PRAGMA writable_schema"));
        try (Cursor violations = db.rawQuery("PRAGMA foreign_key_check", null)) {
            assertEquals(0, violations.getCount());
        }
        Map<String, String> schema = new TreeMap<>();
        try (Cursor objects = db.rawQuery("SELECT type,name,sql FROM sqlite_master"
                + " WHERE sql IS NOT NULL AND name NOT LIKE 'sqlite_%'", null)) {
            while (objects.moveToNext()) {
                schema.put(objects.getString(0) + ":" + objects.getString(1),
                        objects.getString(2).replaceAll("\\s+", " "));
            }
        }
        assertTrue(schema.containsKey("index:idx_movie_saga_grid"));
        return schema;
    }
}

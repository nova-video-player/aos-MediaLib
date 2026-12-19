// Copyright 2026 Nova Video Player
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

package com.archos.mediascraper.themoviedb3;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

import com.uwetrottmann.tmdb2.entities.Image;
import com.uwetrottmann.tmdb2.entities.Images;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Rebuildable TMDb metadata only. Selected artwork belongs to movie_collection in media.db.
 * Keep raw paths and languages so a preference change can reorder the same list offline.
 */
final class CollectionArtworkCache extends SQLiteOpenHelper {
    private static final String POSTERS = "movie_collection_posters";
    private static final String BACKDROPS = "movie_collection_backdrops";

    CollectionArtworkCache(Context context) {
        super(context, new File(context.getCacheDir(), "collection-artwork.db").getPath(), null, 1);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        // A successful response may have no images. Missing rows alone cannot signal a miss.
        db.execSQL("CREATE TABLE collections (collection_id INTEGER PRIMARY KEY)");
        for (String table : new String[]{POSTERS, BACKDROPS}) {
            db.execSQL("CREATE TABLE " + table + " (collection_id INTEGER NOT NULL, "
                    + "position INTEGER NOT NULL, path TEXT NOT NULL, language TEXT, "
                    + "PRIMARY KEY (collection_id, position))");
        }
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        db.execSQL("DROP TABLE IF EXISTS " + POSTERS);
        db.execSQL("DROP TABLE IF EXISTS " + BACKDROPS);
        db.execSQL("DROP TABLE IF EXISTS collections");
        onCreate(db);
    }

    boolean contains(long id) {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM collections WHERE collection_id=?", new String[]{Long.toString(id)})) {
            return cursor.moveToFirst();
        }
    }

    Images read(long id) {
        Images images = new Images();
        images.posters = readImages(POSTERS, id);
        images.backdrops = readImages(BACKDROPS, id);
        return images;
    }

    private List<Image> readImages(String table, long id) {
        List<Image> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT path, language FROM " + table + " WHERE collection_id=? ORDER BY position",
                new String[]{Long.toString(id)})) {
            while (cursor.moveToNext()) {
                Image image = new Image();
                image.file_path = cursor.getString(0);
                image.iso_639_1 = cursor.getString(1);
                result.add(image);
            }
        }
        return result;
    }

    void replace(long id, Images images) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            replaceImages(db, POSTERS, id, images.posters);
            replaceImages(db, BACKDROPS, id, images.backdrops);
            db.execSQL("INSERT OR IGNORE INTO collections(collection_id) VALUES (?)", new Object[]{id});
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static void replaceImages(SQLiteDatabase db, String table, long id, List<Image> images) {
        db.delete(table, "collection_id=?", new String[]{Long.toString(id)});
        try (SQLiteStatement insert = db.compileStatement("INSERT INTO " + table
                + " (collection_id, position, path, language) VALUES (?, ?, ?, ?)")) {
            insert.bindLong(1, id);
            int position = 0;
            for (Image image : images) {
                insert.bindLong(2, position++);
                insert.bindString(3, image.file_path);
                if (image.iso_639_1 == null) insert.bindNull(4);
                else insert.bindString(4, image.iso_639_1);
                insert.executeInsert();
            }
        }
    }
}

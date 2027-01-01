// Copyright 2020 Courville Software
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

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Log;

import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore.MovieCollections;
import com.archos.mediaprovider.video.ScraperTables;
import com.archos.mediascraper.MovieTags;
import com.archos.mediascraper.MultiLock;
import com.archos.mediascraper.Scraper;
import com.archos.mediascraper.ScraperImage;
import com.archos.mediascraper.xml.MovieScraper3;
import com.uwetrottmann.tmdb2.entities.Image;
import com.uwetrottmann.tmdb2.entities.Images;
import com.uwetrottmann.tmdb2.services.CollectionsService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import retrofit2.Response;

/** Collection artwork shared by movie scraping and the saga details chooser. */
public class MovieCollectionImages {
    private static final String TAG = MovieCollectionImages.class.getSimpleName();
    private static final boolean DBG = false;

    public final List<ScraperImage> posters = new ArrayList<>();
    public final List<ScraperImage> backdrops = new ArrayList<>();

    private static final MultiLock<Long> locks = new MultiLock<>();

    /** Fetch missing lists for upgraded libraries and NFO imports on first visit. */
    public static MovieCollectionImages load(Context context, long id) {
        return load(context, id, Scraper.getLanguage(context), null);
    }

    static MovieCollectionImages load(Context context, long id, String language, CollectionsService service) {
        MovieCollectionImages result = new MovieCollectionImages();
        if (id <= 0 || id > Integer.MAX_VALUE) return result;
        locks.lock(id);
        try {
            if (needsLookup(context, id)) {
                MovieCollectionImages fetched = fetch(context, id, service);
                if (fetched != null) fetched.save(context, id);
            }
            read(context, id, ScraperImage.Type.COLLECTION_POSTER, language, result.posters);
            read(context, id, ScraperImage.Type.COLLECTION_BACKDROP, language, result.backdrops);
            return result;
        } finally {
            locks.unlock(id);
        }
    }

    private static boolean needsLookup(Context context, long id) {
        try (Cursor cursor = VideoDb.get(context).query(ScraperTables.MOVIE_COLLECTION_TABLE_NAME,
                new String[]{MovieCollections.IMAGES_LOADED}, MovieCollections.ID + "=?",
                new String[]{Long.toString(id)}, null, null, null)) {
            return !cursor.moveToFirst() || cursor.getInt(0) == 0;
        }
    }

    /** Fetch before saving a new movie, but wait for the collection owner to exist before writing. */
    public static MovieCollectionImages scrape(Context context, long id, CollectionsService service, boolean refresh) {
        if (id <= 0 || id > Integer.MAX_VALUE) return null;
        try {
            if (!refresh && !needsLookup(context, id)) return null;
        } catch (RuntimeException e) {
            // Optional artwork must never prevent the movie itself from being scraped.
            Log.w(TAG, "Cannot check collection artwork (" + e.getClass().getSimpleName() + ")");
            return null;
        }
        return fetch(context, id, service);
    }

    private static MovieCollectionImages fetch(Context context, long id, CollectionsService service) {
        try {
            if (service == null) service = MovieScraper3.getCollectionService(context);
            Response<Images> response = service.images((int) id, null).execute();
            if (!response.isSuccessful()) {
                if (response.errorBody() != null) response.errorBody().close();
                Log.w(TAG, "Collection images request failed with HTTP " + response.code());
                return null;
            }
            Images images = response.body();
            if (images == null || (images.id != null && images.id.longValue() != id)
                    || !validList(images.posters) || !validList(images.backdrops)) {
                return null;
            }
            return fromImages(images, Scraper.getLanguage(context));
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Collection artwork unavailable (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    private static boolean validList(List<Image> images) {
        if (images == null) return false;
        for (Image image : images) {
            if (image == null || image.file_path == null || !image.file_path.startsWith("/")) return false;
        }
        return true;
    }

    // Large collections can exceed the provider's batch yield threshold. Commit both lists and
    // the completion marker in one short transaction on the shared media database.
    public void save(Context context, long id) {
        try {
            SQLiteDatabase db = VideoDb.get(context);
            db.beginTransactionNonExclusive();
            try {
                String[] args = {Long.toString(id)};
                ContentValues loaded = new ContentValues();
                loaded.put(MovieCollections.IMAGES_LOADED, 1);
                if (db.update(ScraperTables.MOVIE_COLLECTION_TABLE_NAME, loaded,
                        MovieCollections.ID + "=?", args) != 1) return;
                saveList(db, id, ScraperTables.COLLECTION_POSTERS_TABLE_NAME, MovieCollections.POSTER_ID,
                        ScraperImage.Type.COLLECTION_POSTER, posters);
                saveList(db, id, ScraperTables.COLLECTION_BACKDROPS_TABLE_NAME, MovieCollections.BACKDROP_ID,
                        ScraperImage.Type.COLLECTION_BACKDROP, backdrops);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot store collection artwork (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static void saveList(SQLiteDatabase db, long id, String table, String selected,
                                 ScraperImage.Type type, List<ScraperImage> images) {
        // NULL positions are local/default images. Retain them and any current selection.
        db.execSQL("UPDATE " + table + " SET image_position=-1 WHERE m_coll_id=? AND image_position IS NOT NULL",
                new Object[]{id});
        int position = 0;
        for (ScraperImage image : images) {
            ContentValues values = new ContentValues();
            values.put(MovieCollections.IMAGE_LANGUAGE, image.getLanguage());
            values.put(MovieCollections.IMAGE_POSITION, position++);
            if (db.update(table, values, "m_coll_id=? AND " + type.largeUrlColumn + "=?",
                    new String[]{Long.toString(id), image.getLargeUrl()}) == 0) {
                values.putAll(image.toContentValues(id));
                db.insertOrThrow(table, null, values);
            }
        }
        db.delete(table, "m_coll_id=? AND image_position=-1 AND NOT EXISTS (SELECT 1 FROM movie_collection c"
                        + " WHERE c.m_coll_id=? AND c." + selected + "=" + table + "._id)",
                new String[]{Long.toString(id), Long.toString(id)});
    }

    private static void read(Context context, long id, ScraperImage.Type type, String language,
                             List<ScraperImage> result) {
        try (Cursor cursor = context.getContentResolver().query(type.baseUri, null, MovieCollections.ID + "=?",
                new String[]{Long.toString(id)}, "image_position, _id")) {
            if (cursor == null) return;
            int languageColumn = cursor.getColumnIndexOrThrow(MovieCollections.IMAGE_LANGUAGE);
            while (cursor.moveToNext()) {
                ScraperImage image = ScraperImage.fromCursor(cursor, type);
                image.setLanguage(cursor.getString(languageColumn));
                if (image.getLargeFileF() != null && !image.getLargeFileF().isFile()) image.setLargeFile(null);
                if (image.getLargeFile() != null || image.getLargeUrl() != null) result.add(image);
            }
        }
        result.sort((a, b) -> Integer.compare(priority(a, language), priority(b, language)));
    }

    private static int priority(ScraperImage image, String language) {
        return ImageUtils.Image.languagePriority(image.getLanguage(), language);
    }

    static MovieCollectionImages fromImages(Images images, String language) {
        MovieCollectionImages result = new MovieCollectionImages();
        if (images != null) {
            result.posters.addAll(convert(images.posters, language, true));
            result.backdrops.addAll(convert(images.backdrops, language, false));
        }
        return result;
    }

    private static List<ScraperImage> convert(List<Image> images, String language, boolean poster) {
        Map<String, ScraperImage> unique = new LinkedHashMap<>();
        if (images != null) {
            for (Image entry : images) {
                if (entry == null || entry.file_path == null || !entry.file_path.startsWith("/")) continue;
                String path = entry.file_path;
                ScraperImage image = new ScraperImage(poster ? ScraperImage.Type.COLLECTION_POSTER
                        : ScraperImage.Type.COLLECTION_BACKDROP, null);
                image.setLanguage(entry.iso_639_1);
                ScraperImage previous = unique.get(path);
                if (previous != null && priority(previous, language) <= priority(image, language)) continue;
                if (poster) {
                    image.setLargeUrl(ImageConfiguration.getUrl(path, ImageConfiguration.PosterSize.W342));
                    image.setThumbUrl(ImageConfiguration.getUrl(path, ImageConfiguration.PosterSize.W92));
                } else {
                    image.setLargeUrl(ImageConfiguration.getUrl(path, ImageConfiguration.BackdropSize.W1280));
                    image.setThumbUrl(ImageConfiguration.getUrl(path, ImageConfiguration.BackdropSize.W300));
                }
                unique.put(path, image);
            }
        }
        List<ScraperImage> result = new ArrayList<>(unique.values());
        result.sort((a, b) -> Integer.compare(priority(a, language), priority(b, language)));
        return result;
    }

    public static void downloadCollectionImage(MovieTags tag,
                                         ImageConfiguration.PosterSize posterFullSize,
                                         ImageConfiguration.PosterSize posterThumbSize,
                                         ImageConfiguration.BackdropSize backdropFullSize,
                                         ImageConfiguration.BackdropSize backdropThumbSize,
                                         String nameSeed, Context context) {
        if (tag.getCollectionId() != -1) {
            String path = tag.getCollectionPosterPath();
            if (DBG) Log.d(TAG, "downloadCollectionImage: treating collection poster " + path);
            String fullUrl, thumbUrl;
            ScraperImage image;
            if (path != null) {
                fullUrl = ImageConfiguration.getUrl(path, posterFullSize);
                thumbUrl = ImageConfiguration.getUrl(path, posterThumbSize);
                image = new ScraperImage(ScraperImage.Type.COLLECTION_POSTER, nameSeed);
                image.setLargeUrl(fullUrl);
                image.setThumbUrl(thumbUrl);
                image.generateFileNames(context);
                image.download(context);
                tag.setCollectionPosterLargeFile(image.getLargeFile());
                tag.setCollectionPosterLargeUrl(fullUrl);
                tag.setCollectionPosterThumbFile(image.getThumbFile());
                tag.setCollectionPosterThumbUrl(thumbUrl);
            }

            path = tag.getCollectionBackdropPath();
            if (DBG) Log.d(TAG, "downloadCollectionImage: treating collection backdrop " + path);
            if (path != null) {
                fullUrl = ImageConfiguration.getUrl(path, backdropFullSize);
                thumbUrl = ImageConfiguration.getUrl(path, backdropThumbSize);
                image = new ScraperImage(ScraperImage.Type.COLLECTION_BACKDROP, nameSeed);
                image.setLargeUrl(fullUrl);
                image.setThumbUrl(thumbUrl);
                image.generateFileNames(context);
                image.download(context);
                tag.setCollectionBackdropLargeFile(image.getLargeFile());
                tag.setCollectionBackdropLargeUrl(fullUrl);
                tag.setCollectionBackdropThumbFile(image.getThumbFile());
                tag.setCollectionBackdropThumbUrl(thumbUrl);
            }
        }
    }

}

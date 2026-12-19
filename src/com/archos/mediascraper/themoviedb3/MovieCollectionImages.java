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

import android.content.Context;
import android.database.sqlite.SQLiteException;
import android.util.Log;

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
import java.util.LinkedHashSet;
import java.util.List;

import retrofit2.Response;

/** Collection artwork shared by movie scraping and the saga details chooser. */
public class MovieCollectionImages {
    private static final String TAG = MovieCollectionImages.class.getSimpleName();
    private static final boolean DBG = false;

    public final List<ScraperImage> posters = new ArrayList<>();
    public final List<ScraperImage> backdrops = new ArrayList<>();

    private static final MultiLock<Long> locks = new MultiLock<>();

    /** Blocking lookup. Only legacy libraries, evicted entries and failed scrapes need TMDb here. */
    public static MovieCollectionImages load(Context context, long collectionId) throws IOException {
        return fromImages(lookup(context, collectionId, null, false), Scraper.getLanguage(context));
    }

    /** Do not let an optional artwork failure abort a movie scrape or erase a previous list. */
    public static void cacheForScrape(Context context, long collectionId, CollectionsService service,
                                      boolean refresh) {
        try {
            lookup(context, collectionId, service, refresh);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Collection artwork unavailable (" + e.getClass().getSimpleName() + ")");
        }
    }

    // A non-null service is a scraper warming the cache. Avoid reading every row for every
    // movie in a collection. The per-ID lock coalesces concurrent scrapes and first opens.
    private static Images lookup(Context context, long id, CollectionsService service,
                                 boolean refresh) throws IOException {
        if (id <= 0 || id > Integer.MAX_VALUE) return null;
        locks.lock(id);
        try (CollectionArtworkCache cache = new CollectionArtworkCache(context)) {
            if (!refresh) {
                try {
                    if (cache.contains(id)) return service == null ? cache.read(id) : null;
                } catch (SQLiteException e) {
                    Log.w(TAG, "Cannot read collection artwork cache (" + e.getClass().getSimpleName() + ")");
                }
            }
            // No transaction spans the network request. Request all languages as the chooser
            // ranks them locally, including when the preferred language changes later.
            if (service == null) service = MovieScraper3.getCollectionService(context);
            Response<Images> response = service.images((int) id, null).execute();
            if (!response.isSuccessful()) {
                if (response.errorBody() != null) response.errorBody().close();
                throw new IOException("Collection images request failed with HTTP " + response.code());
            }
            Images images = response.body();
            if (images == null || (images.id != null && images.id.longValue() != id)
                    || !validList(images.posters) || !validList(images.backdrops)) {
                throw new IOException("Incomplete collection images response");
            }
            try {
                cache.replace(id, images);
            } catch (SQLiteException e) {
                Log.w(TAG, "Cannot cache collection artwork (" + e.getClass().getSimpleName() + ")");
            }
            return images;
        } finally {
            locks.unlock(id);
        }
    }

    private static boolean validList(List<Image> images) {
        if (images == null) return false;
        for (Image image : images) {
            if (image == null || image.file_path == null || !image.file_path.startsWith("/")) return false;
        }
        return true;
    }

    static MovieCollectionImages fromImages(Images images, String language) {
        MovieCollectionImages result = new MovieCollectionImages();
        if (images == null) return result;
        for (String path : paths(images.posters, language)) {
            ScraperImage image = new ScraperImage(ScraperImage.Type.COLLECTION_POSTER, null);
            image.setLargeUrl(ImageConfiguration.getUrl(path, ImageConfiguration.PosterSize.W342));
            image.setThumbUrl(ImageConfiguration.getUrl(path, ImageConfiguration.PosterSize.W92));
            result.posters.add(image);
        }
        for (String path : paths(images.backdrops, language)) {
            ScraperImage image = new ScraperImage(ScraperImage.Type.COLLECTION_BACKDROP, null);
            image.setLargeUrl(ImageConfiguration.getUrl(path, ImageConfiguration.BackdropSize.W1280));
            image.setThumbUrl(ImageConfiguration.getUrl(path, ImageConfiguration.BackdropSize.W300));
            result.backdrops.add(image);
        }
        return result;
    }

    private static Iterable<String> paths(List<Image> images, String language) {
        List<ImageUtils.Image> ranked = new ArrayList<>();
        if (images != null) {
            for (Image image : images) {
                if (image == null || image.file_path == null || !image.file_path.startsWith("/")) continue;
                ranked.add(new ImageUtils.Image(image.file_path, image.iso_639_1, language, ranked.size()));
            }
        }
        return new LinkedHashSet<>(ImageUtils.getSortedPaths(ranked));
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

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
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediascraper.MovieTags;
import com.archos.mediascraper.ScraperImage;

import com.uwetrottmann.tmdb2.entities.Image;
import com.uwetrottmann.tmdb2.entities.Images;
import com.uwetrottmann.tmdb2.services.CollectionsService;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

import retrofit2.Call;
import retrofit2.Response;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class MovieCollectionImagesTest {
    private Context context;
    private SQLiteDatabase db;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(context);
        Robolectric.setupContentProvider(VideoProvider.class, ScraperStore.AUTHORITY);
        db = VideoDb.get(context);
        // VideoDb keeps its process-wide holder open across Robolectric test methods.
        db.delete("movie_collection", "m_coll_id IN (10,20,30,31)", null);
        db.execSQL("INSERT INTO movie_collection(m_coll_id,m_coll_name) VALUES(10,'A'),(20,'B'),(30,'C'),(31,'D')");
    }

    private void scrape(int id, CollectionsService service, boolean refresh) {
        MovieCollectionImages images = MovieCollectionImages.scrape(context, id, service, refresh);
        if (images != null) images.save(context, id);
    }

    private static Image image(String path, String language) {
        Image image = new Image();
        image.file_path = path;
        image.iso_639_1 = language;
        return image;
    }

    @Test
    public void prioritizesPreferredLanguageAndDeduplicatesWithinEachType() {
        Images images = new Images();
        images.posters = Arrays.asList(image("/en.jpg", "en"), image("/fr.jpg", "fr"),
                image("/fr.jpg", "en"), image(null, "fr"), null);
        images.backdrops = Arrays.asList(image("/wide.jpg", null), image("/wide.jpg", null));
        MovieCollectionImages result = MovieCollectionImages.fromImages(images, "fr");
        assertEquals(2, result.posters.size());
        assertTrue(result.posters.get(0).getLargeUrl().endsWith("/w342/fr.jpg"));
        assertTrue(result.posters.get(1).getThumbUrl().endsWith("/w92/en.jpg"));
        assertEquals(1, result.backdrops.size());
        assertTrue(result.backdrops.get(0).getLargeUrl().endsWith("/w1280/wide.jpg"));
        assertTrue(result.backdrops.get(0).getThumbUrl().endsWith("/w300/wide.jpg"));
    }

    @Test
    public void emptyResponsesHaveNoChoices() {
        assertTrue(MovieCollectionImages.fromImages(null, "en").posters.isEmpty());
        assertTrue(MovieCollectionImages.fromImages(new Images(), "en").backdrops.isEmpty());
    }

    private static Images response(int id, String path) {
        Images images = new Images();
        images.id = id;
        images.posters = Collections.singletonList(image(path, "fr"));
        images.backdrops = Collections.singletonList(image("/wide.jpg", null));
        return images;
    }

    @SuppressWarnings("unchecked")
    @Test
    public void repeatedMovieScrapesAndDetailsShareOneCatalogAcrossReopens() throws IOException {
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        when(service.images(10, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(response(10, "/initial.jpg")))
                .thenReturn(Response.success(response(10, "/fresh.jpg")));

        scrape(10, service, false);
        scrape(10, service, false);
        verify(call).execute();
        MovieCollectionImages initial = MovieCollectionImages.load(context, 10);
        assertEquals(1, initial.posters.size());
        assertTrue(initial.posters.get(0).getLargeUrl().endsWith("/initial.jpg"));
        assertTrue(initial.backdrops.get(0).getThumbUrl().endsWith("/w300/wide.jpg"));

        scrape(10, service, true);
        verify(call, times(2)).execute();
        MovieCollectionImages refreshed = MovieCollectionImages.load(context, 10);
        assertEquals(1, refreshed.posters.size());
        assertTrue(refreshed.posters.get(0).getLargeUrl().endsWith("/fresh.jpg"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void failuresRetryAndPartialRefreshKeepsTheLastCompleteResponse() throws IOException {
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        Images partial = response(20, "/partial.jpg");
        partial.backdrops = null;
        when(service.images(20, null)).thenReturn(call);
        when(call.execute()).thenThrow(new IOException("offline"))
                .thenReturn(Response.success(response(20, "/complete.jpg")))
                .thenReturn(Response.success(partial))
                .thenThrow(new IOException("offline"));

        scrape(20, service, false);
        scrape(20, service, false);
        scrape(20, service, true);
        scrape(20, service, true);
        verify(call, times(4)).execute();
        MovieCollectionImages saved = MovieCollectionImages.load(context, 20);
        assertTrue(saved.posters.get(0).getLargeUrl().endsWith("/complete.jpg"));
        assertEquals(1, saved.backdrops.size());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void emptyListsAreCachedAndLanguageChangesReorderWithoutNetwork() throws IOException {
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        Images empty = new Images();
        empty.posters = Collections.emptyList();
        empty.backdrops = Collections.emptyList();
        when(service.images(30, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(empty));
        scrape(30, service, false);
        scrape(30, service, false);
        verify(call).execute();

        Images multilingual = response(31, "/de.jpg");
        multilingual.posters = Arrays.asList(image("/en.jpg", "en"), image("/de.jpg", "de"));
        MovieCollectionImages.fromImages(multilingual, "en").save(context, 31);
        assertTrue(MovieCollectionImages.load(context, 30, "en", service).posters.isEmpty());
        assertTrue(MovieCollectionImages.load(context, 31, "de", service).posters.get(0).getLargeUrl().endsWith("/de.jpg"));
        assertTrue(MovieCollectionImages.load(context, 31, "en", service).posters.get(0).getLargeUrl().endsWith("/en.jpg"));
        verify(call).execute();
    }

    @SuppressWarnings("unchecked")
    @Test
    public void migratedSelectionLoadsAlternativesOnceAndSurvivesRefresh() throws IOException {
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        when(service.images(10, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(response(10, "/new.jpg")));
        db.execSQL("INSERT INTO movie_collection_posters(m_coll_id,m_coll_po_large_url) VALUES (10,'legacy.jpg')");
        db.execSQL("UPDATE movie_collection SET m_coll_poster_id=(SELECT _id FROM movie_collection_posters WHERE m_coll_id=10),"
                + "m_coll_po_large_url='legacy.jpg' WHERE m_coll_id=10");
        MovieCollectionImages choices = MovieCollectionImages.load(context, 10, "fr", service);
        assertEquals(2, choices.posters.size());
        ScraperImage selected = choices.posters.get(0);
        assertEquals(10, selected.getRemoteId());
        assertTrue(selected.setAsDefault(context));
        MovieCollectionImages.fromImages(response(10, "/replacement.jpg"), "fr").save(context, 10);
        choices = MovieCollectionImages.load(context, 10, "fr", service);
        verify(call).execute();
        assertEquals(3, choices.posters.size());
        assertEquals(selected.getId(), DatabaseUtils.longForQuery(db,
                "SELECT m_coll_poster_id FROM movie_collection WHERE m_coll_id=10", null));
        assertEquals(selected.getLargeUrl(), DatabaseUtils.stringForQuery(db,
                "SELECT m_coll_po_large_url FROM movie_collection WHERE m_coll_id=10", null));
        assertEquals(0, DatabaseUtils.longForQuery(db,
                "SELECT m_coll_images_loaded FROM movie_collection WHERE m_coll_id=20", null));
    }

    @Test
    public void staleChooserCannotOverwriteReusedImageId() {
        MovieCollectionImages.fromImages(response(10, "/old.jpg"), "en").save(context, 10);
        ScraperImage old = MovieCollectionImages.load(context, 10, "en", null).posters.get(0);
        db.delete("movie_collection_posters", "m_coll_id=10", null);
        db.execSQL("INSERT INTO movie_collection_posters(_id,m_coll_id,m_coll_po_large_url) VALUES(?,10,'new.jpg')",
                new Object[]{old.getId()});
        assertFalse(old.setAsDefault(context));
        assertEquals("new.jpg", DatabaseUtils.stringForQuery(db,
                "SELECT m_coll_po_large_url FROM movie_collection_posters WHERE m_coll_id=10", null));
        assertEquals(0, DatabaseUtils.longForQuery(db,
                "SELECT count(m_coll_poster_id) FROM movie_collection WHERE m_coll_id=10", null));
    }

    @Test
    public void movieSaveCreatesTheOwnerBeforeItsArtwork() {
        db.execSQL("INSERT INTO files(_id,remote_id,_data) VALUES(100,100,'/movie.mkv')");
        MovieTags tags = new MovieTags();
        tags.setTitle("Example");
        tags.setCollectionId(100);
        tags.setCollectionName("New saga");
        tags.setCollectionPosterLargeUrl("https://image.tmdb.org/t/p/w342/image.jpg");
        tags.setCollectionImages(MovieCollectionImages.fromImages(response(100, "/image.jpg"), "fr"));
        assertTrue(tags.save(context, 100) > 0);
        assertEquals(1, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM movie_collection_posters "
                + "WHERE m_coll_id=100", null));
        assertEquals(1, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM movie_collection c "
                + "JOIN movie_collection_posters p ON c.m_coll_poster_id=p._id AND c.m_coll_id=p.m_coll_id "
                + "WHERE c.m_coll_id=100 AND m_coll_images_loaded=1", null));
        assertEquals(1, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM movie_collection_backdrops "
                + "WHERE m_coll_id=100", null));
        assertNull(MovieCollectionImages.scrape(context, 100, mock(CollectionsService.class), false));
    }
}

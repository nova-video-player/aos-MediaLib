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

package com.archos.mediascraper.xml;

import android.content.Context;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediascraper.MovieTags;
import com.uwetrottmann.tmdb2.entities.Collection;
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
import java.util.Collections;

import retrofit2.Call;
import retrofit2.Response;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class ManualMovieRefreshTest {
    private Context context;
    private SQLiteDatabase db;
    private final CollectionsService service = mock(CollectionsService.class);

    @SuppressWarnings("unchecked")
    @Before
    public void setUp() throws IOException {
        context = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(context);
        Robolectric.setupContentProvider(VideoProvider.class, ScraperStore.AUTHORITY);
        db = VideoDb.get(context);
        db.delete("files", "_id=8091", null);
        db.delete("movie_collection", "m_coll_id=8091", null);
        db.execSQL("INSERT INTO files(_id,remote_id,_data) VALUES(8091,8091,'/alien.mkv')");
        MovieTags initial = movie();
        initial.setCollectionName("Stored");
        initial.setCollectionDescription("Stored plot");
        initial.setCollectionPosterLargeFile("selected.jpg");
        initial.setCollectionBackdropLargeFile("selected-wide.jpg");
        assertTrue(initial.save(context, 8091) > 0);
        db.execSQL("UPDATE movie_collection SET m_coll_images_loaded=1 WHERE m_coll_id=8091");

        Images images = new Images();
        images.id = 8091;
        images.posters = Collections.emptyList();
        images.backdrops = Collections.emptyList();
        Call<Images> call = mock(Call.class);
        when(service.images(8091, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(images));
    }

    private MovieTags movie() {
        MovieTags tag = new MovieTags();
        tag.setFile(Uri.parse("file:///alien.mkv"));
        tag.setTitle("Alien");
        tag.setCollectionId(8091);
        tag.setCollectionName("Movie response");
        return tag;
    }

    private String stored(String expression) {
        return DatabaseUtils.stringForQuery(db, "SELECT " + expression + " FROM movie_collection WHERE m_coll_id=8091", null);
    }

    @SuppressWarnings("unchecked")
    @Test
    public void firstAutomaticMovieFetchesSummaryAndArtworkForANewSaga() throws IOException {
        db.delete("movie_collection", "m_coll_id=8091", null);
        Collection summary = new Collection();
        summary.id = 8091;
        summary.name = "New saga";
        summary.overview = "New plot";
        Call<Collection> call = mock(Call.class);
        when(service.summary(8091, "fr")).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(summary));

        MovieTags first = movie();
        MovieScraper3.scrapeCollection(context, first, "fr", service, false);
        verify(service).images(8091, null);
        verify(call).execute();
        assertTrue(first.save(context, 8091) > 0);
        assertEquals("New saga:New plot:1", stored("m_coll_name||':'||m_coll_description||':'||m_coll_images_loaded"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void manualRefreshUpdatesSummaryAndPreservesSelectionsAcrossAutomaticScans() throws IOException {
        String selections = "m_coll_poster_id||':'||m_coll_backdrop_id||':'||m_coll_po_large_file||':'||m_coll_bd_large_file";
        String original = stored(selections);
        Collection summary = new Collection();
        summary.id = 8091;
        summary.name = "Updated";
        summary.overview = "New plot";
        summary.poster_path = "/different.jpg";
        summary.backdrop_path = "/different-wide.jpg";
        Call<Collection> call = mock(Call.class);
        when(service.summary(8091, "fr")).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(summary));
        MovieTags refreshed = movie();
        MovieScraper3.scrapeCollection(context, refreshed, "fr", service, true);
        verify(service).images(8091, null);
        verify(call).execute();
        assertEquals("Stored", stored("m_coll_name"));
        assertTrue(refreshed.save(context, 8091) > 0);
        assertEquals("Updated:Updated:New plot", stored("m_coll_name||':'||m_coll_sort_name||':'||m_coll_description"));
        assertEquals(original, stored(selections));

        CollectionsService automatic = mock(CollectionsService.class);
        MovieTags next = movie();
        MovieScraper3.scrapeCollection(context, next, "fr", automatic, false);
        verifyNoInteractions(automatic);
        assertEquals("Updated", next.getCollectionName());
        assertEquals("New plot", next.getCollectionDescription());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void unavailableAndBlankSummaryFieldsKeepStoredValues() throws IOException {
        Collection partial = new Collection();
        partial.id = 8091;
        partial.name = "   ";
        Call<Collection> call = mock(Call.class);
        when(service.summary(8091, "fr")).thenReturn(call);
        when(call.execute()).thenThrow(new IOException("offline")).thenReturn(Response.success(partial));
        for (int attempt = 0; attempt < 2; attempt++) {
            MovieTags tag = movie();
            MovieScraper3.scrapeCollection(context, tag, "fr", service, true);
            assertTrue(tag.save(context, 8091) > 0);
            assertEquals("Stored:Stored plot", stored("m_coll_name||':'||m_coll_description"));
        }
    }
}

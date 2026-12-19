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

import com.uwetrottmann.tmdb2.entities.Image;
import com.uwetrottmann.tmdb2.entities.Images;
import com.uwetrottmann.tmdb2.services.CollectionsService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

import retrofit2.Call;
import retrofit2.Response;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class MovieCollectionImagesTest {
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
        Context context = RuntimeEnvironment.getApplication();
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        when(service.images(10, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(response(10, "/initial.jpg")))
                .thenReturn(Response.success(response(10, "/fresh.jpg")));

        MovieCollectionImages.cacheForScrape(context, 10, service, false);
        MovieCollectionImages.cacheForScrape(context, 10, service, false);
        verify(call).execute();
        MovieCollectionImages initial = MovieCollectionImages.load(context, 10);
        assertEquals(1, initial.posters.size());
        assertTrue(initial.posters.get(0).getLargeUrl().endsWith("/initial.jpg"));
        assertTrue(initial.backdrops.get(0).getThumbUrl().endsWith("/w300/wide.jpg"));

        MovieCollectionImages.cacheForScrape(context, 10, service, true);
        verify(call, times(2)).execute();
        MovieCollectionImages refreshed = MovieCollectionImages.load(context, 10);
        assertEquals(1, refreshed.posters.size());
        assertTrue(refreshed.posters.get(0).getLargeUrl().endsWith("/fresh.jpg"));
    }

    @SuppressWarnings("unchecked")
    @Test
    public void failuresRetryAndPartialRefreshKeepsTheLastCompleteResponse() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        Images partial = response(20, "/partial.jpg");
        partial.backdrops = null;
        when(service.images(20, null)).thenReturn(call);
        when(call.execute()).thenThrow(new IOException("offline"))
                .thenReturn(Response.success(response(20, "/complete.jpg")))
                .thenReturn(Response.success(partial))
                .thenThrow(new IOException("offline"));

        MovieCollectionImages.cacheForScrape(context, 20, service, false);
        MovieCollectionImages.cacheForScrape(context, 20, service, false);
        MovieCollectionImages.cacheForScrape(context, 20, service, true);
        MovieCollectionImages.cacheForScrape(context, 20, service, true);
        verify(call, times(4)).execute();
        MovieCollectionImages saved = MovieCollectionImages.load(context, 20);
        assertTrue(saved.posters.get(0).getLargeUrl().endsWith("/complete.jpg"));
        assertEquals(1, saved.backdrops.size());
    }

    @SuppressWarnings("unchecked")
    @Test
    public void emptyListsAreCachedAndLanguageChangesReorderWithoutNetwork() throws IOException {
        Context context = RuntimeEnvironment.getApplication();
        CollectionsService service = mock(CollectionsService.class);
        Call<Images> call = mock(Call.class);
        Images empty = new Images();
        empty.posters = Collections.emptyList();
        empty.backdrops = Collections.emptyList();
        when(service.images(30, null)).thenReturn(call);
        when(call.execute()).thenReturn(Response.success(empty));
        MovieCollectionImages.cacheForScrape(context, 30, service, false);
        MovieCollectionImages.cacheForScrape(context, 30, service, false);
        verify(call).execute();

        try (CollectionArtworkCache cache = new CollectionArtworkCache(context)) {
            Images multilingual = response(31, "/de.jpg");
            multilingual.posters = Arrays.asList(image("/en.jpg", "en"), image("/de.jpg", "de"));
            cache.replace(31, multilingual);
            assertTrue(cache.contains(30));
            assertTrue(cache.read(30).posters.isEmpty());
            Images saved = cache.read(31);
            assertTrue(MovieCollectionImages.fromImages(saved, "de").posters.get(0).getLargeUrl().endsWith("/de.jpg"));
            assertTrue(MovieCollectionImages.fromImages(saved, "en").posters.get(0).getLargeUrl().endsWith("/en.jpg"));
        }
    }
}

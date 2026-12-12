// Copyright 2025 Courville Software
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

package com.archos.mediascraper.preprocess;

import android.content.Context;
import android.net.Uri;
import androidx.test.core.app.ApplicationProvider;
import android.preference.PreferenceManager;
import com.archos.mediascraper.ScrapeSearchResult;
import com.archos.mediascraper.ScrapeStatus;
import com.archos.mediascraper.Scraper;
import com.archos.mediascraper.SearchResult;
import com.archos.mediascraper.perf.PerfCacheTmdb;
import com.archos.mediascraper.themoviedb3.SearchMovie2;
import com.archos.mediascraper.themoviedb3.SearchMovieResult;
import com.archos.mediascraper.xml.MovieScraper3;
import com.archos.mediascraper.xml.ShowScraper4;
import com.archos.filecorelibrary.FileUtilsQ;
import com.archos.medialib.R;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class ScraperIntegrationTest {

    private static final String STUB_TMDB_API_KEY = "051012651ba326cf5b1e2f482342eaa2";

    private Context context;
    private Scraper scraper;
    private PerfCacheTmdb cachedTmdb;

    @Before
    public void setUp() throws Exception {
        context = spy(ApplicationProvider.getApplicationContext());
        // Stub the API key to avoid resource lookup failure in library test context
        doReturn(STUB_TMDB_API_KEY).when(context).getString(R.string.tmdb_api_key);

        // Initialize FileUtilsQ to ensure static fields like publicAppDirectory are set
        FileUtilsQ.getInstance(context);

        scraper = new Scraper(context);

        // Opt-in: NOVA_TEST_CACHE_DIR replays TMDb responses from a long-lived on-disk cache
        // (see MediaLib/test/java/com/archos/mediascraper/perf/PerfCacheTmdb.java) instead of
        // hitting the live API, for fast/offline local iteration. Left unset (the default), this
        // test still exercises real, live TMDb data so it keeps catching correctness drift - do
        // not enable in CI.
        String cacheDirPath = System.getenv("NOVA_TEST_CACHE_DIR");
        if (cacheDirPath != null && !cacheDirPath.isBlank()) {
            cachedTmdb = new PerfCacheTmdb(STUB_TMDB_API_KEY, new File(cacheDirPath));
            System.out.println("ScraperIntegrationTest: using TMDb response cache at " + cacheDirPath);
            swapStaticTmdb(cachedTmdb);
        }
    }

    @After
    public void tearDown() throws Exception {
        if (cachedTmdb != null) {
            // Avoid leaking the cached client into any other test class running afterward in the
            // same JVM/classloader: next access will lazily reauth() with a real client again.
            swapStaticTmdb(null);
        }
    }

    private static void swapStaticTmdb(PerfCacheTmdb perfTmdb) throws Exception {
        setStaticField(MovieScraper3.class, "tmdb", perfTmdb);
        setStaticField(MovieScraper3.class, "searchService", perfTmdb != null ? perfTmdb.searchService() : null);
        setStaticField(MovieScraper3.class, "moviesService", perfTmdb != null ? perfTmdb.moviesService() : null);
        setStaticField(MovieScraper3.class, "collectionService", perfTmdb != null ? perfTmdb.collectionService() : null);
        setStaticField(ShowScraper4.class, "tmdb", perfTmdb);
    }

    private static void setStaticField(Class<?> clazz, String name, Object value) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    @Test
    public void skipsNumericFallbackHeadsButSearchesNumericMovieTitles() {
        List<String> queries = new ArrayList<>();
        SearchMovieResult missing = new SearchMovieResult();
        missing.status = ScrapeStatus.NOT_FOUND;
        try (MockedStatic<SearchMovie2> searches = mockStatic(SearchMovie2.class)) {
            searches.when(() -> SearchMovie2.search(anyString(), anyString(), nullable(String.class),
                    anyInt(), any(), anyBoolean())).thenAnswer(call -> {
                queries.add(call.getArgument(0));
                return missing;
            });
            for (String filename : new String[]{"1941 - Soupçons.mkv", "101 - Presenting Senor Zorro.mkv",
                    "1942 [group] - Missing Title.mkv", "1984.mkv", "Aliens, le retour.mkv"}) {
                Uri file = Uri.fromFile(new File("/movies", filename));
                scraper.getBestMatches(SearchPreprocessor.instance().parseFileBased(file, file), 1);
            }
        }
        assertTrue(queries.contains("Soupçons"));
        assertTrue(queries.contains("Presenting Senor Zorro"));
        assertTrue(queries.contains("1984"));
        assertTrue(queries.contains("Aliens"));
        assertFalse(queries.contains("1941"));
        assertFalse(queries.contains("1942"));
        assertFalse(queries.contains("101"));
    }

    @Test
    public void testScrapingFromCsv() throws Exception {
        InputStream inputStream = getClass().getClassLoader().getResourceAsStream("scraper_test_cases.csv");
        assertNotNull("Could not find scraper_test_cases.csv", inputStream);

        List<String> errors = new java.util.ArrayList<>();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;

                String[] parts = line.split("\\|");
                if (parts.length < 4) {
                    System.err.println("Skipping invalid line " + lineNumber + ": " + line);
                    continue;
                }

                String uriString = parts[0];
                String type = parts[1];
                String expectedTitle = parts[2];
                String expectedIdStr = parts[3];
                int expectedId = Integer.parseInt(expectedIdStr);
                String language = parts.length >= 5 ? parts[4] : "en";
                // Optional 6th column: expected id after the real auto-scrape path (Scraper.getAutoDetails),
                // which can differ from the search-ranking top match (expectedId) when the title-collision
                // cascade fallback kicks in (see ShowScraper4.searchWithTitleCollisionFallback). Defaults to
                // expectedId, which holds for the overwhelming majority of cases where no cascade is needed.
                // The sentinel value "skip" opts a line out of the AUTO-DETAILS assertion entirely, for cases
                // that are only meant to validate search-ranking (e.g. no genuine episode exists on TMDb for
                // the locally-parsed season/episode under the matched show).
                String autoDetailField = parts.length >= 6 ? parts[5].trim() : "";
                boolean skipAutoDetail = "skip".equalsIgnoreCase(autoDetailField);
                int expectedAutoDetailId = (!skipAutoDetail && !autoDetailField.isEmpty()) ? Integer.parseInt(autoDetailField) : expectedId;

                System.out.println("Testing URI: " + uriString + " (Type: " + type + ", Lang: " + language + ")");

                // Set language in preferences
                PreferenceManager.getDefaultSharedPreferences(context).edit().putString("favScraperLang", language).commit();

                try {
                    Uri uri = Uri.parse(uriString);
                    SearchInfo info = SearchPreprocessor.instance().parseFileBased(uri, uri);

                    if (info == null) {
                        errors.add("SearchInfo is null for " + uriString);
                        continue;
                    }

                    // Print parsed details
                    if (info.isTvShow()) {
                        TvShowSearchInfo tvShowInfo = (TvShowSearchInfo) info;
                        System.out.println(String.format(Locale.ROOT, "  -> PREPROCESSED: Name='%s' Year=%s S%02dE%02d Suggestion='%s'", 
                            tvShowInfo.getShowName(), tvShowInfo.getFirstAiredYear(), tvShowInfo.getSeason(), tvShowInfo.getEpisode(), tvShowInfo.getSearchSuggestion()));
                    } else {
                        MovieSearchInfo movieInfo = (MovieSearchInfo) info;
                        System.out.println(String.format(Locale.ROOT, "  -> PREPROCESSED: Name='%s' Year=%s Suggestion='%s'", 
                            movieInfo.getName(), movieInfo.getYear(), movieInfo.getSearchSuggestion()));
                    }

                    // Verify type detection
                    if ("Movie".equalsIgnoreCase(type) && info.isTvShow()) {
                         errors.add("Expected Movie but got TvShow for " + uriString);
                    } else if ("Show".equalsIgnoreCase(type) && !info.isTvShow()) {
                         errors.add("Expected TvShow but got Movie for " + uriString);
                    }

                    // Perform Scrape
                    ScrapeSearchResult result = scraper.getBestMatches(info, 1);

                    if (result == null) {
                        errors.add("Scrape result is null for " + uriString);
                        continue;
                    }
                    
                    if (result.results != null && !result.results.isEmpty()) {
                        SearchResult topMatch = result.results.get(0);
                        boolean found = false;
                        int foundPosition = -1;
                        for (SearchResult match : result.results) {
                            foundPosition++;
                            if (match.getId() == expectedId) {
                                found = true;
                                StringBuilder sb = new StringBuilder();
                                sb.append("  -> MATCH FOUND #").append(foundPosition + 1).append(": ").append(match.getTitle());
                                sb.append(" (ID: ").append(match.getId()).append(")");
                                if (match.getReleaseOrFirstAiredDate() != null) {
                                    sb.append(" [Release: ").append(new java.text.SimpleDateFormat("yyyy", Locale.ROOT).format(match.getReleaseOrFirstAiredDate())).append("]");
                                }
                                if (match.isTvShow()) {
                                    int s = match.getOriginSearchSeason();
                                    int e = match.getOriginSearchEpisode();
                                    if (s >= 0 && e >= 0) {
                                        sb.append(String.format(Locale.ROOT, " S%02dE%02d", s, e));
                                    }
                                }
                                System.out.println(sb.toString());
                                if (match.isTvShow()) {
                                    android.os.Bundle options = new android.os.Bundle();
                                    options.putInt(Scraper.ITEM_REQUEST_SEASON, match.getOriginSearchSeason());
                                    options.putInt(Scraper.ITEM_REQUEST_EPISODE, match.getOriginSearchEpisode());
                                    com.archos.mediascraper.ScrapeDetailResult detailResult = scraper.getDetails(match, options);
                                    if (detailResult != null && detailResult.tag != null) {
                                        if (detailResult.tag instanceof com.archos.mediascraper.EpisodeTags) {
                                            com.archos.mediascraper.EpisodeTags epTag = (com.archos.mediascraper.EpisodeTags) detailResult.tag;
                                            System.out.println(String.format(Locale.ROOT, "  -> DETAILS: Title='%s' Plot='%s' Picture='%s' Poster='%s'",
                                                epTag.getTitle(), epTag.getPlot(), epTag.getEpisodePicture(), epTag.getDefaultPoster() != null ? epTag.getDefaultPoster().getLargeUrl() : "null"));
                                        }
                                    }
                                }
                                break;
                            }
                        }

                        if (topMatch.getId() != expectedId) {
                            String errorMsg = "TOP ID MISMATCH for " + uriString + ". Expected ID " + expectedId +
                                    ". Top result: " + topMatch.getTitle() + " (" + topMatch.getId() + ")" +
                                    (found ? ". Expected result was at position " + (foundPosition + 1) : ". Expected result was not returned");
                            System.out.println("  -> " + errorMsg);
                            errors.add(errorMsg);
                        }
                    } else {
                        String errorMsg = "No search results found for " + uriString + " (Status: " + result.status + ")";
                        System.err.println("  -> " + errorMsg);
                        errors.add(errorMsg);
                    }

                    // Validate the real auto-scrape path (Scraper.getAutoDetails), which is what
                    // actual library scraping uses end-to-end. This also exercises the
                    // title-collision cascade fallback (ShowScraper4.searchWithTitleCollisionFallback)
                    // for ambiguous title collisions, not just the search-ranking step above.
                    if (skipAutoDetail) {
                        System.out.println("  -> AUTO-DETAILS: skipped (search-ranking only test case)");
                    } else {
                        com.archos.mediascraper.ScrapeDetailResult autoResult = scraper.getAutoDetails(info);
                        if (autoResult == null || autoResult.tag == null) {
                            errors.add("AUTO-DETAILS: no tag returned for " + uriString);
                        } else if (info.isTvShow()) {
                            if (autoResult.tag instanceof com.archos.mediascraper.EpisodeTags) {
                                com.archos.mediascraper.EpisodeTags autoEpTag = (com.archos.mediascraper.EpisodeTags) autoResult.tag;
                                java.text.SimpleDateFormat dayFormat = new java.text.SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
                                java.util.Date aired = autoEpTag.getAired();
                                java.util.Date premiered = autoEpTag.getShowTags() != null ? autoEpTag.getShowTags().getPremiered() : null;
                                System.out.println(String.format(Locale.ROOT, "  -> AUTO-DETAILS: ShowId=%d Title='%s' S%02dE%02d Aired=%s ShowPremiered=%s",
                                    autoEpTag.getShowId(), autoEpTag.getTitle(), autoEpTag.getSeason(), autoEpTag.getEpisode(),
                                    aired != null ? dayFormat.format(aired) : "null", premiered != null ? dayFormat.format(premiered) : "null"));
                                if (autoEpTag.getShowId() != expectedAutoDetailId) {
                                    errors.add("AUTO-DETAILS SHOW ID MISMATCH for " + uriString + ". Expected " + expectedAutoDetailId + " but got " + autoEpTag.getShowId());
                                }
                                if (autoEpTag.getTitle() == null) {
                                    errors.add("AUTO-DETAILS: no genuine episode title found for " + uriString + " (showId " + autoEpTag.getShowId() + ")");
                                }
                            } else {
                                errors.add("AUTO-DETAILS: expected EpisodeTags for " + uriString + " but got " + autoResult.tag.getClass().getSimpleName());
                            }
                        } else {
                            long autoId = autoResult.tag.getOnlineId();
                            System.out.println(String.format(Locale.ROOT, "  -> AUTO-DETAILS: OnlineId=%d Title='%s'", autoId, autoResult.tag.getTitle()));
                            if (autoId != expectedAutoDetailId) {
                                errors.add("AUTO-DETAILS ID MISMATCH for " + uriString + ". Expected " + expectedAutoDetailId + " but got " + autoId);
                            }
                        }
                    }
                } catch (Throwable t) {
                    String errorMsg = "Exception processing " + uriString + ": " + t.getMessage();
                    System.err.println("  -> " + errorMsg);
                    t.printStackTrace();
                    errors.add(errorMsg);
                }
            }
        }
        
        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            sb.append("Encountered ").append(errors.size()).append(" failures:\n");
            for (String error : errors) {
                sb.append(" - ").append(error).append("\n");
            }
            System.err.println(sb.toString());
            fail(sb.toString());
        }
    }
}

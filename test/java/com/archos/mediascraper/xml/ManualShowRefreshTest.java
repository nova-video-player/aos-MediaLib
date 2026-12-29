package com.archos.mediascraper.xml;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.DatabaseUtils;
import android.os.Bundle;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.ScraperTables;
import com.archos.mediaprovider.video.VideoProvider;
import com.archos.mediascraper.EpisodeTags;
import com.archos.mediascraper.ScrapeDetailResult;
import com.archos.mediascraper.Scraper;
import com.archos.mediascraper.SearchResult;
import com.archos.mediascraper.ShowTags;
import com.archos.mediascraper.ShowUtils;
import com.archos.mediascraper.TagsFactory;
import com.archos.mediascraper.themoviedb3.MyTmdb;
import com.archos.mediascraper.themoviedb3.ShowIdImagesParser;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class ManualShowRefreshTest {
    private int revision;
    private int showRequests;
    private int seasonRequests;
    private int episodeRequests;

    private Application app;
    private ShowScraper4 scraper;
    private SearchResult result;
    private ShowTags initial;
    private long showId;
    private boolean failSecondSeason;

    @Before
    public void setUp() throws Exception {
        app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        Robolectric.setupContentProvider(VideoProvider.class, ScraperStore.AUTHORITY);
        VideoDb.get(app).delete(ScraperTables.SHOW_TABLE_NAME,
                ScraperStore.Show.ONLINE_ID + "=?", new String[] { "1838" });
        initial = new ShowTags();
        initial.setTitle("Example");
        initial.setOnlineId(1838);
        initial.setPlot("Stored plot");
        initial.setTitleLanguage("fr");
        initial.setGenreIds("18");
        initial.addDefaultPosterTMDB(app, "/selected.jpg");
        initial.getDefaultPoster().getLargeFileF().createNewFile();
        showId = initial.save(app, 0);
        assertTrue(showId > 0);

        scraper = new ShowScraper4(app) {
            @Override MyTmdb newRefreshClient() {
                return fixtureClient();
            }
        };
        result = new SearchResult(SearchResult.tvshow, "Example", 1838);
        result.setOriginalTitle("Example");
        result.setLanguage("en");
        Bundle episode = new Bundle();
        episode.putString(ShowUtils.SEASON, "1");
        episode.putString(ShowUtils.EPNUM, "1");
        result.setExtra(episode);
        EpisodeTags still = new EpisodeTags();
        still.setEpisodePicture("/still.jpg", app, false);
        still.getEpisodePicture().getLargeFileF().createNewFile();
        ShowIdImagesParser.genBackdrop("Example", "/bd1.jpg", "en", app).getLargeFileF().createNewFile();
    }

    @Test
    public void confirmedRefreshPersistsNewSeriesDetailsAndKeepsSelectedArtwork() throws Exception {
        Bundle options = new Bundle();
        options.putBoolean(Scraper.ITEM_REQUEST_ALL_EPISODES, true);
        options.putBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, true);
        assertTrue(scraper.getDetailsInternal(result, options).isOkay()); // preview

        options.putBoolean(Scraper.ITEM_REQUEST_ALL_SEASONS, true);
        for (revision = 1; revision <= 2; revision++) {
            ShowIdImagesParser.genBackdrop("Example", "/bd" + revision + ".jpg", "en", app)
                    .getLargeFileF().createNewFile();
            ScrapeDetailResult detail = scraper.getDetailsInternal(result, options);
            assertTrue(detail.isOkay());
            EpisodeTags refreshed = (EpisodeTags) detail.tag;
            assertEquals("Episode " + revision, refreshed.getPlot());
            assertEquals(showId, refreshed.getShowTags().save(app, 0));

            ShowTags saved = TagsFactory.buildShowTagsOnlineId(app, 1838);
            assertEquals("Series " + revision, saved.getPlot());
            assertOriginalMetadata(saved);
            assertEquals("fr", saved.getTitleLanguage());
            assertEquals("18", saved.getGenreIds());
            assertEquals(initial.getDefaultPoster().getLargeUrl(), saved.getDefaultPoster().getLargeUrl());
            assertEquals(1 + revision, saved.getAllPostersInDb(app).size());
            assertTrue(saved.getPosters().stream().anyMatch(image ->
                    image.getSeason() == 1 && image.getLargeUrl().endsWith("/season.jpg")));
            assertEquals(revision, saved.getBackdrops().size());
            assertTrue(saved.getDefaultBackdrop().getLargeUrl().endsWith("/bd1.jpg"));
            assertTrue(saved.getBackdrops().stream().anyMatch(image ->
                    image.getLargeUrl().endsWith("/bd" + revision + ".jpg")));
        }
        assertEquals(3, showRequests);
        assertEquals(3, seasonRequests);
    }

    @Test
    public void episodeSavePreservesOriginalMetadataOnKnownShow() {
        VideoDb.get(app).beginTransaction();
        try {
            initial.setOriginalLanguage("en");
            initial.setOriginalTitle("Original series title");
            initial.setSpokenLanguages(java.util.Arrays.asList("en", "fr"));
            initial.save(app, 0);

            ShowTags rebuilt = TagsFactory.buildShowTagsOnlineId(app, 1838);
            assertOriginalMetadata(rebuilt);
            VideoDb.get(app).execSQL("INSERT INTO files(_id,remote_id,_data,title,media_type,volume_hidden) "
                    + "VALUES(2,2,'smb://test/Example.S01E02.mkv','Second episode',3,0)");
            EpisodeTags episode = new EpisodeTags();
            episode.setTitle("Second episode");
            episode.setSeason(1);
            episode.setEpisode(2);
            episode.setShowTags(rebuilt);
            assertTrue(episode.save(app, 2) > 0);
            assertOriginalMetadata(TagsFactory.buildShowTags(app, showId));

            ShowTags partial = new ShowTags();
            partial.setOnlineId(1838);
            partial.setTitle("Example");
            partial.setPlot("Updated plot");
            assertEquals(showId, partial.save(app, 0));
            ShowTags updated = TagsFactory.buildShowTags(app, showId);
            assertEquals("Updated plot", updated.getPlot());
            assertOriginalMetadata(updated);
            assertEquals("en", DatabaseUtils.stringForQuery(VideoDb.get(app),
                    "SELECT scraper_original_language FROM video WHERE _data=?",
                    new String[] { "smb://test/Example.S01E02.mkv" }));
        } finally {
            VideoDb.get(app).endTransaction();
        }
    }

    private static void assertOriginalMetadata(ShowTags show) {
        assertEquals("en", show.getOriginalLanguage());
        assertEquals("Original series title", show.getOriginalTitle());
        assertEquals("en,fr", show.getSpokenLanguages());
    }

    @Test
    public void settingsReusesResponsesWithinOnePassAndStartsFreshOnTheNext() {
        Bundle settings = new Bundle();
        settings.putInt(Scraper.ITEM_REQUEST_BASIC_VIDEO, 1);
        settings.putInt(Scraper.ITEM_REQUEST_ALL_EPISODES, 1);
        settings.putInt(Scraper.ITEM_REQUEST_SEASON, 1);
        settings.putBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, true);
        for (revision = 1; revision <= 2; revision++) {
            scraper.beginMetadataRefreshPass();
            for (int episode = 1; episode <= 2; episode++) {
                result.getExtra().putString(ShowUtils.EPNUM, String.valueOf(episode));
                settings.putInt(Scraper.ITEM_REQUEST_EPISODE, episode);
                ScrapeDetailResult detail = scraper.getDetailsInternal(result, settings);
                assertTrue(detail.isOkay());
                EpisodeTags tags = (EpisodeTags) detail.tag;
                assertEquals(episode, tags.getEpisode());
                assertEquals("Episode " + revision, tags.getPlot());
                assertEquals("Stored plot", tags.getShowTags().getPlot());
                assertTrue(tags.getShowTags().getBackdrops().isEmpty());
            }
            assertEquals(revision, showRequests);
            assertEquals(revision, seasonRequests);
        }
    }

    @Test
    public void absoluteSeasonKeepsExistingNumbersAndRemapsOnlyMissingOnes() {
        Bundle options = new Bundle();
        options.putInt(Scraper.ITEM_REQUEST_BASIC_VIDEO, 1);
        options.putInt(Scraper.ITEM_REQUEST_ALL_EPISODES, 2);
        options.putInt(Scraper.ITEM_REQUEST_SEASON, 2);
        result.getExtra().putString(ShowUtils.SEASON, "2");
        scraper.beginMetadataRefreshPass();
        for (int requested : new int[]{30, 4}) {
            result.getExtra().putString(ShowUtils.EPNUM, String.valueOf(requested));
            options.putInt(Scraper.ITEM_REQUEST_EPISODE, requested);
            for (boolean refresh : new boolean[]{true, false}) {
                options.putBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, refresh);
                ScrapeDetailResult detail = scraper.getDetailsInternal(result, options);
                assertTrue(detail.isOkay());
                EpisodeTags tags = (EpisodeTags) detail.tag;
                assertEquals(2, tags.getSeason());
                assertEquals(30, tags.getEpisode());
                assertEquals(30, tags.getOnlineId());
            }
        }
        assertEquals(1, seasonRequests);
    }

    @Test
    public void individualEpisodeRefreshFetchesOnlyItsRequestedDetails() {
        Bundle options = new Bundle();
        options.putBoolean(Scraper.ITEM_REQUEST_BASIC_VIDEO, true);
        options.putBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, true);
        options.putInt(Scraper.ITEM_REQUEST_SEASON, 1);
        options.putInt(Scraper.ITEM_REQUEST_EPISODE, 1);
        ScrapeDetailResult detail = scraper.getDetailsInternal(result, options);
        assertTrue(detail.isOkay());
        EpisodeTags tags = (EpisodeTags) detail.tag;
        assertEquals("Episode 0", tags.getPlot());
        assertEquals("Stored plot", tags.getShowTags().getPlot());
        assertTrue(tags.getShowTags().getBackdrops().isEmpty());
        assertEquals(1, showRequests);
        assertEquals(1, episodeRequests);
        assertEquals(0, seasonRequests);
    }

    @Test
    public void failedWholeShowRefreshKeepsNormalSeasonCacheIntact() {
        Bundle options = new Bundle();
        options.putBoolean(Scraper.ITEM_REQUEST_ALL_EPISODES, true);
        options.putBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, true);
        assertTrue(scraper.getDetailsInternal(result, options).isOkay());

        revision = 1;
        failSecondSeason = true;
        options.putBoolean(Scraper.ITEM_REQUEST_ALL_SEASONS, true);
        assertFalse(scraper.getDetailsInternal(result, options).isOkay());

        Bundle automatic = new Bundle();
        automatic.putInt(Scraper.ITEM_REQUEST_ALL_EPISODES, 1);
        ScrapeDetailResult cached = scraper.getDetailsInternal(result, automatic);
        assertTrue(cached.isOkay());
        EpisodeTags tags = (EpisodeTags) cached.tag;
        assertEquals("Episode 0", tags.getPlot());
        assertEquals("Stored plot", tags.getShowTags().getPlot());
        assertEquals(2, showRequests);
        assertEquals(3, seasonRequests);
    }

    private MyTmdb fixtureClient() {
        return new MyTmdb("test", null) {
            @Override protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                builder.addInterceptor(chain -> {
                    String path = chain.request().url().encodedPath();
                    String json;
                    int status = 200;
                    if (path.endsWith("/tv/1838")) {
                        showRequests++;
                        json = "{\"id\":1838,\"name\":\"Example\",\"original_name\":\"Original series title\",\"original_language\":\"en\","
                                + "\"spoken_languages\":[{\"iso_639_1\":\"en\"},{\"iso_639_1\":\"fr\"}],"
                                + "\"overview\":\"Series " + revision + "\",\"vote_average\":5,"
                                + "\"genres\":[],\"networks\":[],\"external_ids\":{},\"number_of_seasons\":1,"
                                + "\"seasons\":[{\"season_number\":1,\"poster_path\":\"/season.jpg\"}"
                                + (failSecondSeason ? ",{\"season_number\":2}" : "") + "],"
                                + "\"images\":{\"posters\":[{\"file_path\":\"/po" + revision + ".jpg\"}],"
                                + "\"backdrops\":[{\"file_path\":\"/bd" + revision + ".jpg\"}]}}";
                    } else if (path.endsWith("/tv/1838/season/1")) {
                        seasonRequests++;
                        json = "{\"season_number\":1,\"episodes\":[" + episodeJson(1) + "," + episodeJson(2) + "]}";
                    } else if (path.endsWith("/tv/1838/season/1/episode/1")) {
                        episodeRequests++;
                        json = episodeJson(1);
                    } else if (failSecondSeason && path.endsWith("/tv/1838/season/2")) {
                        seasonRequests++;
                        status = 503;
                        json = "{}";
                    } else if (path.endsWith("/tv/1838/season/2")) {
                        seasonRequests++;
                        json = "{\"season_number\":2,\"episodes\":[" + episodeJson(2, 27) + ","
                                + episodeJson(2, 30) + "," + episodeJson(2, 56) + "]}";
                    } else {
                        throw new AssertionError("Unexpected TMDB request " + path);
                    }
                    return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(status).message("fixture")
                            .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
                });
            }
        };
    }

    private String episodeJson(int episode) {
        return episodeJson(1, episode);
    }

    private String episodeJson(int season, int episode) {
        return "{\"id\":" + episode + ",\"name\":\"Episode\",\"season_number\":" + season + ","
                + "\"episode_number\":" + episode + ",\"vote_average\":5,"
                + "\"overview\":\"Episode " + revision + "\",\"still_path\":\"/still.jpg\"}";
    }
}

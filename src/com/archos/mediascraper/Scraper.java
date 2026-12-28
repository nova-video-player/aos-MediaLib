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

package com.archos.mediascraper;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import androidx.preference.PreferenceManager;

import com.archos.mediacenter.utils.ISO639codes;
import com.archos.mediascraper.preprocess.SearchInfo;
import com.archos.mediascraper.preprocess.SearchPreprocessor;
import com.archos.mediascraper.xml.BaseScraper2;
import com.archos.mediascraper.xml.MovieScraper3;
import com.archos.mediascraper.xml.ShowScraper4;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

public class Scraper {
    private static final Logger log = LoggerFactory.getLogger(Scraper.class);

    public final static String TVDB = "tvdb";
    public final static String TMDB = "tmdb";
    public final static String SHOW_SCRAPER = TMDB;
    public final static String MOVIE_SCRAPER = TMDB;

    public static final int ALL_MATCHES = -1;
    public static final String ITEM_TAGS = "tags";
    public static final String ITEM_SEARCHMOVIE = "searchmovie";

    public static final String ITEM_REQUEST_ALL_EPISODES = "WantAllEps";
    public static final String ITEM_RESULT_ALL_EPISODES = "allEpisodes";

    /**
     * For an explicit user-initiated re-scrape, refresh source metadata instead of reusing
     * local or HTTP-cached scraper results.
     */
    public static final String ITEM_REQUEST_REFRESH_SHOW_METADATA = "RefreshShowMetadata";

    /**
     * Explicit "update whole show" request (manual full-show rescrape UI only): together with
     * {@link #ITEM_REQUEST_ALL_EPISODES}, makes the TV scraper fetch every season the show has
     * instead of only the single season inferred from the search query. Must not be set for
     * per-episode/per-season auto-scrape requests, since it costs one TMDb request per season.
     */
    public static final String ITEM_REQUEST_ALL_SEASONS = "WantAllSeasons";

    public static final String ITEM_REQUEST_BASIC_SHOW = "basicShow";
    public static final String ITEM_REQUEST_BASIC_VIDEO = "basicVideo";

    public static final String ITEM_REQUEST_SEASON = "WantSeason";
    public static final String ITEM_REQUEST_EPISODE = "WantEpisode";

    private final Context mContext;
    public Scraper(Context context) {
        if (log.isDebugEnabled()) log.debug("CTOR");
        mContext = context;
        mShowScraper = new ShowScraper4(mContext);
        mMovieScraper = new MovieScraper3(mContext);
    }

    private final ShowScraper4 mShowScraper;
    private final MovieScraper3 mMovieScraper;

    private ScrapeSearchResult getMatches(SearchInfo info, int maxItems) {
        info = SearchPreprocessor.instance().reParseInfo(info);
        if (info.skipScraping) {
            if (log.isDebugEnabled()) log.debug("getMatches: skipScraping set for {}, not querying", info.getFile());
            return new ScrapeSearchResult(null, !info.isTvShow(), ScrapeStatus.NOT_FOUND, null);
        }
        if (info.isTvShow())
            return mShowScraper.getMatches2(info, maxItems);
        return mMovieScraper.getMatches2(info, maxItems);
    }

    /**
     * Returns all the matches found for the provided file
     * @param info get it from {@link SearchPreprocessor#parseFileBased(MetaFile)}
     */
    public ScrapeSearchResult getAllMatches(SearchInfo info) {
        return getMatches(info, ALL_MATCHES);
    }

    /**
     * Returns the maxItems most relevant matches for the provided file
     * @param info get it from {@link SearchPreprocessor#parseFileBased(MetaFile)}
     */
    public ScrapeSearchResult getBestMatches(SearchInfo info, int maxItems) {
        return getMatches(info, maxItems);
    }

    public static ScrapeDetailResult getDetails(SearchResult result, Bundle options) {
        return BaseScraper2.getDetails(result, options);
    }

    /**
     * Bind together the two functions getMatches and getDetails.
     * Used when we need to be in autopilot, such as when we want to scan an
     * entire directory.
     * @param info get it from {@link SearchPreprocessor#parseFileBased(MetaFile)}
     */
    public ScrapeDetailResult getAutoDetails(SearchInfo info) {
        if (info == null) {
            log.error("getAutoDetails - no SearchInfo");
            return new ScrapeDetailResult(null, true, null, ScrapeStatus.ERROR, null);
        }

        //Save the flags, and update them again in the new SearchInfo Object.
        boolean aggressiveScan = info.aggressiveScan;
        boolean scrapeFromDB = info.scrapeFromDB;

        //Re-parse the information, clean it up.
        info = SearchPreprocessor.instance().reParseInfo(info);

        //Restore the flags.
        info.aggressiveScan = aggressiveScan;
        info.scrapeFromDB = scrapeFromDB;

        if (info.skipScraping) {
            if (log.isDebugEnabled()) log.debug("getAutoDetails: skipScraping set for {}, not querying", info.getFile());
            return new ScrapeDetailResult(null, !info.isTvShow(), null, ScrapeStatus.NOT_FOUND, null);
        }

        if (info.isTvShow())
            return mShowScraper.searchWithTitleCollisionFallback(info);
        return mMovieScraper.search(info);
    }

    public static String getLanguage(Context context) {
        String defaultLanguage = Locale.getDefault().getLanguage();
        String result;
        // TO CHECK: perhaps below code does not do much since Locale.getDefault().getLanguage() returns 2 letter codes even if a variant of the language is used
        if (log.isDebugEnabled()) log.debug("getLanguage: defaultScraperLanguage={}", defaultLanguage);
        // if defaultLanguage is of the form xx-yy take result as xx
        if (defaultLanguage.length() > 2 && defaultLanguage.charAt(2) == '-') {
            result = defaultLanguage.substring(0, 2);
        } else {
            result = defaultLanguage;
        }
        // zh = Mandarin -> Chinese Simplified (zh-cn) or Chinese
        // cn = Cantonese -> Chinese Traditional (zh-tw)
        if (defaultLanguage.toLowerCase().startsWith("zh-tw")) {
            log.warn("getLanguage: curing defaultScraperLanguage={} zh-tw -> to cn", defaultLanguage);
            result = "cn";  // Traditional Chinese
        }
        // treat brazilian portuguese as an exception, tmdb understands pt-br
        if (defaultLanguage.toLowerCase().startsWith("pt-br")) {
            log.warn("getLanguage: curing defaultScraperLanguage={}, keeping pt-br", defaultLanguage);
            result = "pt-br";  // Brazilian Portuguese
        }
        String language = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext())
                .getString("favScraperLang", result);
        return ISO639codes.normalizeLegacyLanguageCode(language);
    }

}

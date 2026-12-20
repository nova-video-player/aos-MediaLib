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


package com.archos.mediascraper.xml;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import com.archos.medialib.R;
import com.archos.mediascraper.MovieTags;
import com.archos.mediascraper.ScrapeDetailResult;
import com.archos.mediascraper.ScrapeSearchResult;
import com.archos.mediascraper.ScrapeStatus;
import com.archos.mediascraper.Scraper;
import com.archos.mediascraper.ScraperCache;
import com.archos.mediascraper.SearchResult;
import com.archos.mediascraper.TagsFactory;
import com.archos.mediascraper.preprocess.MovieSearchInfo;
import com.archos.mediascraper.preprocess.SearchInfo;
import com.archos.mediascraper.preprocess.SearchPreprocessor;
import com.archos.mediascraper.themoviedb3.CollectionInfo;
import com.archos.mediascraper.themoviedb3.CollectionResult;
import com.archos.mediascraper.themoviedb3.ImageConfiguration;
import com.archos.mediascraper.themoviedb3.MovieCollection;
import com.archos.mediascraper.themoviedb3.MovieCollectionImages;
import com.archos.mediascraper.themoviedb3.MovieId2;
import com.archos.mediascraper.themoviedb3.MovieIdDescription2;
import com.archos.mediascraper.themoviedb3.MovieIdResult;
import com.archos.mediascraper.themoviedb3.MyTmdb;
import com.archos.mediascraper.themoviedb3.SearchMovie2;
import com.archos.mediascraper.themoviedb3.SearchMovieResult;

import com.uwetrottmann.tmdb2.services.CollectionsService;
import com.uwetrottmann.tmdb2.services.MoviesService;
import com.uwetrottmann.tmdb2.services.SearchService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

import okhttp3.Cache;

import static com.archos.mediascraper.themoviedb3.MovieCollectionImages.downloadCollectionImage;

public class MovieScraper3 extends BaseScraper2 {
    private static final String PREFERENCE_NAME = "themoviedb.org";

    // Distance penalty applied to a candidate whose actual TMDb release year clearly mismatches
    // the year parsed from the filename (see getMatches2() unified scoring section): large enough
    // to outweigh a coincidental exact-title (distance 0) match against a genuinely close,
    // year-correct one (a handful of edited characters), without being so extreme that it can
    // never be recovered from when no better candidate exists.
    private static final int YEAR_MISMATCH_PENALTY = 10;

    private static final Logger log = LoggerFactory.getLogger(MovieScraper3.class);

    // Add caching for OkHttpClient so that queries for episodes from a same tvshow will get a boost in resolution
    static Cache cache;

    private static volatile MyTmdb tmdb = null;
    private static volatile SearchService searchService = null;
    private static volatile MoviesService moviesService = null;
    private static volatile CollectionsService collectionService = null;

    static String apiKey = null;

    public MovieScraper3(Context context) {
        super(context);
        initialize(context);
    }

    private static synchronized void initialize(Context context) {
        cache = ScraperCache.getCache(context);
        apiKey = context.getString(R.string.tmdb_api_key);
    }

    public static synchronized void reauth() {
        tmdb = new MyTmdb(apiKey, cache);
        searchService = tmdb.searchService();
        moviesService = tmdb.moviesService();
        collectionService = tmdb.collectionService();
    }

    public static synchronized MyTmdb getTmdb() {
        if (tmdb == null) reauth();
        return tmdb;
    }

    public static synchronized SearchService getSearchService() {
        if (searchService == null) reauth();
        return searchService;
    }

    public static synchronized MoviesService getMoviesService() {
        if (moviesService == null) reauth();
        return moviesService;
    }

    public static synchronized CollectionsService getCollectionService() {
        if (collectionService == null) reauth();
        return collectionService;
    }

    /** Saga details can be opened before the first movie scrape in this process. */
    public static synchronized CollectionsService getCollectionService(Context context) {
        if (apiKey == null) {
            initialize(context);
            reauth();
        }
        return getCollectionService();
    }

    @Override
    public ScrapeSearchResult getMatches2(SearchInfo info, int maxItems) {
        // check input
        if (info == null || !(info instanceof MovieSearchInfo)) {
            log.error("bad search info: {}", info == null ? "null" : "tvshow in movie scraper");
            return new ScrapeSearchResult(null, true, ScrapeStatus.ERROR, null);
        }
        MovieSearchInfo searchInfo = (MovieSearchInfo) info;
        if (log.isDebugEnabled()) log.debug("getMatches2: movie search:{}", searchInfo.getName());

        // get configured language
        String language = Scraper.getLanguage(mContext);
        if (language == null || language.contains("null")) language = Locale.getDefault().getLanguage();

        // make sure we have a valid title.
        if (log.isDebugEnabled()) log.debug("movie search:{} year:{} language:{}", searchInfo.getName(), searchInfo.getYear(), language);

        // We use unified scoring if the year is not "confident" (i.e. not in parentheses)
        // or if we just want to be more robust for titles containing years.
        boolean useUnifiedScoring = !searchInfo.isYearConfident() && searchInfo.getYear() != null;

        List<SearchResult> allResults = new ArrayList<>();
        ScrapeStatus status = ScrapeStatus.NOT_FOUND;
        Throwable reason = null;

        // Candidate building logic:
        class SearchCandidate {
            String query;
            String year;
            SearchCandidate(String q, String y) { this.query = q; this.year = y; }
        }
        List<SearchCandidate> candidates = new ArrayList<>();

        if (useUnifiedScoring) {
            if (searchInfo.isYearAtStart()) {
                // Scenario A: Year at Start -> try full title first, then remainder with year filter
                candidates.add(new SearchCandidate(searchInfo.getOriginalName(), null));
                candidates.add(new SearchCandidate(searchInfo.getName(), searchInfo.getYear()));
            } else {
                // Scenario B: Year at End/Middle -> try remainder with year filter first, then full title
                candidates.add(new SearchCandidate(searchInfo.getName(), searchInfo.getYear()));
                candidates.add(new SearchCandidate(searchInfo.getOriginalName(), null));
            }
        } else {
            // Standard cases: cleaned name with year (if any) first, then recover from wrong years
            // by retrying the cleaned title without the year before falling back to the suggestion.
            candidates.add(new SearchCandidate(searchInfo.getName(), searchInfo.getYear()));
            if (searchInfo.getYear() != null) {
                candidates.add(new SearchCandidate(searchInfo.getName(), null));
            }
            candidates.add(new SearchCandidate(searchInfo.getSearchSuggestion(), null));

            String unaccented = removeDiacritics(searchInfo.getName());
            if (!unaccented.equals(searchInfo.getName())) {
                candidates.add(new SearchCandidate(unaccented, searchInfo.getYear()));
            }

            // Fallback for transliterated titles (e.g. German umlauts: 'ae' -> 'ä')
            boolean isGerman = (language != null && language.startsWith("de")) ||
                               "de".equals(java.util.Locale.getDefault().getLanguage());
            if (isGerman) {
                String transliterated = com.archos.mediascraper.preprocess.ParseUtils.transliterate(searchInfo.getName());
                if (!transliterated.equals(searchInfo.getName())) {
                    candidates.add(new SearchCandidate(transliterated, searchInfo.getYear()));
                }
            }
        }

        for (SearchCandidate candidate : candidates) {
            String searchQuery = candidate.query;
            String yearToUse = candidate.year;

            if (searchQuery == null || searchQuery.isBlank() || searchQuery.contains("null")) continue;
            if (log.isDebugEnabled()) log.debug("getMatches2: trying candidate '{}' with year {}", searchQuery, yearToUse);

            SearchMovieResult searchResult = null;
            if (searchInfo.scrapeFromDB) {
                //Check the Database for this Movie, we may have scraped it already on a different URI.
                searchResult = MovieTags.getMovieResultIfAlreadyKnown(mContext, searchQuery, yearToUse, searchInfo.getOriginalUri());
                if (searchResult != null && searchResult.result != null && !searchResult.result.isEmpty()) {
                    for (SearchResult result : searchResult.result) {
                        result.setScraper(this);
                        result.setFile(searchInfo.getFile());
                    }
                    if (!useUnifiedScoring)
                        return new ScrapeSearchResult(searchResult.result, true, searchResult.status, searchResult.reason);
                    allResults.addAll(searchResult.result);
                    status = ScrapeStatus.OKAY;
                }
            }

            //SEARCH TMDB FOR THE MOVIE!
            //If the Query is 5 words or more, and for as long as it is, remove a word
            //BUT! Only remove and try 3 times (Aussie Logic, backwards as fuck but works!)
            if (searchResult == null || searchResult.result == null || searchResult.result.isEmpty()) {
                for (int i = 0; i < (searchInfo.aggressiveScan ? 4 : 1); i++ ){
                    if (log.isDebugEnabled()) log.debug("getMatches2: searching TMDB for '{}' with year {}", searchQuery, yearToUse);
                    searchResult = SearchMovie2.search(searchQuery, language, yearToUse, maxItems, getSearchService(), adultScrape);

                    //Check result and try again if we need to.
                    if (searchResult.status == ScrapeStatus.OKAY && (searchResult.result != null && !searchResult.result.isEmpty())) {
                        for (SearchResult result : searchResult.result) {
                            result.setScraper(this);
                            result.setFile(searchInfo.getFile());
                        }
                        allResults.addAll(searchResult.result);
                        status = ScrapeStatus.OKAY;
                        break;
                    } else if (searchInfo.aggressiveScan && (searchResult.status == ScrapeStatus.OKAY || searchResult.status == ScrapeStatus.NOT_FOUND)) {
                        //Only if its over 3 words. (Stop false positives on small titles like "The")
                        if (searchQuery.split("[\\s\\-_.]+").length > 4) {
                            //Grab the one word off.
                            String reversed = new StringBuilder(searchQuery).reverse().toString();
                            Pattern sepPattern = Pattern.compile("[\\s\\-_.]");
                            Matcher matcher = sepPattern.matcher(reversed);
                            if (matcher.find()) {
                                searchQuery = searchQuery.substring(0, searchQuery.length() - matcher.start() - 1).trim();
                            }
                        } else break; //NOT OVER 3 WORDS. DONT SEARCH AGAIN
                    } else {
                        if (searchResult.status != ScrapeStatus.NOT_FOUND) {
                            status = searchResult.status;
                            reason = searchResult.reason;
                        }
                        break;
                    }
                }
            }

            // If we found results and we're NOT doing unified scoring, we can stop early
            if (!allResults.isEmpty() && !useUnifiedScoring) {
                if (hasExactTitleMatch(allResults, searchInfo.getName())) {
                    if (log.isDebugEnabled()) log.debug("getMatches2: found results for '{}', stopping early", searchQuery);
                    break;
                }
            }

            // Unified scoring normally always runs both candidate passes (see class doc /
            // MediaLib/doc/SCRAPE.md Section 4), which doubles the TMDb request count for the
            // common case (see issue #1923: scene filenames rarely parenthesize the year, so
            // most movies go through this branch). Short-circuit here too, but only when the
            // pass just run already resolved unambiguously to a single exact-title match against
            // the string that was actually searched for (searchQuery, not the cleaned name: e.g.
            // for a year-at-start title like "2001 A Space Odyssey", pass 1 searches the
            // unstripped original name, so the exact-match check must compare against that, not
            // against the year-stripped "A Space Odyssey"). This still lets genuinely ambiguous
            // candidates (no exact match, or a title collision like "Dune" 1984 vs. 2021 both
            // matching exactly) fall through to the second pass so the pooled unified scoring in
            // Section 4.2 can disambiguate them.
            if (!allResults.isEmpty() && useUnifiedScoring) {
                if (countExactTitleMatches(allResults, searchQuery) == 1) {
                    if (log.isDebugEnabled()) log.debug("getMatches2: single exact title match for '{}', stopping early before second unified-scoring pass", searchQuery);
                    break;
                }
            }
        }

        // Fallback: if no results found with year constraint, retry primary candidate without year
        if (allResults.isEmpty()) {
            SearchCandidate primary = candidates.get(0);
            if (primary.year != null && primary.query != null && !primary.query.isBlank() && !primary.query.contains("null")) {
                if (log.isDebugEnabled()) log.debug("getMatches2: fallback trying '{}' without year", primary.query);
                SearchMovieResult searchResult = SearchMovie2.search(primary.query, language, null, maxItems, getSearchService(), adultScrape);
                if (searchResult.status == ScrapeStatus.OKAY && searchResult.result != null && !searchResult.result.isEmpty()) {
                    for (SearchResult result : searchResult.result) {
                        result.setScraper(this);
                        result.setFile(searchInfo.getFile());
                    }
                    allResults.addAll(searchResult.result);
                    status = ScrapeStatus.OKAY;
                }
            }
        }

        // Fallback: if still no results, try "Head" of the title (before first punctuation)
        if (allResults.isEmpty() && status != ScrapeStatus.AUTH_ERROR) {
            String filename = com.archos.filecorelibrary.FileUtils.getName(searchInfo.getFile());
            // Strip extension if any
            if (filename.contains(".")) {
                filename = filename.substring(0, filename.lastIndexOf('.'));
            }
            String headName = getTitleHead(filename);
            if (headName != null && !headName.equals(filename)) {
                // Clean the head name (dots -> spaces, strip common junk)
                String cleanedHead = com.archos.mediascraper.ShowUtils.cleanUpName(headName);
                // Important: also strip the year from the head if it's there (e.g. "Star Wars 1977")
                cleanedHead = com.archos.mediascraper.preprocess.ParseUtils.cleanExtractedTitle(cleanedHead);

                // A last-resort search for a year or collection number can return an unrelated film.
                if (cleanedHead.matches("[0-9 ]+")) {
                    return new ScrapeSearchResult(allResults, true, status, reason);
                }

                if (log.isDebugEnabled()) log.debug("getMatches2: trying title head '{}' (cleaned: '{}')", headName, cleanedHead);

                // Try Head with year first
                SearchMovieResult searchResult = SearchMovie2.search(cleanedHead, language, searchInfo.getYear(), maxItems, getSearchService(), adultScrape);
                if (searchResult.status == ScrapeStatus.OKAY && searchResult.result != null && !searchResult.result.isEmpty()) {
                    for (SearchResult result : searchResult.result) {
                        result.setScraper(this);
                        result.setFile(searchInfo.getFile());
                    }
                    allResults.addAll(searchResult.result);
                    status = ScrapeStatus.OKAY;
                }

                // Try Head without year as a last resort for very long titles
                if (allResults.isEmpty()) {
                    if (log.isDebugEnabled()) log.debug("getMatches2: no results for head with year, trying title head '{}' without year", cleanedHead);
                    searchResult = SearchMovie2.search(cleanedHead, language, null, maxItems, getSearchService(), adultScrape);
                    if (searchResult.status == ScrapeStatus.OKAY && searchResult.result != null && !searchResult.result.isEmpty()) {
                        for (SearchResult result : searchResult.result) {
                            result.setScraper(this);
                            result.setFile(searchInfo.getFile());
                        }
                        allResults.addAll(searchResult.result);
                        status = ScrapeStatus.OKAY;
                    }
                }
            }
        }

        if (allResults.isEmpty()) {
            return new ScrapeSearchResult(allResults, true, status, reason);
        }

        // UNIFIED SCORING:
        // If we have multiple results (likely from both stripped and unstripped queries),
        // we re-calculate the distance against the most complete reference title we have.
        String cleanedName = searchInfo.getName();
        String referenceName = searchInfo.getName(); // Use cleaned name as reference for distance
        if (log.isDebugEnabled()) log.debug("getMatches2: unified scoring against reference '{}'", referenceName);

        org.apache.commons.text.similarity.LevenshteinDistance levenshteinDistance = org.apache.commons.text.similarity.LevenshteinDistance.getDefaultInstance();
        String referenceNameLC = referenceName.toLowerCase();
        String cleanedNameLC = cleanedName.toLowerCase();

        // Expected release year parsed from the filename, if any: used below to penalize
        // candidates whose actual TMDb release year clearly does not match, so that a title that
        // happens to be an unrelated movie's exact (but wrong) name cannot outrank the real,
        // year-correct match just because a later, year-less candidate query pulled it in (see
        // issue #1923, e.g. "Wonders of the Sea 3D (2017)" vs. an unrelated "Wonders of the Sea").
        // Only trusted when the year is "confident" (i.e. came from an explicit "(YYYY)" pattern):
        // a year guessed from a bare number elsewhere in the title (e.g. "2001 A Space Odyssey",
        // "Class of 1999") is often not the real release year at all, so penalizing against it
        // would punish the correct match instead of the wrong one.
        Integer expectedYear = null;
        if (searchInfo.isYearConfident()) {
            try {
                if (searchInfo.getYear() != null) expectedYear = Integer.valueOf(searchInfo.getYear());
            } catch (NumberFormatException nfe) {
                expectedYear = null;
            }
        }

        java.util.LinkedHashMap<Integer, SearchResult> uniqueResults = new java.util.LinkedHashMap<>();
        for (SearchResult sr : allResults) {
            if (uniqueResults.containsKey(sr.getId())) continue;

            String title = sr.getTitle();
            String originalTitle = sr.getOriginalTitle();
            String titleLC = title != null ? title.toLowerCase() : "";
            String originalTitleLC = originalTitle != null ? originalTitle.toLowerCase() : "";

            int distance;
            // BOOST: Exact match for cleaned name gets priority (distance 0)
            if (titleLC.equals(cleanedNameLC) || originalTitleLC.equals(cleanedNameLC)) {
                distance = 0;
            } else {
                int distTitle = title != null ? levenshteinDistance.apply(referenceNameLC, titleLC) : Integer.MAX_VALUE;
                int distOrig = originalTitle != null ? levenshteinDistance.apply(referenceNameLC, originalTitleLC) : Integer.MAX_VALUE;
                distance = Math.min(distTitle, distOrig);
            }

            // PENALTY: an exact (or near) title match is not a genuine match if its actual TMDb
            // release year is clearly different from the year parsed out of the filename. Without
            // this, a coincidental exact-title match for an unrelated, differently-dated movie can
            // beat the real, year-scoped match purely on Levenshtein distance. A 1-year tolerance
            // absorbs festival-vs-wide release date discrepancies.
            if (expectedYear != null && sr.getReleaseOrFirstAiredDate() != null) {
                Calendar releaseCal = Calendar.getInstance();
                releaseCal.setTime(sr.getReleaseOrFirstAiredDate());
                int releaseYear = releaseCal.get(Calendar.YEAR);
                if (Math.abs(releaseYear - expectedYear) > 1) {
                    if (log.isDebugEnabled()) log.debug("getMatches2: result {} ({}) release year {} does not match expected year {}, penalizing distance {} -> {}", sr.getTitle(), sr.getId(), releaseYear, expectedYear, distance, distance + YEAR_MISMATCH_PENALTY);
                    distance += YEAR_MISMATCH_PENALTY;
                }
            }

            sr.setLevenshteinDistance(distance);
            if (log.isDebugEnabled()) log.debug("getMatches2: result {} ({}) distance={}", sr.getTitle(), sr.getId(), sr.getLevenshteinDistance());

            uniqueResults.put(sr.getId(), sr);
        }

        // ROMAN NUMERAL BOOST (ambiguous distances only):
        // Filenames like "Star Wars III" often score a worse (higher) Levenshtein distance
        // against the official "Star Wars: Episode III - Revenge of the Sith" than against an
        // unrelated but shorter title that happens to also contain "III" (e.g. a parody or
        // "making of" entry). When the cleaned query ends with a standalone roman numeral,
        // re-score candidates that contain that same roman numeral as a standalone word using
        // just the title's head up to the numeral (dropping any subtitle after it), which is
        // normally a much closer match. "Ambiguous" here means no candidate is already an exact
        // match (distance 0): those are left untouched, avoiding regressions on titles that
        // legitimately end in a roman numeral (e.g. "Henry IV", regnal names).
        String trailingRoman = com.archos.mediascraper.preprocess.ParseUtils.getTrailingRomanNumeral(cleanedNameLC);
        if (trailingRoman != null) {
            boolean hasExactMatch = uniqueResults.values().stream().anyMatch(sr -> sr.getLevenshteinDistance() == 0);
            if (!hasExactMatch) {
                for (SearchResult sr : uniqueResults.values()) {
                    int headDistance = romanHeadDistance(cleanedNameLC, sr.getTitle(), trailingRoman, levenshteinDistance);
                    int headDistanceOrig = romanHeadDistance(cleanedNameLC, sr.getOriginalTitle(), trailingRoman, levenshteinDistance);
                    int bestHeadDistance = Math.min(headDistance, headDistanceOrig);
                    if (bestHeadDistance < sr.getLevenshteinDistance()) {
                        if (log.isDebugEnabled()) log.debug("getMatches2: roman numeral head match for {} ({}), boosting distance {} -> {}", sr.getTitle(), sr.getId(), sr.getLevenshteinDistance(), bestHeadDistance);
                        sr.setLevenshteinDistance(bestHeadDistance);
                    }
                }
            } else {
                if (log.isDebugEnabled()) log.debug("getMatches2: trailing roman numeral '{}' found but an exact match already exists, skipping boost", trailingRoman);
            }
        }

        List<SearchResult> sortedResults = new ArrayList<>(uniqueResults.values());
        Collections.sort(sortedResults, com.archos.mediascraper.themoviedb3.SearchParserResult.comparator);

        //Return the rest we got.
        return new ScrapeSearchResult(sortedResults, true, ScrapeStatus.OKAY, null);
    }

    /**
     * Looks for {@code romanNumeralLC} as a standalone word within {@code title}, and if found,
     * returns the Levenshtein distance between {@code queryLC} and the title's head up to and
     * including that numeral (i.e. the title with any trailing subtitle dropped). Returns
     * Integer.MAX_VALUE if the title is null or does not contain the numeral as a standalone word.
     */
    private static int romanHeadDistance(String queryLC, String title, String romanNumeralLC,
                                          org.apache.commons.text.similarity.LevenshteinDistance levenshteinDistance) {
        if (title == null) return Integer.MAX_VALUE;
        String titleLC = title.toLowerCase();
        Matcher matcher = Pattern.compile("(?<![a-z0-9])" + Pattern.quote(romanNumeralLC) + "(?![a-z0-9])").matcher(titleLC);
        if (!matcher.find()) return Integer.MAX_VALUE;
        String head = titleLC.substring(0, matcher.end());
        return levenshteinDistance.apply(queryLC, head);
    }

    private String getTitleHead(String name) {
        if (name == null) return null;
        // Split by colon, comma, or " - " (dash surrounded by spaces)
        int idx = name.indexOf(':');
        if (idx == -1) idx = name.indexOf(',');
        if (idx == -1) {
            idx = name.indexOf(" - ");
            if (idx != -1) idx += 1; // point to the dash itself
        }
        if (idx != -1) {
            String head = name.substring(0, idx).trim();
            // Don't return if it's too short (e.g. "I, Robot")
            if (head.length() > 2) return head;
        }
        return name;
    }

    private String removeDiacritics(String name) {
        if (name == null) return "";
        return Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
    }

    private boolean hasExactTitleMatch(List<SearchResult> results, String query) {
        if (results == null || query == null) return false;
        String normalizedQuery = normalizeTitleForExactMatch(query);
        for (SearchResult result : results) {
            if (normalizedQuery.equals(normalizeTitleForExactMatch(result.getTitle()))
                    || normalizedQuery.equals(normalizeTitleForExactMatch(result.getOriginalTitle()))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Counts distinct movies (by TMDb id) in {@code results} whose title or original title
     * exactly matches {@code query}. Used to tell a genuinely unambiguous exact match (exactly
     * one) apart from a title collision (two or more distinct movies sharing the exact title,
     * e.g. a remake such as "Dune" 1984 vs. 2021), which still needs the second unified-scoring
     * pass to disambiguate.
     */
    private int countExactTitleMatches(List<SearchResult> results, String query) {
        if (results == null || query == null) return 0;
        String normalizedQuery = normalizeTitleForExactMatch(query);
        java.util.Set<Integer> matchingIds = new java.util.HashSet<>();
        for (SearchResult result : results) {
            if (normalizedQuery.equals(normalizeTitleForExactMatch(result.getTitle()))
                    || normalizedQuery.equals(normalizeTitleForExactMatch(result.getOriginalTitle()))) {
                matchingIds.add(result.getId());
            }
        }
        return matchingIds.size();
    }

    private String normalizeTitleForExactMatch(String title) {
        if (title == null) return "";
        return title.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    @Override
    protected ScrapeDetailResult getDetailsInternal(SearchResult result, Bundle options) {
        // TODO: why it searches every first level result?
        String language = Scraper.getLanguage(mContext);
        if (log.isDebugEnabled()) log.debug("getDetailsInternal: language={}", language);

        long movieId = result.getId();
        Uri searchFile = result.getFile();
        boolean refreshSourceMetadata = options != null
                && options.getBoolean(Scraper.ITEM_REQUEST_REFRESH_SHOW_METADATA, false);
        // A user-selected manual scrape must not be satisfied from the shared two-hour HTTP
        // cache. Automatic scraping continues to use the shared cached TMDb client.
        MyTmdb requestTmdb = refreshSourceMetadata ? new MyTmdb(apiKey, null) : getTmdb();
        MoviesService requestMoviesService = refreshSourceMetadata
                ? requestTmdb.moviesService() : getMoviesService();

        //If we got this result from the database, grab the tags from there and return them instead of going to TMDB.
        if (result.fromDB && !refreshSourceMetadata) {
            MovieTags tag = TagsFactory.buildMovieTags(mContext, movieId);
            return new ScrapeDetailResult(tag, true, null, ScrapeStatus.OKAY, null);
        }

        // get base info
        MovieIdResult search = MovieId2.getBaseInfo(movieId, language, requestMoviesService, mContext);
        if (search.status != ScrapeStatus.OKAY) {
            return new ScrapeDetailResult(search.tag, true, null, search.status, search.reason);
        }

        MovieTags tag = search.tag;
        tag.setFile(searchFile);

        if (tag.getCollectionId() > 0) {
            CollectionsService collections = refreshSourceMetadata
                    ? requestTmdb.collectionService() : getCollectionService();
            scrapeCollection(mContext, tag, language, collections, refreshSourceMetadata);
        }

        // if there was no movie description in the native language get it from default
        if (tag.getPlot() == null || tag.getPlot().trim().isEmpty()) {
            if (log.isDebugEnabled()) log.debug("ScrapeDetailResult: getting description in en because plot non existent in {}", language);
            MovieIdDescription2.addDescription(movieId, tag, requestMoviesService);
        }
        tag.downloadPoster(mContext);
        tag.downloadBackdrop(mContext);
        return new ScrapeDetailResult(tag, true, null, ScrapeStatus.OKAY, null);
    }

    static void scrapeCollection(Context context, MovieTags tag, String language,
                                 CollectionsService collections, boolean refresh) {
        int id = tag.getCollectionId();
        // An upgraded saga may have selected artwork but no list of alternatives yet.
        tag.setCollectionImages(MovieCollectionImages.scrape(context, id, collections, refresh));
        boolean known = tag.loadStoredCollectionMetadata(context);
        if (known && !refresh) return;

        CollectionResult result = MovieCollection.getInfo(id, language, collections);
        CollectionInfo info = result.collectionInfo;
        if (result.status == ScrapeStatus.OKAY && info != null && info.id != null && info.id == id) {
            if (info.name != null && !info.name.trim().isEmpty()) tag.setCollectionName(info.name);
            if (info.description != null && !info.description.trim().isEmpty()) tag.setCollectionDescription(info.description);
            if (info.poster != null) tag.setCollectionPosterPath(info.poster);
            if (info.backdrop != null) tag.setCollectionBackdropPath(info.backdrop);
        }
        // Only a new saga needs the default files. Existing selections belong to the user.
        if (!known) {
            downloadCollectionImage(tag, ImageConfiguration.PosterSize.W342, ImageConfiguration.PosterSize.W92,
                    ImageConfiguration.BackdropSize.W1280, ImageConfiguration.BackdropSize.W300,
                    tag.getFile().toString(), context);
        }
    }

    @Override
    protected String internalGetPreferenceName() {
        return PREFERENCE_NAME;
    }
}

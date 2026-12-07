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

import com.archos.medialib.R;
import com.archos.mediascraper.GenreUtils;
import com.archos.mediascraper.ScraperImage;
import com.archos.mediascraper.ShowTags;
import com.uwetrottmann.tmdb2.entities.CastMember;
import com.uwetrottmann.tmdb2.entities.ContentRating;
import com.uwetrottmann.tmdb2.entities.CrewMember;
import com.uwetrottmann.tmdb2.entities.Genre;
import com.uwetrottmann.tmdb2.entities.Network;
import com.uwetrottmann.tmdb2.entities.SpokenLanguage;
import com.uwetrottmann.tmdb2.entities.TvShow;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

public class ShowIdParser {
    private static final Logger log = LoggerFactory.getLogger(ShowIdParser.class);

    private static final String DIRECTOR = "Director";

    private static Context mContext;

    public static ShowTags getResult(TvShow serie, String year, Context context, String requestedLanguage) {
        mContext = context;
        ShowTags result = new ShowTags();

        if (serie.overview != null) {
            if (log.isDebugEnabled()) log.debug("getResult: {} overview/plot {}", serie.name, serie.overview);
            result.setPlot(serie.overview);
        } else {
            log.warn("getResult: {} has no overview/plot", serie.name);
        }

        result.setRating(Math.round(serie.vote_average.floatValue() * 10)/10.0f);
        result.setTitle(serie.name + (( year != null) ? " " + year : ""));
        if (log.isDebugEnabled()) {
            log.debug("getResult: TMDb show id={} name={} original_language={} original_name={} spoken_languages={}",
                    serie.id, serie.name, serie.original_language, serie.original_name,
                    serie.spoken_languages);
        }
        result.setOriginalLanguage(serie.original_language);
        result.setOriginalTitle(serie.original_name);
        result.setTitleLanguage(TmdbTitleLanguage.forShow(serie.name, requestedLanguage,
                serie.original_name, serie.original_language, serie.translations));
        if (serie.spoken_languages != null) {
            List<String> spokenLanguages = new ArrayList<String>();
            for (SpokenLanguage spokenLanguage : serie.spoken_languages) {
                if (spokenLanguage != null) spokenLanguages.add(spokenLanguage.iso_639_1);
            }
            result.setSpokenLanguages(spokenLanguages);
        }
        if (log.isDebugEnabled()) {
            log.debug("getResult: normalized show metadata id={} original_language={} original_title={} spoken_languages={}",
                    serie.id, result.getOriginalLanguage(), result.getOriginalTitle(),
                    result.getSpokenLanguages());
        }

        if (log.isDebugEnabled()) log.debug("getResult: found title={}", serie.name);

        if (serie.content_ratings != null && serie.content_ratings.results != null)
            for (ContentRating results: serie.content_ratings.results)
                if (results.iso_3166_1 != null && results.iso_3166_1.equals("US"))
                    result.setContentRating(results.rating);

        if (serie.external_ids != null) result.setImdbId(serie.external_ids.imdb_id);
        result.setOnlineId(serie.id);
        if (log.isDebugEnabled()) log.debug("getResult: onlineId={}, imdbId={}", serie.id, serie.external_ids.imdb_id);
        result.setGenres(getLocalizedGenres(serie.genres));
        if (serie.genres != null) {
            List<Integer> genreIds = new ArrayList<>();
            for (Genre genre : serie.genres) {
                if (genre.id > 0) genreIds.add(genre.id);
            }
            result.setGenreIds(GenreUtils.formatGenreIds(genreIds));
        }

        for (Network network : serie.networks)
            result.addStudioIfAbsent(network.name, '|', ',');

        result.setPremiered(serie.first_air_date);
        result.setLastAirDate(serie.last_air_date);
        result.setStatus(serie.status);

        if (serie.poster_path != null) {
            if (log.isDebugEnabled()) log.debug("getResult: {} has poster_path={}{}", serie.id, ScraperImage.TMPL, serie.poster_path);
            result.addDefaultPosterTMDB(mContext, serie.poster_path);
        } else if (log.isDebugEnabled()) log.debug("getResult: no poster_path for {}", serie.id);
        if (serie.backdrop_path != null) {
            if (log.isDebugEnabled()) log.debug("getResult: {} has backdrop_path={}{}", serie.id, ScraperImage.TMBL, serie.backdrop_path);
            result.addDefaultBackdropTMDB(mContext, serie.backdrop_path);
        } else if (log.isDebugEnabled()) log.debug("getResult: no backdrop_path for {}", serie.id);

        if (serie.credits != null) {
            if (serie.credits.guest_stars != null)
                for (CastMember guestStar : serie.credits.guest_stars)
                    result.addActorIfAbsent(guestStar.name, guestStar.character);
            if (serie.credits.cast != null)
                for (CastMember actor : serie.credits.cast)
                    result.addActorIfAbsent(actor.name, actor.character);
            if (serie.credits.crew != null)
                for (CrewMember crew : serie.credits.crew)
                    if (crew.job.equals(DIRECTOR))
                        result.addDirectorIfAbsent(crew.name);
        } else {
            log.warn("getResult: credit is null for showId {}", serie.name);
        }

        return result;
    }

    // many genres are not translated on tmdb and localized request is returned in the local language making one to
    // one mapping difficult without changing all db structure --> revert to show trick which is the only way to cope
    // with fallback search in en is perfomed when localized search returns nothing
    private static List<String> getLocalizedGenres(List<Genre> genres) {
        ArrayList<String> localizedGenres = new ArrayList<>();
        for (Genre genre : genres) {
            switch (genre.id) {
                case 10759:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_action_adventure));
                    break;
                case 16:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_animation));
                    break;
                case 35:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_comedy));
                    break;
                case 80:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_crime));
                    break;
                case 99:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_documentary));
                    break;
                case 18:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_drama));
                    break;
                case 10751:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_family));
                    break;
                case 10762:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_kids));
                    break;
                case 9648:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_mystery));
                    break;
                case 10763:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_news));
                    break;
                case 10764:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_reality));
                    break;
                case 10765:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_scifi_fantasy));
                    break;
                case 10766:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_soap));
                    break;
                case 10767:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_talk));
                    break;
                case 10768:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_war_politics));
                    break;
                case 37:
                    localizedGenres.add(mContext.getString(R.string.tvshow_genre_western));
                    break;
                default:
                    log.warn("unknown genre: id={}, name={}", genre.id, genre.name);
                    localizedGenres.add(genre.name);
            }
        }
        return localizedGenres;
    }
}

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

import android.util.LruCache;

import com.archos.mediascraper.ScraperCache;
import com.uwetrottmann.tmdb2.Tmdb;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.TimeUnit;

import okhttp3.Cache;
import okhttp3.OkHttpClient;
import okhttp3.logging.HttpLoggingInterceptor;

public class MyTmdb extends Tmdb {

    private static final Logger log = LoggerFactory.getLogger(MyTmdb.class);
    private final static boolean CACHE = true;
    private final Cache mCache;

    // The automatic scraper shares a client. Each manual refresh gets its own response caches,
    // including for per-episode retries and English fallbacks within the same request.
    final LruCache<String, ShowIdTvSearchResult> showResponses = new LruCache<>(100);
    final LruCache<String, ShowIdSeasonSearchResult> seasonResponses = new LruCache<>(50);
    final LruCache<String, ShowIdEpisodeSearchResult> episodeResponses = new LruCache<>(10);

    public MyTmdb(String apiKey, Cache cache) {
        super(apiKey);
        this.mCache = cache;
    }

    @Override
    protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
        super.setOkHttpClientDefaults(builder);
        if (CACHE && mCache != null) {
            builder.cache(mCache).addNetworkInterceptor(new ScraperCache.CacheInterceptor());
            if (log.isTraceEnabled()) {
                builder.addInterceptor(new ScraperCache.isCacheResponding());
            }
        }
        if (log.isTraceEnabled()) {
            HttpLoggingInterceptor logging = new HttpLoggingInterceptor();
            logging.setLevel(HttpLoggingInterceptor.Level.BODY);
            builder.addNetworkInterceptor(logging);
        }
        builder.connectTimeout(ScraperCache.CONNECT_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        builder.readTimeout(ScraperCache.READ_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }
}

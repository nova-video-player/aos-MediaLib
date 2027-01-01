// Copyright 2026 Courville Software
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

package com.archos.mediacenter.utils.trakt;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.preference.PreferenceManager;
import androidx.test.core.app.ApplicationProvider;

import com.archos.environment.ArchosUtils;
import com.archos.mediacenter.utils.videodb.VideoDbInfo;
import com.uwetrottmann.trakt5.entities.AccessToken;
import com.uwetrottmann.trakt5.entities.PlaybackResponse;
import com.uwetrottmann.trakt5.TraktV2Authenticator;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.IOException;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class TraktTokenRefreshTest {

    private Application app;
    private SharedPreferences pref;
    private static final String SYNC_TIME = TraktService.PREFERENCE_TRAKT_LAST_TIME_SYNC_TO_DB_PROGRESS;

    @Before
    public void setUp() {
        app = ApplicationProvider.getApplicationContext();
        ArchosUtils.setGlobalContext(app);
        // Existing installations already have these keys on disk.
        pref = PreferenceManager.getDefaultSharedPreferences(app);
        pref.edit().putString(Trakt.KEY_TRAKT_ACCESS_TOKEN, "old-access")
                .putString("trakt_refresh_token", "old-refresh").putLong(SYNC_TIME, 123L)
                .putBoolean(TraktService.PREFERENCE_TRAKT_FIRST_SYNC_DONE, true).apply();
    }

    private Trakt.MyTraktV2 client(int refreshCode, Runnable beforeRefreshResponse) {
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override
            protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> {
                    Request request = chain.request();
                    boolean refresh = request.url().encodedPath().equals("/oauth/token");
                    if (refresh) beforeRefreshResponse.run();
                    int code = refresh ? refreshCode : 409;
                    String json = refresh && code == 200
                            ? "{\"access_token\":\"new-access\",\"refresh_token\":\"new-refresh\"}" : "{}";
                    return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(code).message("Local test response")
                            .body(ResponseBody.create(json, MediaType.get("application/json"))).build();
                });
            }
        };
        client.accessToken("old-access").refreshToken("old-refresh");
        return client;
    }

    private Request authenticate(Trakt.MyTraktV2 client) throws IOException {
        Request request = new Request.Builder().url("https://api.trakt.tv/sync/last_activities").build();
        Response unauthorized = new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(401).message("Unauthorized").build();
        return TraktV2Authenticator.handleAuthenticate(unauthorized, client);
    }

    private static retrofit2.Response<AccessToken> pollError(int status) {
        return retrofit2.Response.error(status, ResponseBody.create("{}", MediaType.get("application/json")));
    }

    @Test public void devicePollDistinguishesPendingFromFailureAndSuccess() throws Exception {
        assertNull(Trakt.readDevicePoll(pollError(400)));
        for (int status : new int[]{404, 409, 410, 418, 429}) {
            Trakt.DeviceCodePollError error = assertThrows(Trakt.DeviceCodePollError.class,
                    () -> Trakt.readDevicePoll(pollError(status)));
            assertEquals(status, error.status);
        }
        assertThrows(Trakt.AccountLockedError.class, () -> Trakt.readDevicePoll(pollError(423)));
        assertThrows(Trakt.ForbiddenError.class, () -> Trakt.readDevicePoll(pollError(403)));
        assertThrows(Trakt.ServiceUnavailableError.class, () -> Trakt.readDevicePoll(pollError(503)));
        AccessToken token = new AccessToken();
        token.access_token = "authorized";
        assertThrows(IOException.class, () -> Trakt.readDevicePoll(retrofit2.Response.success(token)));
        token.refresh_token = "refresh";
        assertEquals("authorized", Trakt.readDevicePoll(retrofit2.Response.success(token)).access_token);
    }

    @Test public void validationErrorDoesNotRetryTheRejectedPayload() throws IOException {
        Trakt.MyTraktV2 client = client(200, () -> {});
        retrofit2.Call<String> call = org.mockito.Mockito.mock(retrofit2.Call.class);
        org.mockito.Mockito.when(call.execute()).thenReturn(retrofit2.Response.error(422,
                ResponseBody.create("{}", MediaType.get("application/json"))));
        assertNull(new Trakt(app, client).exec(call));
        org.mockito.Mockito.verify(call).execute();
        org.mockito.Mockito.verify(call, org.mockito.Mockito.never()).clone();
    }

    @Test public void newerRemoteRewatchCanReplaceAPositiveWatchedBookmark() {
        VideoDbInfo file = new VideoDbInfo();
        file.duration = 100_000;
        file.creditsStartMs = 84_000;
        file.resume = 88_000;
        file.traktSeen = 1;
        file.lastTimePlayed = 100;
        PlaybackResponse remote = new PlaybackResponse();
        remote.paused_at = org.threeten.bp.OffsetDateTime.parse("1970-01-01T00:01:41Z");
        remote.progress = 20.0;
        assertTrue(TraktService.shouldImportRemoteResume(remote, file, 20, 20_000));
        file.lastTimePlayed = 102;
        assertFalse(TraktService.shouldImportRemoteResume(remote, file, 20, 20_000));
        file.lastTimePlayed = 100;
        remote.progress = 86.0;
        assertFalse(TraktService.shouldImportRemoteResume(remote, file, 86, 86_000));
        file.resume = -2;
        remote.progress = 20.0;
        assertFalse(TraktService.shouldImportRemoteResume(remote, file, 20, 20_000));
    }

    @Test
    public void playbackWatchUsesOneHistoryPostWithOriginalTimestampAndTruePauseProgress() {
        java.util.List<String> requests = new java.util.ArrayList<>();
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> {
                    Request request = chain.request();
                    okio.Buffer body = new okio.Buffer();
                    if (request.body() != null) request.body().writeTo(body);
                    requests.add(request.url().encodedPath() + " " + body.readUtf8());
                    return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(201).message("Created").body(ResponseBody.create("{}", MediaType.get("application/json"))).build();
                });
            }
        };
        client.accessToken("old-access");
        Trakt transport = new Trakt(app, client);
        com.archos.mediacenter.utils.videodb.VideoDbInfo info = new com.archos.mediacenter.utils.videodb.VideoDbInfo();
        info.isScraped = true;
        info.scraperMovieId = "42";
        info.lastTimePlayed = 1_700_000_000L;
        assertEquals(Trakt.Status.SUCCESS, transport.postWatchingPause(info, 92).status);
        assertEquals(Trakt.Status.SUCCESS, transport.postPlaybackWatch(info).status);
        assertEquals(2, requests.size());
        assertTrue(requests.get(0), requests.get(0).startsWith("/scrobble/pause "));
        assertTrue(requests.get(0), requests.get(0).contains("\"progress\":92"));
        assertTrue(requests.get(1), requests.get(1).startsWith("/sync/history "));
        assertTrue(requests.get(1), requests.get(1).contains("2023-11-14T22:13:20"));
    }

    @Test public void cleanupDeletesOnlyOlderPlaybackOfTheWatchedTitle() {
        java.util.List<String> requests = new java.util.ArrayList<>();
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> {
                    Request request = chain.request();
                    String path = request.url().encodedPath();
                    requests.add(request.method() + " " + path);
                    String json = "[]";
                    int code = 200;
                    if (path.equals("/sync/playback")) {
                        assertTrue(request.url().queryParameter("end_at").startsWith("2023-11-14T22:13:20"));
                        json = "[" + paused(7, 42, "22:12:00") + "," + paused(8, 42, "22:15:00")
                                + "," + paused(9, 99, "22:12:00") + "]";
                    } else if (path.equals("/sync/playback/7")) {
                        code = 404; // Already removed after an earlier response was lost.
                    }
                    return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                            .code(code).message("Test response").body(ResponseBody.create(json, MediaType.get("application/json"))).build();
                });
            }
        };
        client.accessToken("old-access");
        Trakt transport = new Trakt(app, client);
        VideoDbInfo movie = new VideoDbInfo();
        movie.scraperMovieId = "42";
        movie.lastTimePlayed = 1_700_000_000L;
        assertEquals(Trakt.Status.SUCCESS, transport.clearWatchedPlayback(movie));
        assertEquals(java.util.Arrays.asList("GET /sync/playback", "DELETE /sync/playback/7"), requests);
    }

    private static String paused(int id, int movieId, String time) {
        return "{\"id\":" + id + ",\"paused_at\":\"2023-11-14T" + time
                + "Z\",\"movie\":{\"ids\":{\"tmdb\":" + movieId + "}}}";
    }

    @Test public void failedWatchRequestsClassifyEachResponseIndependently() {
        java.util.Queue<Integer> codes = new java.util.ArrayDeque<>(java.util.Arrays.asList(423, 429, 409, 500));
        Trakt.MyTraktV2 client = new Trakt.MyTraktV2("key", "secret", "nova.trakt://auth") {
            @Override protected void setOkHttpClientDefaults(OkHttpClient.Builder builder) {
                super.setOkHttpClientDefaults(builder);
                builder.addInterceptor(chain -> new Response.Builder().request(chain.request())
                        .protocol(Protocol.HTTP_1_1).code(codes.remove()).message("Test error")
                        .body(ResponseBody.create("{}", MediaType.get("application/json"))).build());
            }
        };
        client.accessToken("old-access");
        Trakt transport = new Trakt(app, client);
        VideoDbInfo movie = new VideoDbInfo();
        movie.scraperMovieId = "42";
        assertEquals(Trakt.Status.ERROR_ACCOUNT_LOCKED, transport.postPlaybackWatch(movie).status);
        assertEquals(Trakt.Status.ERROR, transport.findPlaybackWatch(movie).status);
        assertEquals(Trakt.Status.ERROR, transport.postPlaybackWatch(movie).status);
        assertEquals(Trakt.Status.ERROR, transport.findPlaybackWatch(movie).status);
    }

    private void replaceLogin() {
        Trakt.accessToken tokens = new Trakt.accessToken();
        tokens.access_token = "other-access";
        tokens.refresh_token = "other-refresh";
        Trakt.completeSignIn(app, tokens);
    }

    private boolean prompted() {
        for (Intent intent : shadowOf(app).getBroadcastIntents()) {
            if (Trakt.TRAKT_ISSUE_REFRESH_TOKEN.equals(intent.getAction())) return true;
        }
        return false;
    }

    @Test
    public void tokensRotatedByTraktJavaAuthenticatorArePersisted() throws Exception {
        Trakt.MyTraktV2 client = client(200, () -> {});
        assertEquals("Bearer new-access", authenticate(client).header("Authorization"));
        assertEquals("new-access", Trakt.getAccessTokenFromPreferences(pref));
        assertEquals("new-refresh", pref.getString("trakt_refresh_token", null));
        assertEquals(123L, pref.getLong(SYNC_TIME, 0));
        assertTrue(Trakt.isFirstSyncDone(pref));
        assertNull(shadowOf(app).getNextStartedService());
    }

    @Test
    public void logoutDuringAutomaticRefreshKeepsCredentialsCleared() {
        Trakt.MyTraktV2 client = client(200, () -> Trakt.wipePreferences(pref, false));
        assertThrows(IOException.class, () -> authenticate(client));
        assertNull(Trakt.getAccessTokenFromPreferences(pref));
        assertFalse(pref.contains("trakt_refresh_token"));
        assertFalse(prompted());
    }

    @Test
    public void rejectedFallbackCannotClearReplacementLoginOrPrompt() {
        Trakt.MyTraktV2 client = client(400, this::replaceLogin);
        new Trakt(app, client).exec(client.sync().lastActivities2());
        assertEquals("other-access", Trakt.getAccessTokenFromPreferences(pref));
        assertEquals("other-refresh", pref.getString("trakt_refresh_token", null));
        assertFalse(prompted());
    }

    @Test
    public void explicitReplacementWipesBeforeSyncAndRejectsOldSuccess() {
        Trakt.MyTraktV2 client = client(200, this::replaceLogin);
        assertThrows(IOException.class, () -> authenticate(client));
        assertEquals("other-access", Trakt.getAccessTokenFromPreferences(pref));
        assertEquals("other-refresh", pref.getString("trakt_refresh_token", null));
        assertFalse(pref.contains(SYNC_TIME));
        assertFalse(Trakt.isFirstSyncDone(pref));
        assertTrue(shadowOf(app).getNextStartedService().getAction().endsWith(".WIPE"));
        assertTrue(shadowOf(app).getNextStartedService().getAction().endsWith(".SYNC"));
    }

    @Test
    public void rejectedCurrentRefreshClearsCredentialsAndPrompts() {
        Trakt.MyTraktV2 client = client(401, () -> {});
        new Trakt(app, client).exec(client.sync().lastActivities2());
        assertFalse(pref.contains(Trakt.KEY_TRAKT_ACCESS_TOKEN));
        assertFalse(pref.contains("trakt_refresh_token"));
        assertTrue(prompted());
    }

    @Test
    public void unavailableRefreshEndpointKeepsCredentialsAndPrompts() {
        Trakt.MyTraktV2 client = client(503, () -> {});
        new Trakt(app, client).exec(client.sync().lastActivities2());
        assertEquals("old-access", Trakt.getAccessTokenFromPreferences(pref));
        assertEquals("old-refresh", pref.getString("trakt_refresh_token", null));
        assertTrue(prompted());
    }
}

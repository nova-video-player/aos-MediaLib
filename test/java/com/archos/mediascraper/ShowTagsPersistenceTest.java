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

package com.archos.mediascraper;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.ContentUris;
import android.content.Context;
import android.database.MatrixCursor;
import android.net.Uri;

import com.archos.mediaprovider.video.ScraperStore;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Date;
import java.util.concurrent.atomic.AtomicBoolean;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class ShowTagsPersistenceTest {

    @Test
    public void rescrapeRepairsMissingPlotOnExistingShow() throws Exception {
        Context context = mock(Context.class);
        ContentResolver resolver = mock(ContentResolver.class);
        when(context.getContentResolver()).thenReturn(resolver);
        when(resolver.query(any(Uri.class), any(String[].class), nullable(String.class),
                nullable(String[].class), nullable(String.class))).thenAnswer(invocation -> {
                    Uri uri = invocation.getArgument(0);
                    String[] projection = invocation.getArgument(1);
                    MatrixCursor cursor = new MatrixCursor(projection);
                    if (ScraperStore.Show.URI.ALL.equals(uri) && projection.length == 2) {
                        cursor.addRow(new Object[] { 31L, 2252L });
                    } else if (ScraperStore.Show.URI.ALL.equals(uri) && cursor.getColumnIndex(ScraperStore.Show.PLOT) >= 0) {
                        cursor.newRow().add(ScraperStore.Show.ID, 31L)
                                .add(ScraperStore.Show.ONLINE_ID, 2252L)
                                .add(ScraperStore.Show.IMDB_ID, "tt0103514");
                    } else if (projection.length == 1) {
                        cursor.addRow(new Object[] { 0 });
                    }
                    return cursor;
                });
        Uri showUri = ContentUris.withAppendedId(ScraperStore.Show.URI.ID, 31L);
        when(resolver.update(eq(showUri), any(ContentValues.class), nullable(String.class),
                nullable(String[].class))).thenReturn(1);

        ShowTags show = new ShowTags();
        show.setTitle("X-Men: The Animated Series");
        show.setOnlineId(2252L);
        show.setImdbId("tt0103514");
        show.setPlot("Restored NFO description");

        assertEquals(31L, show.save(context, 42L));
        ArgumentCaptor<ContentValues> values = ArgumentCaptor.forClass(ContentValues.class);
        verify(resolver).update(eq(showUri), values.capture(), nullable(String.class),
                nullable(String[].class));
        assertEquals("Restored NFO description",
                values.getValue().getAsString(ScraperStore.Show.PLOT));
    }

    private static ContentValues saveOverStoredShow(String storedStatus, Long storedLastAirDate,
            ShowTags show) {
        Context context = mock(Context.class);
        ContentResolver resolver = mock(ContentResolver.class);
        when(context.getContentResolver()).thenReturn(resolver);
        when(resolver.query(any(Uri.class), any(String[].class), nullable(String.class),
                nullable(String[].class), nullable(String.class))).thenAnswer(invocation -> {
                    Uri uri = invocation.getArgument(0);
                    String[] projection = invocation.getArgument(1);
                    MatrixCursor cursor = new MatrixCursor(projection);
                    if (ScraperStore.Show.URI.ALL.equals(uri) && projection.length == 2) {
                        cursor.addRow(new Object[] { 31L, 1437L });
                    } else if (ScraperStore.Show.URI.ALL.equals(uri) && cursor.getColumnIndex(ScraperStore.Show.PLOT) >= 0) {
                        // stored row identical to the new scrape except for the series run
                        cursor.newRow().add(ScraperStore.Show.ID, 31L)
                                .add(ScraperStore.Show.ONLINE_ID, 1437L)
                                .add(ScraperStore.Show.PLOT, "Plot")
                                .add(ScraperStore.Show.ORIGINAL_LANGUAGE, "und")
                                .add(ScraperStore.Show.ORIGINAL_TITLE, "")
                                .add(ScraperStore.Show.SPOKEN_LANGUAGES, "")
                                .add(ScraperStore.Show.TITLE_LANGUAGE, "und")
                                .add(ScraperStore.Show.LAST_AIR_DATE, storedLastAirDate)
                                .add(ScraperStore.Show.STATUS, storedStatus);
                    } else if (projection.length == 1) {
                        cursor.addRow(new Object[] { 0 });
                    }
                    return cursor;
                });
        Uri showUri = ContentUris.withAppendedId(ScraperStore.Show.URI.ID, 31L);
        when(resolver.update(eq(showUri), any(ContentValues.class), nullable(String.class),
                nullable(String[].class))).thenReturn(1);

        show.setTitle("Firefly");
        show.setOnlineId(1437L);
        show.setPlot("Plot");
        assertEquals(31L, show.save(context, 42L));
        ArgumentCaptor<ContentValues> values = ArgumentCaptor.forClass(ContentValues.class);
        verify(resolver, atMost(1)).update(eq(showUri), values.capture(), nullable(String.class),
                nullable(String[].class));
        return values.getAllValues().isEmpty() ? null : values.getValue();
    }

    @Test
    public void rescrapeRecordsThatShowEnded() {
        ShowTags show = new ShowTags();
        show.setStatus("Ended");
        show.setLastAirDate(new Date(1041379200000L));

        ContentValues values = saveOverStoredShow("Returning Series", 1028246400000L, show);

        assertNotNull("status change must update the stored show", values);
        assertEquals("Ended", values.getAsString(ScraperStore.Show.STATUS));
        assertEquals(Long.valueOf(1041379200000L), values.getAsLong(ScraperStore.Show.LAST_AIR_DATE));
    }

    @Test
    public void unchangedRunDoesNotUpdateStoredShow() {
        ShowTags show = new ShowTags();
        show.setStatus("Ended");
        show.setLastAirDate(new Date(1041379200000L));

        assertNull(saveOverStoredShow("Ended", 1041379200000L, show));
    }

    @Test
    public void unknownRunDoesNotEraseStoredValues() {
        ShowTags show = new ShowTags();
        show.setRating(8.5f); // forces a base info update without run information

        ContentValues values = saveOverStoredShow("Ended", 1041379200000L, show);

        assertNotNull(values);
        assertFalse(values.containsKey(ScraperStore.Show.STATUS));
        assertFalse(values.containsKey(ScraperStore.Show.LAST_AIR_DATE));
    }

    @Test
    public void duplicateInsertRaceReusesExistingShow() {
        Context context = mock(Context.class);
        ContentResolver resolver = mock(ContentResolver.class);
        AtomicBoolean insertAttempted = new AtomicBoolean();
        when(context.getContentResolver()).thenReturn(resolver);
        when(resolver.insert(eq(ScraperStore.Show.URI.BASE), any(ContentValues.class)))
                .thenAnswer(invocation -> {
                    insertAttempted.set(true);
                    return null;
                });
        when(resolver.query(any(Uri.class), any(String[].class), nullable(String.class),
                nullable(String[].class), nullable(String.class))).thenAnswer(invocation -> {
                    Uri uri = invocation.getArgument(0);
                    String[] projection = invocation.getArgument(1);
                    MatrixCursor cursor = new MatrixCursor(projection);
                    if (insertAttempted.get() && ScraperStore.Show.URI.ALL.equals(uri)
                            && cursor.getColumnIndex(ScraperStore.Show.PLOT) >= 0) {
                        cursor.newRow().add(ScraperStore.Show.ID, 77L)
                                .add(ScraperStore.Show.ONLINE_ID, 5678L);
                    }
                    return cursor;
                });

        ShowTags show = new ShowTags();
        show.setTitle("Concurrent show");
        show.setOnlineId(5678L);

        assertEquals(77L, show.save(context, 42L));
        verify(resolver).insert(eq(ScraperStore.Show.URI.BASE), any(ContentValues.class));
    }
}

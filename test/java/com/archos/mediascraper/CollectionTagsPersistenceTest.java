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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.VideoDb;
import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.VideoProvider;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class CollectionTagsPersistenceTest {
    @Test
    public void missingFileRetriesTheSelectedImageOnly() throws IOException {
        String url = "https://image.tmdb.org/t/p/w342/chosen.jpg";
        File file = new File(RuntimeEnvironment.getApplication().getCacheDir(), "chosen.jpg");
        assertEquals("/default.jpg", AllCollectionScrapeService.artworkToDownload(null, null, "/default.jpg"));
        assertEquals("/chosen.jpg", AllCollectionScrapeService.artworkToDownload(file.getPath(), url, "/default.jpg"));
        assertTrue(file.createNewFile());
        assertNull(AllCollectionScrapeService.artworkToDownload(file.getPath(), url, "/default.jpg"));
    }

    @Test
    public void refreshKeepsSelectedArtworkAndFillsOnlyMissingImages() {
        Application app = RuntimeEnvironment.getApplication();
        ArchosUtils.setGlobalContext(app);
        Robolectric.setupContentProvider(VideoProvider.class, ScraperStore.AUTHORITY);
        SQLiteDatabase db = VideoDb.get(app);
        CollectionTags initial = new CollectionTags();
        initial.setId(8091);
        initial.setTitle("Old");
        initial.setPosterLargeFile("chosen.jpg");
        initial.setPosterLargeUrl("chosen-url");
        assertEquals(8091, initial.save(app, false));
        CollectionTags tags = new CollectionTags();
        tags.setId(8091);
        tags.setTitle("Updated");
        tags.setPosterLargeFile("default.jpg");
        tags.setPosterLargeUrl("default-url");
        tags.setBackdropLargeFile("wide.jpg");
        tags.setBackdropLargeUrl("wide-url");
        assertEquals(8091, tags.save(app, true));

        tags.setBackdropLargeFile("replacement.jpg");
        assertEquals(8091, tags.save(app, true));
        try (Cursor cursor = db.rawQuery("SELECT m_coll_name,m_coll_po_large_file,m_coll_po_large_url,"
                + "m_coll_bd_large_file,m_coll_bd_large_url FROM movie_collection WHERE m_coll_id=8091 "
                + "AND m_coll_poster_id IN (SELECT _id FROM movie_collection_posters WHERE m_coll_po_large_file='chosen.jpg') "
                + "AND m_coll_backdrop_id IN (SELECT _id FROM movie_collection_backdrops WHERE m_coll_bd_large_file='wide.jpg')",
                null)) {
            assertTrue(cursor.moveToFirst());
            assertEquals("Updated", cursor.getString(0));
            assertEquals("chosen.jpg", cursor.getString(1));
            assertEquals("chosen-url", cursor.getString(2));
            assertEquals("wide.jpg", cursor.getString(3));
            assertEquals("wide-url", cursor.getString(4));
        }
    }
}

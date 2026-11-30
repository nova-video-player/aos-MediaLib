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

package com.archos.mediaprovider.video;

import static org.junit.Assert.assertEquals;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Auto refresh and availability must find the server row written by the scanner. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {24, 33})
public class ServerRowSelectionTest {

    private SQLiteDatabase db;

    @Before
    public void setUp() {
        db = SQLiteDatabase.create(null);
        db.execSQL("CREATE TABLE smb_server (_id INTEGER PRIMARY KEY, _data TEXT, active INTEGER)");
        // rows in NetworkScannerServiceVideo format: scheme://host[:port], no trailing slash
        insert("webdav://[::1]:8080");
        insert("webdav://[200:db8::1]");
        insert("smb://nas");
        insert("ftp://[200:db8::2]:21");
        insert("webdav://[200:db8::1]:8081");
        insert("smb://nas-1");
        insert("smb://nas_1");
        insert("smb://nas-1/sub");
    }

    @After
    public void tearDown() {
        db.close();
    }

    private void insert(String data) {
        ContentValues cv = new ContentValues();
        cv.put("_data", data);
        cv.put("active", 0);
        db.insert("smb_server", null, cv);
    }

    private String match(String shortcut) {
        String[] args = RemoteStateService.serverRowSelectionArgs(Uri.parse(shortcut));
        StringBuilder found = new StringBuilder();
        try (Cursor c = db.query("smb_server", new String[]{"_data"},
                RemoteStateService.serverRowSelection(args), args, null, null, "_data")) {
            while (c.moveToNext()) {
                if (found.length() > 0) found.append(',');
                found.append(c.getString(0));
            }
        }
        return found.toString();
    }

    @Test
    public void matchesScannerRowsWithoutTrailingSlash() {
        assertEquals("webdav://[::1]:8080", match("webdav://[::1]:8080/media/"));
        assertEquals("smb://nas", match("smb://nas/share/"));
    }

    @Test
    public void matchesExplicitOrOmittedDefaultPort() {
        assertEquals("webdav://[200:db8::1]", match("webdav://[200:db8::1]:80/a/"));
        assertEquals("webdav://[200:db8::1]", match("webdav://[200:db8::1]/a/"));
        assertEquals("ftp://[200:db8::2]:21", match("ftp://[200:db8::2]/pub/"));
        assertEquals("smb://nas", match("smb://nas:445/share/"));
    }

    @Test
    public void wildcardCharactersInServerNamesAreLiteral() {
        assertEquals("smb://nas_1", match("smb://nas_1/share/"));
        assertEquals("smb://nas-1,smb://nas-1/sub", match("smb://nas-1/share/"));
        assertEquals("smb://nas_1", match("smb://NAS_1/"));
    }

    @Test
    public void keepsDistinctPortsAndHostsApart() {
        assertEquals("webdav://[200:db8::1]:8081", match("webdav://[200:db8::1]:8081/"));
        assertEquals("", match("webdav://[::1]:8081/"));
        assertEquals("", match("webdav://[::2]:8080/"));
    }
}

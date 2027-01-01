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

package com.archos.mediacenter.utils;

import com.archos.filecorelibrary.ProfileStorage;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;
import android.net.Uri;
import android.util.Log;


import com.archos.filecorelibrary.FileUtils;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

public enum ShortcutDbAdapter {

    VIDEO(ShortcutDbAdapter.DATABASE_VIDEO_TABLE, ShortcutDbAdapter.DATABASE_CREATE_VIDEO5);

    private static final String TAG = "ShortcutDbAdapter";
    private final static boolean DBG = false;

    // To be incremented each time the architecture of the database is changed
    private static final int DATABASE_VERSION = 5;

    public static final String KEY_PATH = "path";
    public static final String KEY_IPPATH = "ippath";
    public static final String KEY_FRIENDLY_URI= "friendly_url";
    // indicates if a folder needs to be rescanned automatically
    public static final String KEY_RESCAN= "rescan";

    public static final String KEY_NAME = "name";
    public static final String KEY_ROWID = "_id";

    private static final String DATABASE_NAME = ProfileStorage.name("shortcuts_db");
    private static final String DATABASE_VIDEO_TABLE = "shortcuts_table_video";

    private static final String DATABASE_CREATE_VIDEO =
        "create table shortcuts_table_video (_id integer primary key autoincrement, " + KEY_PATH + " text not null, " +  KEY_NAME + " text not null, " + KEY_IPPATH + " text" + ", "+KEY_FRIENDLY_URI+" text);";

    private static final String DATABASE_CREATE_VIDEO5 =
            "create table shortcuts_table_video (_id integer primary key autoincrement, "
                    + KEY_PATH + " text not null, "
                    + KEY_NAME + " text not null, "
                    + KEY_IPPATH + " text" + ", "
                    + KEY_FRIENDLY_URI + " text" + ", "
                    + KEY_RESCAN + " INTEGER DEFAULT (1)" +
                    ");";


    private static final String[] SHORTCUT_COLS = { KEY_ROWID, KEY_PATH, KEY_IPPATH, KEY_NAME, KEY_FRIENDLY_URI, KEY_RESCAN };

    private DatabaseHelper mDbHelper;
    // The path is the only info the other classes need to know.
    // The database id is only needed locally for the database management
    private SQLiteDatabase mDb;
    private final String mDatabaseTable;

    public boolean isDbOpen() {
        return mDb != null && mDb.isOpen();
    }

    private static void addPathCandidates(List<String> paths, String path) {
        if (path == null) return;
        if (!paths.contains(path)) paths.add(path);
        String decodedPath = FileUtils.decodeUri(Uri.parse(path));
        if (decodedPath != null && !paths.contains(decodedPath)) paths.add(decodedPath);
    }

    private static Uri parseScanPath(String path) {
        return Uri.parse(FileUtils.escapeInvalidPercentEncoding(path));
    }

    public boolean isHimselfOrAncestorShortcut(Context context, String path) {
        open(context);
        Uri uri = Uri.parse(path);
        List<String> uriToCheck = new ArrayList<>();// every ancestors
        String where = KEY_PATH + " in (";
        while (uri != null && (uri.getHost() != null && !uri.getHost().isEmpty()
                || uri.getPath() != null && !uri.getPath().isEmpty())) { // while we have something like scheme://host/path or scheme://host or scheme://path
            String uriString = uri.toString();
            addPathCandidates(uriToCheck, uriString);
            if(uriString.endsWith("/")) //also removing last "/"
                addPathCandidates(uriToCheck, uriString.substring(0, uriString.length() - 1));
            uri = FileUtils.getParentUrl(uri);

        }
        if (!uriToCheck.isEmpty()) { //building where string : " path in {?, ?, ?}
            boolean isFirst = true;
            for (String stringUri : uriToCheck) {
                if (!isFirst)
                    where += ", ";
                where += "?";
                isFirst = false;

            }
            where += ")";
            Cursor c = mDb.query(mDatabaseTable,
                    SHORTCUT_COLS,
                    where,
                    uriToCheck.toArray(new String[0]),
                    null,
                    null,
                    null);
            c.moveToFirst();
            boolean ret = c.getCount()>0;
            c.close();
            close();
            return ret;
        }
        close();
        return false;
    }


    public static class Shortcut implements Serializable{
        private final String mName;
        private final String mUri;
        private final String mFriendlyUri;
        private Long mId;
        private boolean mRescan;

        public String getUri() {
            return mUri;
        }
        public String getName() {
            return mName;
        }
        public boolean getRescan() {
            return mRescan;
        }

        public Long getID() {
            return mId;
        }
        public void setID(Long id) {
            mId = id;
        }
        public String getFriendlyUri() {
            return mFriendlyUri;
        }
        public Shortcut(String name, String uri, String friendlyUri){
            mName = name;
            mUri = uri;
            mId = Long.valueOf(-1);
            mRescan = true;
            if(friendlyUri!=null&&!friendlyUri.isEmpty())
                mFriendlyUri = friendlyUri;
            else
                mFriendlyUri = mUri;
        }
        public Shortcut(String name, String uri){
            this(name, uri, uri);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (o == null || getClass() != o.getClass()) return false;

            Shortcut shortcut = (Shortcut) o;

            return !(mUri != null ? !mUri.equals(shortcut.mUri) : shortcut.mUri != null);

        }

        @Override
        public int hashCode() {
            return mUri != null ? mUri.hashCode() : 0;
        }
    }
    ShortcutDbAdapter(String databaseTable, String databaseCreate) {
        mDatabaseTable = databaseTable;
    }

    /*
     * Open the shortcut database
     */
    private void open(Context ct) throws SQLException {
        if(mDbHelper==null&&ct!=null)
            mDbHelper = new DatabaseHelper(ct.getApplicationContext());
        if(mDbHelper!=null)
            mDb = mDbHelper.getWritableDatabase();
    }

    /*
     * Close the shortcut database
     */
    public void close() {
        if (mDb != null && mDb.isOpen()) {
            mDb.close();
        }
        if (mDbHelper != null) {
            mDbHelper.close();
        }
    }

    /**
     * NEW 2015: better have direct access to the cursor
     * @return
     */
    public Cursor queryAllShortcuts(Context context) {
        return getAllShortcuts(context, null, null);
    }

    /**
     * Returns a copied list of URIs that are marked for automatic rescan.
     * Uses a local DatabaseHelper so the singleton mDb/mDbHelper state is never touched.
     * Safe to call from any thread.
     */
    public List<Uri> getRescanUris(Context context) {
        List<Uri> uris = new ArrayList<>();
        DatabaseHelper helper = new DatabaseHelper(context.getApplicationContext());
        try {
            SQLiteDatabase db = helper.getReadableDatabase();
            Cursor c = db.query(mDatabaseTable,
                    new String[]{KEY_PATH, KEY_RESCAN},
                    KEY_RESCAN + " = 1",
                    null, null, null, null);
            try {
                while (c.moveToNext()) {
                    String path = c.getString(c.getColumnIndexOrThrow(KEY_PATH));
                    if (path != null) uris.add(parseScanPath(path));
                }
            } finally {
                c.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "getRescanUris: failed", e);
        } finally {
            helper.close();
        }
        return uris;
    }

    /** Returns every indexed root, or null if the database could not be read. */
    public List<Uri> getIndexedUris(Context context) {
        List<Uri> uris = new ArrayList<>();
        DatabaseHelper helper = new DatabaseHelper(context.getApplicationContext());
        try {
            SQLiteDatabase db = helper.getReadableDatabase();
            Cursor c = db.query(mDatabaseTable, new String[]{KEY_PATH},
                    null, null, null, null, null);
            try {
                while (c.moveToNext()) {
                    String path = c.getString(c.getColumnIndexOrThrow(KEY_PATH));
                    if (path != null) uris.add(parseScanPath(path));
                }
            } finally {
                c.close();
            }
        } catch (Exception e) {
            Log.w(TAG, "getIndexedUris: failed", e);
            return null;
        } finally {
            helper.close();
        }
        return uris;
    }

    public int numberOfShortcuts(Context context) {
        Cursor shortcuts = getAllShortcuts(context, null, null);
        if (shortcuts == null)
            return 0;
        else {
            int count = shortcuts.getCount();
            shortcuts.close();
            return count;
        }
    }

    /**
     * NEW 2015: better have direct access to the DB
     * This new version does not need the ipPath parameter, it just use the regular path + a name
     * @return true if it succeeded
     */
    public boolean addShortcut(Context context, Shortcut shortcut) {
        SQLiteDatabase db = new DatabaseHelper(context).getWritableDatabase();
        ContentValues val = new ContentValues(2);
        val.put(KEY_PATH, shortcut.getUri());
        val.put(KEY_IPPATH, shortcut.getUri()); // no need for specific IpPath, just using the regular one...
        val.put(KEY_NAME, shortcut.getName());
        val.put(KEY_RESCAN, shortcut.getRescan());
        val.put(KEY_FRIENDLY_URI, shortcut.getFriendlyUri());
        long id = db.insert(mDatabaseTable, null, val);
        boolean success = (id != -1);
        shortcut.setID(id);

        db.close();
        return success;
    }

    /**
     * NEW 2015: better have direct access to the DB
     * @return true if it succeeded
     */
    public boolean deleteShortcut(Context context, long shortcutId) {
        open(context);
        SQLiteDatabase db = new DatabaseHelper(context).getWritableDatabase();
        boolean success = (db.delete(mDatabaseTable, KEY_ROWID + " = ?", new String[]{Long.toString(shortcutId)}) > 0);

        db.close();
        return success;
    }

    /**
     * NEW 2015: better have direct access to the DB
     * @return the (first) shortcut ID if this path is in the shortcut database
     */
    public long isShortcut(Context context, String path) {
        if (path == null) return -1;
        List<String> paths = new ArrayList<>();
        addPathCandidates(paths, path);
        StringBuilder selection = new StringBuilder(KEY_PATH).append(" IN (");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) selection.append(", ");
            selection.append("?");
        }
        selection.append(")");
        open(context);
        Cursor c = mDb.query(mDatabaseTable,
                SHORTCUT_COLS,
                selection.toString(),
                paths.toArray(new String[0]),
                null,
                null,
                null);
        c.moveToFirst();
        long id=-1;
        if (c.getCount()>0) {
            id = c.getLong(c.getColumnIndexOrThrow(KEY_ROWID));
        }
        c.close();
        close();
        return id;
    }

    public boolean deleteShortcut(Context context, String uri) {
        if (uri == null) return false;
        List<String> paths = new ArrayList<>();
        addPathCandidates(paths, uri);
        StringBuilder selection = new StringBuilder();
        selection.append(KEY_PATH).append(" IN (");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) selection.append(", ");
            selection.append("?");
        }
        selection.append(") OR ").append(KEY_IPPATH).append(" IN (");
        for (int i = 0; i < paths.size(); i++) {
            if (i > 0) selection.append(", ");
            selection.append("?");
        }
        selection.append(")");
        String[] where = new String[paths.size() * 2];
        for (int i = 0; i < paths.size(); i++) {
            where[i] = paths.get(i);
            where[paths.size() + i] = paths.get(i);
        }
        open(context);
        boolean ret = mDb.delete(mDatabaseTable, selection.toString(), where) > 0;
        close();
        return ret;
    }

    public Cursor getAllShortcuts(Context context, String where, String [] whereArgs) {
        try {
            open(context);
            if (mDb == null || !mDb.isOpen()) {
                Log.e(TAG, "getAllShortcuts: Database is closed or null!");
                return null;
            }
            return mDb.query(mDatabaseTable,
                    SHORTCUT_COLS,
                    where,
                    whereArgs,
                    null,
                    null,
                    null);
        }
        catch (SQLiteException | NullPointerException e) {
            // The table corresponding to this type does not exist yet
            Log.w(TAG, "getAllShortcuts: Exception occurred", e);
            return null;
        }
    }

    public void setRescanShortcut(Context context, boolean toRescan, String shortcutName) {
        // mark shortcut to be considered for automatic/global rescan
        open(context);
        ContentValues cv = new ContentValues(1);
        cv.put(KEY_RESCAN, toRescan ? 1 : 0);
        mDb.update(mDatabaseTable, cv, KEY_NAME + " = ?", new String[]{shortcutName});
        close();
    }

    public List<Shortcut> cursorToShortcutList(Cursor cursor){
        List<Shortcut>shortcuts = new ArrayList<>();
        if(cursor.getCount()>0){
            cursor.moveToFirst();
            do{
                shortcuts.add(cursorToShortcut(cursor));
            }while (cursor.moveToNext());
        }
        return shortcuts;
    }
    private Shortcut cursorToShortcut(Cursor cursor){
        int rowIdColumnIndex = cursor.getColumnIndex(KEY_ROWID);
        int pathColumnIndex = cursor.getColumnIndex(KEY_PATH);
        int nameColumnIndex = cursor.getColumnIndex(KEY_NAME);
        int friendlyUriColumnIndex = cursor.getColumnIndex(KEY_FRIENDLY_URI);
        String path = cursor.getString(pathColumnIndex);
        String name = cursor.getString(nameColumnIndex);
        String friendlyuri = cursor.getString(friendlyUriColumnIndex);
        Shortcut shortcut = new Shortcut(name, path, friendlyuri);
        long rowId = cursor.getLong(rowIdColumnIndex);
        shortcut.setID(rowId);
        return shortcut;
    }
    private static class DatabaseHelper extends SQLiteOpenHelper {

        DatabaseHelper(Context context) {
            super(context, DATABASE_NAME, null, DATABASE_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            if (DBG) Log.d(TAG, "onCreate: creating db " + DATABASE_VIDEO_TABLE);
            // This method is only called once when the database is created for the first time
            db.execSQL(DATABASE_CREATE_VIDEO5);
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            Log.d(TAG, "onUpgrade: upgrading database from version " + oldVersion + " to " + newVersion);
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE "+DATABASE_VIDEO_TABLE+" ADD COLUMN " + KEY_IPPATH + " TEXT");
            }
            if (oldVersion < 3) {
                db.execSQL("ALTER TABLE "+DATABASE_VIDEO_TABLE+" ADD COLUMN " + KEY_NAME + " TEXT");
            }
            if (oldVersion < 4) {
                db.execSQL("ALTER TABLE "+DATABASE_VIDEO_TABLE+" ADD COLUMN " + KEY_FRIENDLY_URI + " TEXT");
            }
            if (oldVersion < 5) {
                db.execSQL("ALTER TABLE "+DATABASE_VIDEO_TABLE+" ADD COLUMN " + KEY_RESCAN + " INTEGER DEFAULT (1)");
            }
        }
    }


}

// Copyright 202 Courville Software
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

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;

import com.archos.mediaprovider.video.ScraperStore;
import com.archos.mediaprovider.video.ScraperStore.MovieCollections;
import com.archos.mediascraper.themoviedb3.ImageConfiguration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayList;

public class CollectionTags implements Parcelable {
    private static final Logger log = LoggerFactory.getLogger(CollectionTags.class);

    protected long mId;
    protected String mTitle;
    protected String mPlot;
    protected String mPosterPath = null;
    protected String mPosterLargeUrl = null;
    protected String mPosterLargeFile = null;
    protected String mPosterThumbUrl = null;
    protected String mPosterThumbFile = null;
    protected String mBackdropPath = null;
    protected String mBackdropLargeUrl = null;
    protected String mBackdropLargeFile = null;
    protected String mBackdropThumbUrl = null;
    protected String mBackdropThumbFile = null;
    protected ScraperImage mPoster, mBackdrop;

    public CollectionTags() {
    }

    public CollectionTags(Parcel in) {
        this();
        readFromParcel(in);
    }

    public static final Creator<CollectionTags> CREATOR = new Creator<CollectionTags>() {
        @Override
        public CollectionTags createFromParcel(Parcel in) {
            return new CollectionTags(in);
        }

        @Override
        public CollectionTags[] newArray(int size) {
            return new CollectionTags[size];
        }
    };

    public int describeContents() {
        return 0;
    }

    public long getId() { return mId; }
    public String getPlot() { return mPlot; }
    public String getTitle() { return mTitle; }
    public ScraperImage getPosterImage() { return mPoster; }
    public ScraperImage getBackdropImage() { return mBackdrop; }
    public void setId(long id) { mId = id; }
    public void setPlot(String plot) { mPlot = plot; }
    public void setTitle(String title) { mTitle = title; }
    public void setPoster(ScraperImage scraperImage) { mPoster = scraperImage; };
    public void setBackdrop(ScraperImage scraperImage) { mBackdrop = scraperImage; }
    public void setPosterLargeUrl(String posterLargeUrl) { mPosterLargeUrl = posterLargeUrl; }
    public void setPosterPath(String posterPath) { mPosterPath = posterPath; }
    public String getPosterPath() { return mPosterPath; }
    public String getPosterLargeUrl() { return mPosterLargeUrl; }
    public void setPosterLargeFile(String posterLargeFile) { mPosterLargeFile = posterLargeFile; }
    public String getPosterLargeFile() { return mPosterLargeFile; }
    public void setPosterThumbUrl(String posterThumbUrl) { mPosterThumbUrl = posterThumbUrl; }
    public String getPosterThumbUrl() { return mPosterThumbUrl; }
    public void setPosterThumbFile(String posterThumbFile) { mPosterThumbFile = posterThumbFile; }
    public String getPosterThumbFile() { return mPosterThumbFile; }
    public void setBackdropPath(String backdropPath) { mBackdropPath = backdropPath; }
    public String getBackdropPath() { return mBackdropPath; }
    public void setBackdropLargeUrl(String backdropLargeUrl) { mBackdropLargeUrl = backdropLargeUrl; }
    public String getBackdropLargeUrl() { return mBackdropLargeUrl; }
    public void setBackdropLargeFile(String backdropLargeFile) { mBackdropLargeFile = backdropLargeFile; }
    public String getBackdropLargeFile() { return mBackdropLargeFile; }
    public void setBackdropThumbUrl(String backdropThumbUrl) { mBackdropThumbUrl = backdropThumbUrl; }
    public String getBackdropThumbUrl() { return mBackdropThumbUrl; }
    public void setBackdropThumbFile(String backdropThumbFile) { mBackdropThumbFile = backdropThumbFile; }
    public String getBackdropThumbFile() { return mBackdropThumbFile; }

    public File getCover() {
        ScraperImage image = mPoster;
        if (image != null)
            return image.getLargeFileF();
        return null;
    }

    public File getBackdrop() {
        ScraperImage image = mBackdrop;
        if (image != null)
            return image.getLargeFileF();
        return null;
    }

    public void downloadPoster(Context context) {
        ScraperImage image = mPoster;
        if (image != null)
            image.download(context);
        else
            if (log.isDebugEnabled()) log.debug("downloadPoster: image is null for {}, url {}", mTitle, image.getLargeUrl());
    }

    public void downloadBackdrop(Context context) {
        ScraperImage image = mBackdrop;
        if (image != null)
            image.download(context);
        else
            if (log.isDebugEnabled()) log.debug("downloadBackdrop: image is null for {}, url {}", mTitle, image.getLargeUrl());
    }

    public final void downloadAllImages(Context context) {
        downloadPoster(context);
        downloadBackdrop(context);
    }

    private static final String[] PROJECTION_ID = new String[] { ScraperStore.MovieCollections.ID };
    private static final String WHERE_ID = ScraperStore.MovieCollections.ID + "=?";

    /**
     * Saves the information. Blocking!
     * First queries the db to find the ID, don't use this if you can avoid it.
     * @param context Context to be used
     * @return id of item in the database
     */
    public final long save(Context context, boolean forceUpdate) {

        if (log.isDebugEnabled()) log.debug("save: collection {}, title {}, forceUpdate {}", mId, mTitle, forceUpdate);

        ContentResolver cr = context.getContentResolver();
        boolean update = forceUpdate;
        if (!update) {
            try (Cursor c = cr.query(MovieCollections.URI.BASE, PROJECTION_ID, WHERE_ID,
                    new String[]{String.valueOf(mId)}, null)) {
                update = c != null && c.moveToFirst();
            }
        }
        ContentProviderOperation.Builder cop;
        if (update) {
            cop = ContentProviderOperation.newUpdate(MovieCollections.URI.BASE)
                    .withSelection(WHERE_ID, new String[]{String.valueOf(mId)});
        } else {
            cop = ContentProviderOperation.newInsert(MovieCollections.URI.BASE)
                    .withValue(MovieCollections.ID, mId);
        }

        cop.withValue(MovieCollections.NAME, mTitle);
        cop.withValue(MovieCollections.SORT_NAME, mTitle);
        cop.withValue(MovieCollections.DESCRIPTION, mPlot);
        ArrayList<ContentProviderOperation> allOperations = new ArrayList<>();
        allOperations.add(cop.build());
        addDefaultArtwork(allOperations, mId, ScraperImage.Type.COLLECTION_POSTER,
                mPosterLargeUrl, mPosterLargeFile, mPosterThumbUrl, mPosterThumbFile);
        addDefaultArtwork(allOperations, mId, ScraperImage.Type.COLLECTION_BACKDROP,
                mBackdropLargeUrl, mBackdropLargeFile, mBackdropThumbUrl, mBackdropThumbFile);

        long result = -1;
        try {
            ContentProviderResult[] results = cr.applyBatch(ScraperStore.AUTHORITY, allOperations);
            result = (results != null && results.length > 0) ? mId : -1;
        } catch (RemoteException | OperationApplicationException e) {
            log.error("Exception", e);
        }
        return result;
    }

    // Check at write time: a selection can change while the scraper is downloading images.
    static void addDefaultArtwork(ArrayList<ContentProviderOperation> operations, long id,
                                  ScraperImage.Type type, String url, String file,
                                  String thumbUrl, String thumbFile) {
        if (file == null && url == null) return;
        String selected = type == ScraperImage.Type.COLLECTION_POSTER
                ? MovieCollections.POSTER_ID : MovieCollections.BACKDROP_ID;
        int imageIndex = operations.size();
        ScraperImage image = new ScraperImage(type, null);
        image.setLargeUrl(url);
        image.setLargeFile(file);
        image.setThumbUrl(thumbUrl);
        image.setThumbFile(thumbFile);
        operations.add(image.getSaveOperation(id));
        ContentProviderOperation.Builder update = ContentProviderOperation.newUpdate(MovieCollections.URI.BASE)
                .withValueBackReference(selected, imageIndex)
                .withSelection(WHERE_ID + " AND " + type.largeFileColumn + " IS NULL AND ("
                                + type.largeUrlColumn + " IS NULL OR " + type.largeUrlColumn + "=?)",
                        new String[]{String.valueOf(id), url});
        if (url != null) update.withValue(type.largeUrlColumn, url);
        if (file != null) update.withValue(type.largeFileColumn, file);
        if (thumbUrl != null) update.withValue(type.thumbUrlColumn, thumbUrl);
        if (thumbFile != null) update.withValue(type.thumbFileColumn, thumbFile);
        operations.add(update.build());
    }

    @Override
    public String toString() {
        return " TITLE=" + mTitle + " / PLOT=" + mPlot + " / COVER=" + getCover();
    }

    private void readFromParcel(Parcel in) {
        mId = in.readLong();
        mTitle = in.readString();
        mPlot = in.readString();
    }

    public void writeToParcel(Parcel out, int flags) {
        out.writeLong(mId);
        out.writeString(nonNull(mTitle));
        out.writeString(nonNull(mPlot));
    }

    protected final static String nonNull(String source) {
        return (source == null ? "" : source);
    }

    // generates the various posters/backdrops based on URL
    public void downloadImage(Context context) {
        downloadCollectionImage(ImageConfiguration.PosterSize.W342,     // large poster
                ImageConfiguration.PosterSize.W92,                      // thumb poster
                ImageConfiguration.BackdropSize.W1280,                  // large bd
                ImageConfiguration.BackdropSize.W300,                   // thumb bd
                mTitle, context);
    }

    public void downloadCollectionImage(ImageConfiguration.PosterSize posterFullSize,
                                               ImageConfiguration.PosterSize posterThumbSize,
                                               ImageConfiguration.BackdropSize backdropFullSize,
                                               ImageConfiguration.BackdropSize backdropThumbSize,
                                               String nameSeed, Context context) {
        if (getId() != -1) {
            String path = getPosterPath();
            if (log.isDebugEnabled()) log.debug("downloadCollectionImage: treating collection poster {}", path);
            String fullUrl, thumbUrl;
            ScraperImage image;
            if (path != null) {
                fullUrl = ImageConfiguration.getUrl(path, posterFullSize);
                thumbUrl = ImageConfiguration.getUrl(path, posterThumbSize);
                image = new ScraperImage(ScraperImage.Type.COLLECTION_POSTER, nameSeed);
                image.setLargeUrl(fullUrl);
                image.setThumbUrl(thumbUrl);
                image.generateFileNames(context);
                image.download(context);
                setPosterLargeFile(image.getLargeFile());
                setPosterLargeUrl(fullUrl);
                setPosterThumbFile(image.getThumbFile());
                setPosterThumbUrl(thumbUrl);
            }

            path = getBackdropPath();
            if (log.isDebugEnabled()) log.debug("downloadCollectionImage: treating collection backdrop {}", path);
            if (path != null) {
                fullUrl = ImageConfiguration.getUrl(path, backdropFullSize);
                thumbUrl = ImageConfiguration.getUrl(path, backdropThumbSize);
                image = new ScraperImage(ScraperImage.Type.COLLECTION_BACKDROP, nameSeed);
                image.setLargeUrl(fullUrl);
                image.setThumbUrl(thumbUrl);
                image.generateFileNames(context);
                image.download(context);
                setBackdropLargeFile(image.getLargeFile());
                setBackdropLargeUrl(fullUrl);
                setBackdropThumbFile(image.getThumbFile());
                setBackdropThumbUrl(thumbUrl);
            }
        }
    }

}

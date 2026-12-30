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

package com.archos.mediacenter.filecoreextension.upnp2;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import java.util.Locale;

import com.archos.filecorelibrary.FileEditor;
import com.archos.filecorelibrary.MetaFile2;
import com.archos.filecorelibrary.MimeUtils;
import com.archos.filecorelibrary.RawLister;
import com.archos.filecorelibrary.FileUtils;
import com.archos.filecorelibrary.AuthenticationException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;

import org.jupnp.support.model.ProtocolInfo;
import org.jupnp.support.model.Res;
import org.jupnp.support.model.item.Item;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UpnpFile2 extends MetaFile2 {

    private static final String TAG = "UpnpFile2";
    private static boolean DBG = false;

    private final long mLength;
    private String mName;
    private final boolean mIsDirectory;
    private final String mMimeType;

    /** the Upnp Uri */
    private final String mStreamingUri;

    /** the http url to play the content */
    private final String mContentPath;
    private final String mUri;

    /** the http url to get a thumbnail image */
    private final String mThumbnailUri;

    private static final List<String> SUBTITLE_EXTENSIONS = Arrays.asList("srt", "vtt", "ssa", "ass", "smi", "sub");

    /** subtitles advertised by the server for this item: http url to file extension */
    private final LinkedHashMap<String, String> mSubtitles = new LinkedHashMap<>();

    /**
     * Container (i.e. directory) constructor
     * @param container
     * @param parentUri
     */
    public UpnpFile2(String containerName, String containerId, Uri parentUri) {
        mName = containerName;
        mIsDirectory = true;
        mUri = Uri.withAppendedPath(parentUri, containerId).toString();
        mStreamingUri = null ;
        mLength = -1;
        mContentPath = null; // null for directories, not actual content that can be played
        mMimeType = null; // null for directories
        mThumbnailUri = null; // null for directories
    }

    /**
     * Item (i.e. file) constructor
     * @param item
     * @param parentUri
     * @param contentPath
     */
    public UpnpFile2(Item item, String mimeType, Uri parentUri, String contentPath, Uri thumbnailUri) {
        mName = item.getTitle();
        mMimeType = mimeType;
        mIsDirectory = false;
        Long size = item.getFirstResource().getSize();
        mLength = size != null ? size : -1L;
        mStreamingUri = contentPath;
        mContentPath = contentPath;
        if(thumbnailUri!=null)
            mThumbnailUri = thumbnailUri.toString();
        else
            mThumbnailUri=null;

        mUri = Uri.withAppendedPath(parentUri, getName()).toString();

        for (Res res : item.getResources()) {
            String extension = subtitleExtension(res);
            if (extension != null) mSubtitles.put(res.getValue().trim(), extension);
        }
    }

    /** @return the subtitle file extension for this resource, null if it is not a subtitle */
    private static String subtitleExtension(Res res) {
        if (res == null || res.getValue() == null) return null;
        ProtocolInfo protocolInfo = res.getProtocolInfo();
        String mimeType = protocolInfo != null ? protocolInfo.getContentFormat() : null;
        if (mimeType == null) return null;
        mimeType = mimeType.toLowerCase(Locale.ROOT);
        int parameters = mimeType.indexOf(';');
        if (parameters >= 0) mimeType = mimeType.substring(0, parameters).trim();
        String fallback;
        switch (mimeType) {
            case "text/srt":
            case "text/x-srt":
            case "text/x-subrip":
            case "application/x-srt":
            case "application/x-subrip":
                fallback = "srt";
                break;
            case "text/vtt":
                fallback = "vtt";
                break;
            case "text/x-ssa":
            case "application/x-ssa":
                fallback = "ssa";
                break;
            case "text/x-ass":
            case "application/x-ass":
                fallback = "ass";
                break;
            case "smi/caption":
            case "application/x-sami":
                fallback = "smi";
                break;
            case "text/plain":
                fallback = null; // only a subtitle if the url says so
                break;
            default:
                return null;
        }
        // Servers mislabel formats, the extension of the url is more reliable
        String name = Uri.parse(res.getValue().trim()).getLastPathSegment();
        String extension = name != null ? MimeUtils.getExtension(name) : null;
        if (extension != null) extension = extension.toLowerCase(Locale.ROOT);
        return SUBTITLE_EXTENSIONS.contains(extension) ? extension : fallback;
    }

    /**
     * Constructor only used in a very specific case:
     * when fromUri() has not parent to list from (because Uri is the root level)
     * @param indexableUri
     */
    private UpnpFile2(Uri indexableUri) {
        mIsDirectory = true;
        mUri = indexableUri.toString();
        mName = FileUtils.getName(indexableUri);
        mContentPath = null;
        mMimeType = null;
        mLength = -1;
        mStreamingUri= indexableUri.toString();
        mThumbnailUri = null;
    }

    @SuppressWarnings("unused")
    private UpnpFile2() {
        throw new IllegalArgumentException("Unauthorized to create a UpnpFile2 from nothing! Can only be created from a java.io.File");
    }

    @Override
    public Uri getUri(){
        return Uri.parse(mUri);
    }

    @Override
    public String getName() {
        return mName;
    }

    @Override
    public String getNameWithoutExtension() {
        return mName;
    }
    /**
     * Get the lowercase file extension of this file. Can be null
     * Is Override because the parent version is based on the file name.
     * In UPNP case the name usually does not contain the extension.
     * However sometimes the mContentPath does not contain the extension either! */
    @Override
    public String getExtension() {
        return MimeUtils.getExtension(mContentPath);
    }

    @Override
    public boolean isDirectory() {
        return mIsDirectory;
    }

    @Override
    public boolean isFile() {
        return !mIsDirectory;
    }

    @Override
    public long lastModified() {
        return -1;
    }

    @Override
    public long length() {
        return mLength;
    }

    @Override
    public Uri getStreamingUri() {
        return mStreamingUri!=null?Uri.parse(mStreamingUri):getUri();
    }

    @Override
    public boolean canRead() {
        return true;
    }

    @Override
    public boolean canWrite() {
        return false;
    }

    @Override
    public boolean isRemote() {
        return true;
    }

    public String getUniqueHash(){
        return "H" + String.format(Locale.ROOT, "%018x", Math.abs(getUri().hashCode()) + length() * Math.abs(getName().hashCode()));
    }

    @Override
    public boolean equals(Object other) {
        if (other instanceof UpnpFile2) {
            return getUri().equals( ((UpnpFile2)other).getUri());
        } else {
            return false;
        }
    }

    /** In UPnP the mimeType is not computed from the Uri like for other MetaFiles */
    @Override
    public String getMimeType() {
        return mMimeType;
    }

    public Uri getThumbnailUri() {
        if(mThumbnailUri!=null)
            return Uri.parse(mThumbnailUri);
        return null;
    }

    /** @return subtitles advertised by the server for this item: http url to file extension */
    public Map<String, String> getSubtitles() {
        return Collections.unmodifiableMap(mSubtitles);
    }

    /**
     * Browse the server again to get the subtitles of a video. Blocking, not for the main thread.
     * @param video upnp uri of the item
     * @param stream http uri being played, or the upnp uri when it is not known
     */
    public static Map<String, String> findSubtitles(Uri video, Uri stream)
            throws IOException, AuthenticationException, SftpException, JSchException {
        Uri parentUri = FileUtils.getParentUrl(video);
        if (parentUri == null) return Collections.emptyMap();
        return findSubtitles(RawListerFactoryWithUpnp.getRawListerForUrl(parentUri).getFileList(), video, stream);
    }

    static Map<String, String> findSubtitles(List<MetaFile2> files, Uri video, Uri stream) {
        if (files == null) return Collections.emptyMap();
        UpnpFile2 found = null;
        for (MetaFile2 file : files) {
            if (!(file instanceof UpnpFile2) || file.isDirectory()) continue;
            // Titles are not unique in a container, the stream is
            if (file.getStreamingUri().equals(stream)) return ((UpnpFile2) file).getSubtitles();
            if (found == null && Uri.decode(file.getUri().toString()).equals(Uri.decode(video.toString()))) {
                found = (UpnpFile2) file;
            }
        }
        return found != null ? found.getSubtitles() : Collections.emptyMap();
    }

    @Override
    public RawLister getRawListerInstance() {
        return new UpnpRawLister(getUri());
    }

    @Override
    public FileEditor getFileEditorInstance(Context ct) {
        return null; // TODO ?
    }

    /**
     * get metafile2 object from a uri (please use this only if absolutely necessary)
     * WARNING this has been specifically made for indexing !
     *
     */
    public static MetaFile2 fromUri(Uri uri){ // to build ONLY from indexable Uri !!
        Uri parentUri = FileUtils.getParentUrl(uri);
        //we try to list parent, if we can't, we assume this is a folder
        if(parentUri!=null&&parentUri.getPath()!=null){
            RawLister lister = RawListerFactoryWithUpnp.getRawListerForUrl(parentUri);
            try {
                List<MetaFile2> files = lister.getFileList();
                for(MetaFile2 file : files){
                    if (file.getUri().equals(uri) ||
                            (file.getUri() != null && Uri.decode(file.getUri().toString()).equals(Uri.decode(uri.toString()))) ||
                            (FileUtils.getName(file.getUri()) != null && FileUtils.getName(file.getUri()).equals(FileUtils.getName(uri)))) {
                        return file;
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "fromUri: caught IoException ", e);
            } catch (AuthenticationException e) {
                Log.e(TAG, "fromUri: caught AuthenticationException ", e);
            } catch (SftpException e) {
                Log.e(TAG, "fromUri: caught SftpException ", e);
            } catch (JSchException e) {
                Log.e(TAG, "fromUri: caught JSchException ", e);
            } catch (NullPointerException e) {
                Log.e(TAG, "fromUri: caught NullPointerException ", e);
            }
            return null;
        }
        // fallback in case there is no parent (root)
        return new UpnpFile2(uri);
    }
}

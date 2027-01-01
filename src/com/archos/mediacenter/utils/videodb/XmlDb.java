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

package com.archos.mediacenter.utils.videodb;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.Handler.Callback;
import android.os.Looper;
import android.os.Message;

import androidx.preference.PreferenceManager;

import com.archos.environment.ArchosUtils;

import com.archos.filecorelibrary.FileEditor;
import com.archos.filecorelibrary.MetaFile2;
import com.archos.filecorelibrary.RawLister;
import com.archos.filecorelibrary.FileUtils;
import com.archos.filecorelibrary.AuthenticationException;
import com.archos.mediacenter.filecoreextension.upnp2.FileEditorFactoryWithUpnp;
import com.archos.mediacenter.filecoreextension.upnp2.RawListerFactoryWithUpnp;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.SftpException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;
import org.xml.sax.helpers.XMLReaderFactory;

import java.io.FileNotFoundException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.net.MalformedURLException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.codelibs.jcifs.smb.impl.NtStatus;
import org.codelibs.jcifs.smb.impl.SmbException;

public class XmlDb implements Callback {

    private static final Logger log = LoggerFactory.getLogger(XmlDb.class);

    private static XmlDb sXmlDb;

    private static final boolean DBG = false;

    private static final int MSG_PARSE_TIMEOUT = 0;
    private static final int MSG_PARSE_OK = 1;
    private static final int PARSING_TIMEOUT = 7; // Time in seconds
    public static final String FILE_EXTENSION = "xml";
    public static final String FILE_NAME = ".archos.resume."+FILE_EXTENSION;
    public static final String KEY_NETWORK_BOOKMARK_PROFILE = "network_bookmark_profile";
    private static volatile String sProfileOverride = null;
    private static final AtomicInteger sProfileGeneration = new AtomicInteger(0);
    private final Handler mUiThreadHandler = new Handler(Looper.getMainLooper(), this);
    private static final Map<String, WriteTask> sRemoteWriteTasks = new ConcurrentHashMap<>();
    private static final Map<String, ParseTask> sRemoteParseTasks = new ConcurrentHashMap<>();
    private static final Map<Uri, VideoDbInfo> sRemoteCache = new ConcurrentHashMap<>();
    private static final Map<Uri, Uri> sRemoteXmlLocationCache = new ConcurrentHashMap<>();
    private final ArrayList<ResumeChangeListener> mResumeChangeListener;
    private List<ParseListener> mOnParseListeners;

    public static VideoDbInfo getEntry(Uri videoFileLocation) {
        return sRemoteCache.get(videoFileLocation);
    }

    public static class ParseResult {
        public final boolean success;
        private final Uri location;

        public ParseResult(Uri location, boolean success) {
            this.location = location;
            this.success = success;
        }
    }

    static class ContentHandler extends DefaultHandler {
        private final Uri mLocation;
        private final String mExpectedProfile;
        private final int mExpectedGeneration;
        public VideoDbInfo mCurrentEntry = null;
        private final StringBuffer mBuffer = new StringBuffer();
        private VideoDbInfo mResult = new VideoDbInfo();
        private String mCurrentProfile = null;

        public ContentHandler(Uri location) {
            this(location, getProfile(), -1);
        }

        ContentHandler(Uri location, String expectedProfile, int expectedGeneration) {
            mLocation = location;
            mExpectedProfile = expectedProfile;
            mExpectedGeneration = expectedGeneration;
        }
        private int getInt() {
            try {
                return Integer.parseInt(mBuffer.toString().trim());
            } catch (NumberFormatException e) {}
            return 0;
        }

        private String getString() {
            return mBuffer.toString().trim();
        }

        public void startElement(String nsUri, String localName, String qName,
                Attributes attrs) {
            mBuffer.setLength(0);
            if (localName.equals("network_database"))
                mCurrentEntry = new VideoDbInfo();
        }

        public void characters (char ch[], int start, int length) {
            mBuffer.append(ch, start, length);
        }

        public void endElement(String nsUri, String localName, String qName) {
            if (mCurrentEntry == null)
                return;
            if (localName.equals("path")) {
                String path = getString();
                if (log.isDebugEnabled()) log.debug("endElement: path={}", path);
                mCurrentEntry.setFile(getFilePath(mLocation, path));
            } else if (localName.equals("last_position")) {
                mCurrentEntry.resume = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: last_position={}", mCurrentEntry.resume);
            } else if (localName.equals("bookmark_position")) {
                mCurrentEntry.bookmark = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: bookmark_position={}", mCurrentEntry.bookmark);
            } else if (localName.equals("audio_track")) {
                mCurrentEntry.audioTrack = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: audio_track={}", mCurrentEntry.audioTrack);
            } else if (localName.equals("subtitle_track")) {
                mCurrentEntry.subtitleTrack = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: subtitle_track={}", mCurrentEntry.subtitleTrack);
            } else if (localName.equals("subtitle_delay")) {
                mCurrentEntry.subtitleDelay = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: subtitle_delay={}", mCurrentEntry.subtitleDelay);
            } else if (localName.equals("subtitle_ratio")) {
                mCurrentEntry.subtitleRatio = getInt();
                if (log.isDebugEnabled()) log.debug("endElement: subtitle_ratio={}", mCurrentEntry.subtitleRatio);
            } else if (localName.equals("subtitle_language")) {
                String lang = getString();
                if (!lang.isEmpty()) {
                    mCurrentEntry.subtitleLanguage = lang;
                    if (log.isDebugEnabled()) log.debug("endElement: subtitle_language={}", mCurrentEntry.subtitleLanguage);
                }
            } else if (localName.equals("last_time_played")) {
                mCurrentEntry.lastTimePlayed = Long.decode(getString());
                if (log.isDebugEnabled()) log.debug("endElement: last_time_played={}", mCurrentEntry.lastTimePlayed);
            } else if (localName.equals("profile")) {
                mCurrentProfile = sanitizeProfile(getString());
                if (log.isDebugEnabled()) log.debug("endElement: profile={}", mCurrentProfile);
            } else if (localName.equals("network_database")) {
                if (!Objects.equals(mExpectedProfile, mCurrentProfile)
                        || (mExpectedGeneration >= 0 && sProfileGeneration.get() != mExpectedGeneration)) {
                    if (log.isDebugEnabled()) log.debug("endElement: ignoring entry for profile={} (expected={})", mCurrentProfile, mExpectedProfile);
                    mResult = null;
                    mCurrentEntry = null;
                    mCurrentProfile = null;
                    return;
                }
                mResult = mCurrentEntry;
                if (mCurrentEntry.uri != null) {
                    sRemoteCache.put(mCurrentEntry.uri, mCurrentEntry);
                    sRemoteXmlLocationCache.put(mCurrentEntry.uri, mLocation);
                }
                mCurrentEntry = null;
                mCurrentProfile = null;
            }
        }
        public VideoDbInfo getResult() {
            return mResult;
        }
    }

    private static class ParseTask {
        private final Uri mLocation;
        private final String mProfile;
        private final int mGeneration;
        private volatile Listener mListener;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Handler handler = new Handler(Looper.getMainLooper());
        private volatile boolean isCancelled = false;

        private interface Listener {
            void onResult(VideoDbInfo result);
        }

        public ParseTask(Uri location) {
            mLocation = location;
            mProfile = getProfile();
            mGeneration = sProfileGeneration.get();
        }

        public void setListener(Listener listener) {
            mListener = listener;
        }

        public void abort() {
            isCancelled = true;
            mListener = null;
            executor.shutdownNow();
            sRemoteParseTasks.remove(mLocation.toString());
        }

        public void execute() {
            sRemoteParseTasks.put(mLocation.toString(), this);
            executor.execute(() -> {
                VideoDbInfo result = null;
                try {
                    if (isCancelled || Thread.currentThread().isInterrupted()) {
                        sRemoteParseTasks.remove(mLocation.toString());
                        return;
                    }
                    result = parseXml(mLocation, mProfile, mGeneration);
                } catch (Exception e) {
                    log.error("ParseTask failed", e);
                } finally {
                    executor.shutdown();
                }
                sRemoteParseTasks.remove(mLocation.toString());
                if (isCancelled || sProfileGeneration.get() != mGeneration) return;
                final VideoDbInfo finalResult = result;
                final Listener listener = mListener;
                handler.post(() -> {
                    if (isCancelled) return;
                    if (listener != null)
                        listener.onResult(finalResult);
                });
            });
        }
    }
    public interface ResumeChangeListener{
        /**
         * each time a new resume is written
         * @param videoFile
         * @param resumePercent
         */
        void onResumeChange(Uri videoFile, int resumePercent);
    }

    public interface ParseListener{

        void onParseFail(ParseResult parseResult);

        void onParseOk(ParseResult obj);
    }

    private class WriteTask {
        private final String mKey;
        private final Uri mPreviousXmlUri;
        private final String mProfile;
        private final int mGeneration;
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Handler handler = new Handler(Looper.getMainLooper());
        private VideoDbInfo mPendingVideoDbInfo;
        private boolean mAcceptingWrites = true;

        public WriteTask(VideoDbInfo videoDbInfo) {
            mKey = videoDbInfo.uri.toString();
            mGeneration = sProfileGeneration.get();
            mProfile = getProfile();
            mPreviousXmlUri = sRemoteXmlLocationCache.get(videoDbInfo.uri);
            enqueue(videoDbInfo);
        }

        public synchronized boolean enqueue(VideoDbInfo videoDbInfo) {
            if (!mAcceptingWrites || sProfileGeneration.get() != mGeneration) {
                return false;
            }
            mPendingVideoDbInfo = new VideoDbInfo(videoDbInfo);
            return true;
        }

        private synchronized VideoDbInfo takePending() {
            if (mPendingVideoDbInfo == null) {
                mAcceptingWrites = false;
                return null;
            }
            VideoDbInfo videoDbInfo = mPendingVideoDbInfo;
            mPendingVideoDbInfo = null;
            return videoDbInfo;
        }

        public void execute() {
            executor.execute(() -> {
                Uri previousXmlUri = mPreviousXmlUri;
                try {
                    while (!Thread.currentThread().isInterrupted()) {
                        VideoDbInfo videoDbInfo = takePending();
                        if (videoDbInfo == null) {
                            return;
                        }
                        boolean ret = false;
                        if (log.isDebugEnabled()) log.debug("doInBackground: {}", videoDbInfo.uri);
                        ret = writeXml(videoDbInfo, previousXmlUri, mProfile);
                        if (log.isDebugEnabled()) log.debug("writeXml: {}", ret);
                        Uri writtenXmlUri = ret ? getXmlPath(videoDbInfo, mProfile) : null;
                        if (writtenXmlUri != null) {
                            previousXmlUri = writtenXmlUri;
                        }
                        final boolean writeSuccess = ret;
                        final VideoDbInfo writtenVideoDbInfo = videoDbInfo;
                        final Uri currentXmlUri = writtenXmlUri;
                        handler.post(() -> {
                            if (sProfileGeneration.get() != mGeneration) {
                                return;
                            }
                            sRemoteCache.put(writtenVideoDbInfo.uri, writtenVideoDbInfo);
                            if (writeSuccess && currentXmlUri != null) {
                                sRemoteXmlLocationCache.put(writtenVideoDbInfo.uri, currentXmlUri);
                            }
                            notifyResumeChange(writtenVideoDbInfo.uri, (int) ((float) writtenVideoDbInfo.resume / (float) writtenVideoDbInfo.duration * 100.0));
                        });
                    }
                } catch (Exception e) {
                    log.error("WriteTask failed", e);
                } finally {
                    executor.shutdown();
                    sRemoteWriteTasks.remove(mKey, this);
                }
            });
        }
    }
    public synchronized void addResumeChangeListener(ResumeChangeListener listener){
        mResumeChangeListener.add(listener);
    }
    public synchronized void removeResumeChangeListener(ResumeChangeListener listener){
        mResumeChangeListener.remove(listener);
    }
    private synchronized void notifyResumeChange(Uri videoFile, int newResumePercent){
        for(ResumeChangeListener listener : mResumeChangeListener)
            listener.onResumeChange(videoFile,newResumePercent);
    }

    /**
     * look for a DB file associated with video and parse it
     * @param videoFileUri
     * @return
     */
    static VideoDbInfo parseXml(Uri videoFileUri) {
        return parseXml(videoFileUri, getProfile(), sProfileGeneration.get());
    }

    static VideoDbInfo parseXml(Uri videoFileUri, String expectedProfile, int expectedGeneration) {
        final Uri location = getReadXmlPath(videoFileUri, expectedProfile);
        if(location==null)
            return null;
        InputStream fis=null;
        try {
            try {
                fis = FileEditorFactoryWithUpnp.getFileEditorForUrl(location, null).getInputStream();
            } catch (MalformedURLException e1) {
                log.error("parseXml: Error: {}", e1);
                return null;
            } catch (SmbException e) {
                if (!isMissingRemoteXml(e)) {
                    log.error("parseXml: Error: {}", e);
                }
                return null;
            } catch (IOException e2) {
                log.error("parseXml: Error: {}", e2);
                return null;
            } catch (Exception e) {
                log.error("parseXml: Error: {}", e);
                return null;
            }

            if (fis == null) {
                if (log.isDebugEnabled()) log.debug("parseXml: Invalid InputStream");
                return null;
            }
            ContentHandler handler = new ContentHandler(location, expectedProfile, expectedGeneration);
            XMLReader parser = XMLReaderFactory.createXMLReader();
            parser.setContentHandler(handler);
            parser.parse(new InputSource(fis));
            fis.close();
            return handler.getResult();
        } catch (InterruptedIOException e) {
            log.error("parseXml: timeout while parsing files.", e);
        } catch (FileNotFoundException e) {
            // when file was never created.
        } catch (SmbException e) {
            if (!isMissingRemoteXml(e)) {
                log.error("parseXml: Error while reading files.", e);
            }
        } catch (SAXException e) {
            log.error("parseXml: Error while parsing files.", e);
        } catch (IOException e) {
            log.error("parseXml: Error while reading files.", e);
            // delete file since it may be corrupt
        }
        finally {
            if(fis!=null)
                try {
                    fis.close();
                } catch (IOException e) {
                    e.printStackTrace();
                }
        }
        return null;
    }

    private static boolean isMissingRemoteXml(SmbException e) {
        int status = e.getNtStatus();
        return status == NtStatus.NT_STATUS_NO_SUCH_FILE
                || status == NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND
                || status == NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND;
    }

    /**
     * return list of DB of shape videofilename.extension.resumepoint.archos.xml
     * @param videoFile
     * @return
     */
    public static List<MetaFile2> getListOfDBForUri(Uri videoFile){
        return getListOfDBForUri(videoFile, getProfile());
    }

    static List<MetaFile2> getListOfDBForUri(Uri videoFile, String profile){
        Uri toList = FileUtils.getParentUrl(videoFile);
        if(toList!=null){
           RawLister rl = RawListerFactoryWithUpnp.getRawListerForUrl(toList);
            try {
                List<MetaFile2> list = rl.getFileList();
                if(list!=null)
                    return extractAssociatedWithUriDbXmlMetafileFromList(list, videoFile, profile);
            } catch (IOException e) {
                e.printStackTrace();
            } catch (AuthenticationException e) {
                e.printStackTrace();
            } catch (SftpException e) {
                e.printStackTrace();
            } catch (JSchException e) {
                e.printStackTrace();
            }
        }
        return null;
    }

    /**
     * Returns true if {@code xmlFilename} is a resume XML file belonging to the active profile
     * (or a classic shared resume XML file when no profile is configured).
     */
    public static boolean isResumeDbFileName(String xmlFilename) {
        return isResumeDbFileName(xmlFilename, getProfile());
    }

    static boolean isResumeDbFileName(String xmlFilename, String profile) {
        if (xmlFilename == null) {
            return false;
        }
        if (profile == null) {
            return xmlFilename.endsWith(FILE_NAME);
        }
        return xmlFilename.matches("^\\..+\\.archos\\.\\d+\\.resume\\." + Pattern.quote(profile) + "\\." + Pattern.quote(FILE_EXTENSION) + "$");
    }

    private static String buildXmlRegexForName(String name, String profile) {
        if (profile == null) {
            return "^\\." + Pattern.quote(name) + "\\.[0-9]*" + Pattern.quote(FILE_NAME) + "$";
        }
        return "^\\." + Pattern.quote(name) + "\\.archos\\.[0-9]*\\.resume\\." + Pattern.quote(profile) + "\\." + Pattern.quote(FILE_EXTENSION) + "$";
    }

    /**
     * from a list of metafiles, return metafiles that are DB of a specific videofile (in the shape ".nameofvideofile.extensionofvideo.resumepoint.archos.resume.xml" or ".nameofvideofile.extensionofvideo.archos.resumepoint.resume.profile.xml")
     * @param metaFile2List
     * @param videoFile
     * @return
     */
    public static List<MetaFile2> extractAssociatedWithUriDbXmlMetafileFromList(List<MetaFile2> metaFile2List, Uri videoFile){
        return extractAssociatedWithUriDbXmlMetafileFromList(metaFile2List, videoFile, getProfile());
    }

    static List<MetaFile2> extractAssociatedWithUriDbXmlMetafileFromList(List<MetaFile2> metaFile2List, Uri videoFile, String profile){
        List<MetaFile2> toReturn = new ArrayList<>();
        String name = FileUtils.getName(videoFile);
        String regex = buildXmlRegexForName(name, profile);
        if (log.isDebugEnabled()) log.debug("extractAssociatedWithUriDbXmlMetafileFromList: videoFile={}, decodedName=[{}], profile=[{}]", videoFile, name, profile);
            for(MetaFile2 mf : metaFile2List){
                boolean match = mf.getName().matches(regex);
                if (log.isDebugEnabled()) log.debug("extractAssociatedWithUriDbXmlMetafileFromList: candidate=[{}] match={}", mf.getName(), match);
                if(match){
                    toReturn.add(mf);
                }
            }
        return toReturn;
    }

    /**
     * be aware : percentage
     * @param metaFile2List
     * @param videoFile
     * @return
     */
    public static int extractResumePointForSpecificVideoFileFromListOfFiles(List<MetaFile2> metaFile2List, Uri videoFile){
        List<MetaFile2> dbList = extractAssociatedWithUriDbXmlMetafileFromList(metaFile2List, videoFile);
        if(dbList!=null&&!dbList.isEmpty()){
            Uri uri = dbList.get(0).getUri();
            VideoDbInfo info =  extractBasicVideoInfoFromXmlFileName(uri);
            if(info!=null)
                return info.resume;
        }
        return -1;
    }

    /**
     * extract percentage resume  and video name from database filename
     * name.extension.resume.archos.resume.xml -> {resume , name.extension}
     * if duration < 0 -> resume is a percent
     * @param fileUri
     * @return VideoDbInfo
     */
    public static VideoDbInfo extractBasicVideoInfoFromXmlFileName(Uri fileUri){
        return extractBasicVideoInfoFromXmlFileName(fileUri, getProfile());
    }

    static VideoDbInfo extractBasicVideoInfoFromXmlFileName(Uri fileUri, String profile){
        if (fileUri == null) {
            return null;
        }
        String pattern = profile != null
                ? "^\\..*\\.archos\\.(\\d+)\\.resume\\." + Pattern.quote(profile) + "\\." + Pattern.quote(FILE_EXTENSION) + "$"
                : ".*\\.(\\d+)" + Pattern.quote(FILE_NAME) + "$";
        Pattern r = Pattern.compile(pattern);
        String filename = FileUtils.getName(fileUri);
        Matcher m = r.matcher(filename);
        if (m.find()) {

            int resume = Integer.parseInt(m.group(1));
            String videoFile = extractVideoFileNameFromNFOFileName(filename, profile);
            if (videoFile == null) {
                return null;
            }
            Uri parentUri = FileUtils.getParentUrl(fileUri);
            Uri videoFileUri = Uri.withAppendedPath(parentUri, videoFile);
            VideoDbInfo info = null;
            if((info=sRemoteCache.get(videoFileUri))!=null){ //update resume
                if(info.duration>0)
                    info.resume= (int) ((float) resume * (float) info.duration / 100.0);
                else
                    info.resume = resume;
                sRemoteXmlLocationCache.put(videoFileUri, fileUri);
            }
            else{
                info = new VideoDbInfo(videoFileUri);
                info.duration=-1;
                info.resume=resume;
                sRemoteCache.put(videoFileUri,info);
                sRemoteXmlLocationCache.put(videoFileUri, fileUri);
            }
            return info;
        }
        return null;
    }

    /**
     * extract videoname from filename
     *
     * @param xmlFilename
     * @return
     */
    public static String extractVideoFileNameFromNFOFileName(String xmlFilename){
        return extractVideoFileNameFromNFOFileName(xmlFilename, getProfile());
    }

    static String extractVideoFileNameFromNFOFileName(String xmlFilename, String profile){
        if (xmlFilename == null) {
            return null;
        }
        String pattern = profile != null
                ? "^\\.(.*)\\.archos\\.\\d+\\.resume\\." + Pattern.quote(profile) + "\\." + Pattern.quote(FILE_EXTENSION) + "$"
                : "^\\.(.*)\\.\\d+" + Pattern.quote(FILE_NAME) + "$";
        Pattern r = Pattern.compile(pattern);
        Matcher m = r.matcher(xmlFilename);
        if (m.find()) {
            return m.group(1);
        }
        return null;
    }
    public static Uri getReadXmlPath(Uri videoFile){
        return getReadXmlPath(videoFile, getProfile());
    }

    static Uri getReadXmlPath(Uri videoFile, String profile){
        List<MetaFile2> list = getListOfDBForUri(videoFile, profile);
        if(list!=null&&!list.isEmpty())
            return list.get(0).getUri();
        return null;
    }

    public static void deleteAssociatedResumeDatabase(Uri videoFile) {
        List <MetaFile2> todelete = getListOfDBForUri(videoFile);
        if(todelete!=null&&!todelete.isEmpty()){
            for(MetaFile2 mf2 : todelete){
                try {
                    mf2.getFileEditorInstance(null).delete();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        }
    }

    private static void deletePreviousResumeDatabase(Uri previousXmlUri, VideoDbInfo newEntry, String profile) {
        if (previousXmlUri == null) {
            return;
        }
        Uri newXmlUri = getXmlPath(newEntry, profile);
        if (previousXmlUri.equals(newXmlUri)) {
            return;
        }
        try {
            FileEditor fileEditor = FileEditorFactoryWithUpnp.getFileEditorForUrl(previousXmlUri, null);
            if (fileEditor.exists()) {
                fileEditor.delete();
            }
        } catch (Exception e) {
            if (log.isDebugEnabled()) log.debug("deletePreviousResumeDatabase: could not delete {}", previousXmlUri, e);
        }
    }


    /**
     * Write content of a VideoDbInfo to a specific path
     *
     * @param entry
     * @return
     */
    static boolean writeXml(VideoDbInfo entry, Uri previousXmlUri) {
        return writeXml(entry, previousXmlUri, getProfile());
    }

    static boolean writeXml(VideoDbInfo entry, Uri previousXmlUri, String profile) {
        //first, merge remote cache with cache in memory
        if(entry==null)
            return false;

        deletePreviousResumeDatabase(previousXmlUri, entry, profile);
        final StringWriter writer = new StringWriter(5000);
        writer.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        writer.append("<!-- Archos MediaCenter metadata -->\n");
        writer.append("<network_database>\n");
        writeXmlEntry(writer, entry, profile);
        writer.append("</network_database>\n");
        String xmlContent = writer.toString();

        OutputStream os = null;

        try {
            //TODO first, we look for an old db, then we delete it
            Uri xmlUri = getXmlPath(entry, profile);
            if(xmlUri==null)
                return false;
            FileEditor fileEditor = FileEditorFactoryWithUpnp.getFileEditorForUrl(xmlUri, null);
            if (log.isDebugEnabled()) log.debug("xmlPath: {}", xmlUri);
            // Delete existing file to avoid overwrite issue (end of previous content still there is the new content is shorter)
            if (fileEditor.exists()) {
                fileEditor.delete();
            }
            os = fileEditor.getOutputStream();
        } catch (Exception e1) {
            log.error("writeXml: Error: {}", e1);
            try {
                if (os != null) os.close();
            } catch (IOException ioe) {
            }
            return false;
        }

        if (os != null) {
            try {
                os.write(xmlContent.getBytes());
            } catch (IOException e) {
                log.error("writeXml: Error writing {}", e);
                return false;
            } finally {
                if(os!=null)
                    try {
                        os.close();
                    } catch (IOException e) {
                        log.error("writeXml: Error closing {}", e);
                    }
            }
        }

        return true;
    }


    private XmlDb(){
        System.setProperty("org.xml.sax.driver", "org.xmlpull.v1.sax2.Driver");
        mResumeChangeListener = new ArrayList<>();
        mOnParseListeners = Collections.synchronizedList(new ArrayList<ParseListener>());
    }

    private static Uri getFilePath(Uri xmlLocation, String videoPath) {
        if (videoPath == null)
            return null;
        Uri parentUri = FileUtils.getParentUrl(xmlLocation);
        if(parentUri!=null && parentUri.getPath()!=null && !parentUri.getPath().isEmpty()){
            Uri xml = Uri.withAppendedPath(parentUri, videoPath);
            return xml;
        }
        return null;
    }

    /**
     * Sanitize a network bookmark profile name so it is safe to embed in filenames and XML.
     * Normalizes accents, strips unsafe characters, and returns null when empty so callers
     * fall back to the shared classic filename.
     */
    public static String sanitizeProfile(String rawProfile) {
        if (rawProfile == null) return null;
        String trimmed = rawProfile.trim();
        if (trimmed.isEmpty()) return null;
        String normalized = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        String sanitized = normalized.replaceAll("[^a-zA-Z0-9_-]+", "_")
                .replaceAll("^_+|_+$", "");
        return sanitized.isEmpty() ? null : sanitized;
    }

    /**
     * Returns the active sanitized network bookmark profile, or null for the shared default.
     */
    public static String getProfile() {
        if (sProfileOverride != null) {
            return sanitizeProfile(sProfileOverride);
        }
        Context context = ArchosUtils.getGlobalContext();
        if (context == null) return null;
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return sanitizeProfile(prefs.getString(KEY_NETWORK_BOOKMARK_PROFILE, null));
    }

    /**
     * Override the active network bookmark profile (pass null to read from SharedPreferences).
     */
    public static void setProfile(String profile) {
        sProfileOverride = profile;
        clearCache();
    }

    /**
     * Clear in-memory remote XML caches and invalidate any in-flight parse/write profile snapshot.
     */
    public static void clearCache() {
        sProfileGeneration.incrementAndGet();
        sRemoteCache.clear();
        sRemoteXmlLocationCache.clear();
    }

    static int getProfileGeneration() {
        return sProfileGeneration.get();
    }

    static Uri getXmlPath(VideoDbInfo videoFile) {
        return getXmlPath(videoFile, getProfile());
    }

    static Uri getXmlPath(VideoDbInfo videoFile, String profile) {
        if (videoFile == null)
            return null;
        Uri parentUri = FileUtils.getParentUrl(videoFile.uri);
        if(parentUri!=null && parentUri.getPath()!=null && !parentUri.getPath().isEmpty()){
            //calculating percent
            double percent = (float) videoFile.resume/(float)videoFile.duration * 100.0;
            String filename = profile != null
                    ? "." + FileUtils.getName(videoFile.uri) + ".archos." + ((int) percent) + ".resume." + profile + "." + FILE_EXTENSION
                    : "." + FileUtils.getName(videoFile.uri) + "." + ((int) percent) + FILE_NAME;
            Uri xml = Uri.withAppendedPath(parentUri, filename);
            if (log.isDebugEnabled()) log.debug("getXmlPath: videoFile.uri={}, decodedName=[{}], profile=[{}], xmlUri={}", videoFile.uri, FileUtils.getName(videoFile.uri), profile, xml);
            return xml;
        }
        return null;
    }

    public static synchronized XmlDb getInstance() {
        if (sXmlDb == null) {
            sXmlDb = new XmlDb();
        }
        return sXmlDb;
    }

    private static void writeXmlEntryElement(StringWriter writer, String name, String element) {
        writer.append("<").append(name).append(">").append(element).append("</").append(name).append(">\n");
    }

    static void writeXmlEntry(StringWriter writer, VideoDbInfo entry) {
        writeXmlEntry(writer, entry, getProfile());
    }

    static void writeXmlEntry(StringWriter writer, VideoDbInfo entry, String profile) {
        if (profile != null) {
            writer.append("<profile>");
            escapeAndAppendString(profile, writer);
            writer.append("</profile>\n");
        }
        writer.append("<path>");
        escapeAndAppendString(FileUtils.getName(entry.uri), writer);
        writer.append("</path>\n");
        if (entry.resume == -2 || entry.resume >= 0)
            writeXmlEntryElement(writer, "last_position", Integer.toString(entry.resume));
        if (entry.bookmark >= 0)
            writeXmlEntryElement(writer, "bookmark_position", Integer.toString(entry.bookmark));
        if (entry.audioTrack >= 0)
            writeXmlEntryElement(writer, "audio_track", Integer.toString(entry.audioTrack));
        if (entry.subtitleTrack >= 0)
            writeXmlEntryElement(writer, "subtitle_track", Integer.toString(entry.subtitleTrack));
        if (entry.subtitleDelay != 0)
            writeXmlEntryElement(writer, "subtitle_delay", Integer.toString(entry.subtitleDelay));
        if (entry.subtitleRatio != 0)
            writeXmlEntryElement(writer, "subtitle_ratio", Integer.toString(entry.subtitleRatio));
        if (entry.subtitleLanguage != null && !entry.subtitleLanguage.isEmpty())
            writeXmlEntryElement(writer, "subtitle_language", entry.subtitleLanguage);
        if (entry.lastTimePlayed >= 0)
            writeXmlEntryElement(writer, "last_time_played", Long.toString(entry.lastTimePlayed));
    }
    public void addParseListener(ParseListener pl){
        synchronized (mOnParseListeners) {
            if (!mOnParseListeners.contains(pl))
                mOnParseListeners.add(pl);
        }
    }
    public void removeParseListener(ParseListener parseListener) {
        synchronized (mOnParseListeners) {
            mOnParseListeners.remove(parseListener);
        }
    }


    @Override
    public boolean handleMessage(Message msg) {
        switch (msg.what) {
            case MSG_PARSE_OK:
                if (log.isDebugEnabled()) log.debug("MSG_PARSE_OK");
                synchronized (mOnParseListeners) {
                    // some listeners want to remove themselves for list after being called. to avoid concurrent exception, to not iterate on main list
                    List<ParseListener> tmp = new ArrayList<>(mOnParseListeners);
                    for (ParseListener pl : tmp) {
                        pl.onParseOk((ParseResult) msg.obj);
                    }
                }
                return true;
            case MSG_PARSE_TIMEOUT: {
                if (log.isDebugEnabled()) log.debug("MSG_PARSE_TIMEOUT");
                Uri location = (Uri) msg.obj;
                ParseTask task = sRemoteParseTasks.get(location.toString());
                if (task != null) {
                    task.abort();
                    sRemoteParseTasks.remove(location.toString());
                    synchronized (mOnParseListeners) {
                        // some listeners want to remove themselves for list after being called. to avoid concurrent exception, to not iterate on main list
                        List<ParseListener> tmp = new ArrayList<>(mOnParseListeners);
                        for (ParseListener pl : tmp) {
                            pl.onParseFail(new ParseResult(location, false));
                        }
                    }
                }
                return true;

            }
        }
        return false;
    }

    private void notifyChanged(Uri location, boolean success) {
        mUiThreadHandler.obtainMessage(MSG_PARSE_OK,
                        new ParseResult(location, success)).sendToTarget();
    }

    public void parseXmlLocation(final Uri videoFileUri) {
        if (log.isDebugEnabled()) log.debug("parseCommon:{}", videoFileUri);
        ParseTask task;
        if (sRemoteWriteTasks.get(videoFileUri.toString()) != null) {
            if (log.isDebugEnabled()) log.debug("writing task is running: assume we are up to date");
            notifyChanged(videoFileUri, true);
            return;
        }
        if (sRemoteParseTasks.get(videoFileUri.toString()) != null) {
            if (log.isDebugEnabled()) log.debug("parsing task is already running:");
            return;
        }

        task = new ParseTask(videoFileUri);
        final ParseTask.Listener listener = new ParseTask.Listener() {
            @Override
            public void onResult(VideoDbInfo result) {
                mUiThreadHandler.removeMessages(MSG_PARSE_TIMEOUT);
                if (log.isDebugEnabled()) log.debug("onResult ");
                notifyChanged(videoFileUri, result != null);
            }
        };
        task.setListener(listener);
        task.execute();
        mUiThreadHandler.sendMessageDelayed(
                mUiThreadHandler.obtainMessage(MSG_PARSE_TIMEOUT, videoFileUri),
                PARSING_TIMEOUT * 1000);

    }

    public synchronized void writeXmlRemote(VideoDbInfo videoDbInfo) {
        String key = videoDbInfo.uri.toString();
        WriteTask task = sRemoteWriteTasks.get(key);
        if (task != null && task.enqueue(videoDbInfo)) {
            return;
        }
        task = new WriteTask(videoDbInfo);
        sRemoteWriteTasks.put(key, task);
        task.execute();
    }

    // taken from FastXmlSerializer, slightly modified
    private static final String ESCAPE_TABLE[] = new String[] {
        null,     null,     null,     null,     null,     null,     null,     null,  // 0-7
        null,     null,     null,     null,     null,     null,     null,     null,  // 8-15
        null,     null,     null,     null,     null,     null,     null,     null,  // 16-23
        null,     null,     null,     null,     null,     null,     null,     null,  // 24-31
        null,     null,     "&quot;", null,     null,     null,     "&amp;",  null,  // 32-39
        null,     null,     null,     null,     null,     null,     null,     null,  // 40-47
        null,     null,     null,     null,     null,     null,     null,     null,  // 48-55
        null,     null,     null,     null,     "&lt;",   null,     "&gt;",   null,  // 56-63
    };

    private static void escapeAndAppendString(final String string, final StringWriter writer) {
        final int N = string.length();
        final char NE = (char)ESCAPE_TABLE.length;
        final String[] escapes = ESCAPE_TABLE;
        int lastPos = 0;
        int pos;
        for (pos=0; pos<N; pos++) {
            char c = string.charAt(pos);
            if (c >= NE) continue;
            String escape = escapes[c];
            if (escape == null) continue;
            if (lastPos < pos) writer.append(string, lastPos, pos);
            lastPos = pos + 1;
            writer.append(escape);
        }
        if (lastPos < pos) writer.append(string, lastPos, pos);
    }

}

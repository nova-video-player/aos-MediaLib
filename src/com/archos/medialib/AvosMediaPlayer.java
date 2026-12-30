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

package com.archos.medialib;


import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.view.Surface;
import android.view.SurfaceHolder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import com.archos.filecorelibrary.MetaFile2;
import com.archos.filecorelibrary.StreamOverHttp;

public class AvosMediaPlayer implements IMediaPlayer {

    private static final Logger log = LoggerFactory.getLogger(AvosMediaPlayer.class);

    private long mMediaPlayerHandle = 0;     // Read-only, reserved for JNI
    private long mNativeWindowHandle = 0;    // Read-only, reserved for JNI

    private IMediaPlayer.OnPreparedListener mOnPreparedListener = null;
    private IMediaPlayer.OnCompletionListener mOnCompletionListener = null;
    private IMediaPlayer.OnInfoListener mOnInfoListener = null;
    private IMediaPlayer.OnErrorListener mOnErrorListener = null;
    private IMediaPlayer.OnBufferingUpdateListener mOnBufferingUpdateListener = null;
    private IMediaPlayer.OnRelativePositionUpdateListener mOnRelativePositionUpdateListener = null;
    private IMediaPlayer.OnSeekCompleteListener mOnSeekCompleteListener = null;
    private IMediaPlayer.OnVideoSizeChangedListener mOnVideoSizeChangedListener = null;
    private IMediaPlayer.OnNextTrackListener mOnNextTrackListener = null;
    private EventHandler mEventHandler;
    private PowerManager.WakeLock mWakeLock = null;
    private boolean mScreenOnWhilePlaying;
    private SurfaceHolder mSurfaceHolder;
    private boolean mStayAwake;
    private SmbProxy mSmbProxy = null;
    private final List<StreamOverHttp> mExternalAudioStreams = new ArrayList<>();

    public void setDataSource(Context context, Uri uri, Map<String, String> headers,
                              Map<MetaFile2, String> externalAudio) throws IOException {
        Map<String, String> options = headers == null ? new HashMap<>() : new HashMap<>(headers);
        List<StreamOverHttp> streams = new ArrayList<>();
        boolean installed = false;
        try {
            int index = 0;
            for (Map.Entry<MetaFile2, String> track : externalAudio.entrySet()) {
                MetaFile2 file = track.getKey();
                try {
                    StreamOverHttp stream = StreamOverHttp.forLocalPlayback(file, "application/octet-stream");
                    streams.add(stream);
                    options.put("extra_audio_" + index++, stream.getEncodedUri(file.getName())
                            + "\n" + track.getValue());
                } catch (IOException e) {
                    log.warn("Could not stream external audio ({})", e.getClass().getSimpleName());
                }
            }
            setDataSource(context, uri, options);
            synchronized (mLifecycleLock) {
                ensureOpen();
                mExternalAudioStreams.addAll(streams);
                installed = true;
            }
        } finally {
            if (!installed) streams.forEach(StreamOverHttp::close);
        }
    }

    private void closeExternalAudio() {
        mExternalAudioStreams.forEach(StreamOverHttp::close);
        mExternalAudioStreams.clear();
    }

    private final Object mLifecycleLock = new Object();
    private boolean mReleased;

    private void ensureOpen() {
        if (mReleased) throw new IllegalStateException("player released");
    }

    private void installProxy(SmbProxy proxy) {
        SmbProxy previous;
        synchronized (mLifecycleLock) {
            if (mReleased) {
                proxy.stop();
                throw new IllegalStateException("player released");
            }
            previous = mSmbProxy;
            mSmbProxy = proxy;
        }
        if (previous != null && previous != proxy) previous.stop();
    }

    private native void create(Object weakReference);

    public AvosMediaPlayer() {
        log.info("AvosMediaPlayer: Initializing AvosMediaPlayer");
        Looper looper;
        if ((looper = Looper.myLooper()) != null) {
            mEventHandler = new EventHandler(this, looper);
        } else if ((looper = Looper.getMainLooper()) != null) {
            mEventHandler = new EventHandler(this, looper);
        } else {
            mEventHandler = null;
        }
        create(new WeakReference<AvosMediaPlayer>(this));
    }

    protected void finalize() throws Throwable {
        release();
    }

    public int getType() {
        return IMediaPlayer.TYPE_AVOS;
    }

    public native void setDataSource(String path, String[] keys, String[] values)
            throws IOException, IllegalArgumentException, SecurityException, IllegalStateException;

    private native void nativeSetDataSourceFd(int fd, long offset, long length)
            throws IOException, IllegalArgumentException, IllegalStateException;
    
    public void setDataSource(FileDescriptor fd, long offset, long length)
            throws IOException, IllegalArgumentException, IllegalStateException {
        if (fd == null) throw new IllegalArgumentException("null file descriptor");
        try (ParcelFileDescriptor copy = ParcelFileDescriptor.dup(fd)) {
            setDataSource(copy, offset, length);
        }
    }

    private void setDataSource(ParcelFileDescriptor fd, long offset, long length) throws IOException {
        SmbProxy previous;
        synchronized (mLifecycleLock) {
            ensureOpen();
            // AVOS duplicates the borrowed fd before the Java owner closes it.
            nativeSetDataSourceFd(fd.getFd(), offset, length);
            previous = mSmbProxy;
            mSmbProxy = null;
        }
        if (previous != null) previous.stop();
    }

    public void setDataSource(Context context, Uri uri, Map<String, String> headers) throws IOException,
            IllegalArgumentException, SecurityException, IllegalStateException {

        String scheme = uri.getScheme();
        if (ContentResolver.SCHEME_CONTENT.equals(scheme) && tryContentDescriptor(context, uri)) {
            return;
        }
        if (SmbProxy.needToStream(scheme)){
            installProxy(SmbProxy.setDataSource(uri, this, headers));
            return;
        }

        if(scheme == null || scheme.equals("file")) {
            String uriString = uri.getPath();
            if (uri.getQuery() != null)
                uriString += "?"+uri.getQuery();
            setDataSource2(uriString, headers);
            return;
        }

        AssetFileDescriptor fd = null;
        try {
            ContentResolver resolver = context.getContentResolver();
            fd = resolver.openAssetFileDescriptor(uri, "r");
            if (fd == null) {
                return;
            }
            // Note: using getDeclaredLength so that our behavior is the same
            // as previous versions when the content provider is returning
            // a full file.
            setDataSource(fd.getParcelFileDescriptor(), fd.getStartOffset(),
                    Math.max(0, fd.getDeclaredLength()));
            return;
        } catch (SecurityException ex) {
        } catch (IOException ex) {
        } finally {
            if (fd != null) {
                fd.close();
            }
        }

        if (log.isDebugEnabled()) log.debug("Couldn't open file on client side, trying server side");
        setDataSource2(uri.toString(), headers);
    }

    public void setDataSource(Context context, Uri uri) throws IOException,
            IllegalArgumentException, SecurityException, IllegalStateException {
        setDataSource(context, uri, null);
    }

    private boolean tryContentDescriptor(Context context, Uri uri) {
        AssetFileDescriptor asset = null;
        try {
            asset = ContentFileDescriptor.open(context.getContentResolver(), uri);
            if (asset == null) return false;
            // Native code duplicates the descriptor and keeps offsets relative to this slice.
            setDataSource(asset.getParcelFileDescriptor(), asset.getStartOffset(),
                    Math.max(0, asset.getDeclaredLength()));
            return true;
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            log.debug("Provider descriptor unavailable; using HTTP relay", e);
            return false;
        } finally {
            if (asset != null) {
                try { asset.close(); }
                catch (IOException e) { log.debug("Unable to close provider descriptor", e); }
            }
        }
    }

    public void setDataSource(String path) throws IOException, IllegalArgumentException,
            SecurityException, IllegalStateException {
         setDataSource2(path, null);
    }

    public void setDataSource2(String path, Map<String, String> headers) throws IOException,
            IllegalArgumentException, SecurityException, IllegalStateException {
        if (SmbProxy.needToStream(Uri.parse(path).getScheme())){
            mSmbProxy = SmbProxy.setDataSource(Uri.parse(path), this, headers);
            return;
        }
        String[] keys = null;
        String[] values = null;

        if (headers != null) {
            keys = new String[headers.size()];
            values = new String[headers.size()];

            int i = 0;
            for (Map.Entry<String, String> entry: headers.entrySet()) {
                keys[i] = entry.getKey();
                values[i] = entry.getValue();
                ++i;
            }
        }

        setDataSource(path, keys, values);
    }

    public void setDataSource(FileDescriptor fd) throws IOException, IllegalArgumentException,
            IllegalStateException {
        setDataSource(fd, 0, 0);  
    }

    private void updateSurfaceScreenOn() {
        if (mSurfaceHolder != null) {
            mSurfaceHolder.setKeepScreenOn(mScreenOnWhilePlaying && mStayAwake);
        }
    }

    private void stayAwake(boolean awake) {
        if (mWakeLock != null) {
            if (awake && !mWakeLock.isHeld()) {
                mWakeLock.acquire();
            } else if (!awake && mWakeLock.isHeld()) {
                mWakeLock.release();
            }
        }
        mStayAwake = awake;
        updateSurfaceScreenOn();
    }

    private native void setVideoSurface(Surface surface);

    public void setDisplay(SurfaceHolder sh) {
        synchronized (mLifecycleLock) {
            ensureOpen();
            Surface surface;
            if (sh != null) {
                surface = sh.getSurface();
            } else {
                surface = null;
            }
            setVideoSurface(surface);
            mSurfaceHolder = sh;
            updateSurfaceScreenOn();
        }
    }

    public void setSurface(Surface surface) {
        synchronized (mLifecycleLock) {
            ensureOpen();
            if (mScreenOnWhilePlaying && surface != null) {
                log.warn("setScreenOnWhilePlaying(true) is ineffective for Surface");
            }
            setVideoSurface(surface);
            mSurfaceHolder = null;
        }
    }

    public void reset() {
        synchronized (mLifecycleLock) {
            ensureOpen();
            stayAwake(false);
            closeExternalAudio();
            nativeReset();
            // make sure none of the listeners get called anymore
            mEventHandler.removeCallbacksAndMessages(null);
        }
    }

    private native void nativeReset();

    public void setWakeMode(Context context, int mode) {
        boolean washeld = false;
        if (mWakeLock != null) {
            if (mWakeLock.isHeld()) {
                washeld = true;
                mWakeLock.release();
            }
            mWakeLock = null;
        }

        PowerManager pm = (PowerManager)context.getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(mode|PowerManager.ON_AFTER_RELEASE, MediaPlayer.class.getName());
        mWakeLock.setReferenceCounted(false);
        if (washeld) {
            mWakeLock.acquire();
        }
    }

    public void setScreenOnWhilePlaying(boolean screenOn) {
        mScreenOnWhilePlaying = screenOn;
    }

    private native final byte[] getMetadata();

    public MediaMetadata getMediaMetadata(boolean update_only, boolean apply_filter) {
        AvosMediaMetadata data = new AvosMediaMetadata();

        byte[] bytes = getMetadata();
        if (bytes == null)
            return null;

        if (!data.parse(bytes))
            return null;

        return data;
    }

    public void setAudioStreamType(int streamtype) {
        // TODO Auto-generated method stub
        
    }

    public void setVolume(float leftVolume, float rightVolume) {
        // TODO Auto-generated method stub
        
    }

    public void setOnPreparedListener(IMediaPlayer.OnPreparedListener listener) {
        mOnPreparedListener = listener;
    }

    public void setOnCompletionListener(IMediaPlayer.OnCompletionListener listener) {
        mOnCompletionListener = listener;
    }

    public void setOnInfoListener(IMediaPlayer.OnInfoListener listener) {
        mOnInfoListener = listener;
    }

    public void setOnErrorListener(IMediaPlayer.OnErrorListener listener) {
        mOnErrorListener = listener;
    }

    public void setOnBufferingUpdateListener(IMediaPlayer.OnBufferingUpdateListener listener) {
        mOnBufferingUpdateListener = listener;
    }

    public void setOnRelativePositionUpdateListener(IMediaPlayer.OnRelativePositionUpdateListener listener) {
        mOnRelativePositionUpdateListener = listener;
    }

    public void setOnSeekCompleteListener(IMediaPlayer.OnSeekCompleteListener listener) {
        mOnSeekCompleteListener = listener;
    }

    public void setOnVideoSizeChangedListener(IMediaPlayer.OnVideoSizeChangedListener listener) {
        mOnVideoSizeChangedListener = listener;
    }

    public void setOnNextTrackListener(IMediaPlayer.OnNextTrackListener listener) {
        mOnNextTrackListener = listener;
    }

    private native void nativeRelease();
    public void release() {
        synchronized (mLifecycleLock) {
            if (mReleased) return;
            mReleased = true;
            stayAwake(false);
            updateSurfaceScreenOn();
            mOnPreparedListener = null;
            mOnCompletionListener = null;
            mOnInfoListener = null;
            mOnErrorListener = null;
            mOnBufferingUpdateListener = null;
            mOnRelativePositionUpdateListener = null;
            mOnSeekCompleteListener = null;
            mOnVideoSizeChangedListener = null;
            mOnNextTrackListener = null;
            SmbProxy proxy = mSmbProxy;
            mSmbProxy = null;
            try {
                if (proxy != null) proxy.stop();
                closeExternalAudio();
            } finally {
                nativeRelease();
                if (mEventHandler != null) mEventHandler.removeCallbacksAndMessages(null);
            }
        }
    }

    public native void prepareAsync() throws IllegalStateException;

    public native void prepare() throws IOException, IllegalStateException;
    
    private native void nativeStart() throws IllegalStateException;
    public void start() throws IllegalStateException {
        stayAwake(true);
        // WARNING: nativeStart() can block waiting on native synchronization primitives
        // This method must NOT be called from the main/UI thread or it will cause ANR
        // Callers are responsible for ensuring this runs on a worker thread
        if (Looper.getMainLooper() == Looper.myLooper()) {
            log.warn("start() called from main thread - this may cause ANR. Move to background thread.");
        }
        nativeStart();
    }

    private native void nativeStop() throws IllegalStateException;
    public void stop() throws IllegalStateException {
        stayAwake(false);
        // WARNING: nativeStop() can block waiting on native synchronization primitives
        // This method must NOT be called from the main/UI thread or it will cause ANR
        // Callers are responsible for ensuring this runs on a worker thread
        if (Looper.getMainLooper() == Looper.myLooper()) {
            log.warn("stop() called from main thread - this may cause ANR. Move to background thread.");
        }
        nativeStop();
    }

    private native void nativePause() throws IllegalStateException;
    public void pause() throws IllegalStateException {
        stayAwake(false);
        // WARNING: nativePause() can block waiting on native synchronization primitives
        // This method must NOT be called from the main/UI thread or it will cause ANR
        // Callers are responsible for ensuring this runs on a worker thread
        if (Looper.getMainLooper() == Looper.myLooper()) {
            log.warn("pause() called from main thread - this may cause ANR. Move to background thread.");
        }
        nativePause();
    }

    public native int getDuration();

    public native int getCurrentPosition();

    public native int getBufferPosition();

    public native int getRelativePosition();

    public native void seekTo(int pos);

    public boolean setStartTime(int pos) {
        nativeSetStartTime(pos);
        return true;
    }

    private native void nativeSetStartTime(int pos);

    public native boolean isPlaying();

    public native void setLooping(boolean enable);

    public native boolean isLooping();

    public native int getAudioSessionId();

    @Override
    public int doesCurrentFileExists() {
        return mSmbProxy!=null?mSmbProxy.doesCurrentFileExists():-1;
    }

    public native void checkSubtitles();

    public native boolean setSubtitleTrack(int stream);

    public native void setSubtitleDelay(int delay);

    public native void setSubtitleRatio(int n, int d);

    public native boolean setAudioTrack(int stream);

    public native void refreshAudioOutput();

    public native void setAudioFilter(int n, int night_on);

    public native void setAvDelay(int delay);

    public native void setAvSpeed(float speed);

    public native void setNextTrack(String path);

    /**
     * Called from native code when an interesting event happens.  This method
     * just uses the EventHandler system to post the event back to the main app thread.
     * We use a weak reference to the original MediaPlayer object so that the native
     * code is safe from the object disappearing from underneath it.  (This is
     * the cookie passed to native_setup().)
     */
    private static void postEventFromNative(Object mediaplayer_ref,
                                            int what, int arg1, int arg2, Object obj)
    {
        AvosMediaPlayer mp = (AvosMediaPlayer)((WeakReference)mediaplayer_ref).get();
        if (mp == null) {
            return;
        }

        if (mp.mEventHandler != null) {
            Message m = mp.mEventHandler.obtainMessage(what, arg1, arg2, obj);
            mp.mEventHandler.sendMessage(m);
        }
    }

    /* Do not change these values without updating their counterparts
     * in include/media/mediaplayer.h!
     */
    private static final int MEDIA_NOP = 0; // interface test message
    private static final int MEDIA_PREPARED = 1;
    private static final int MEDIA_PLAYBACK_COMPLETE = 2;
    private static final int MEDIA_BUFFERING_UPDATE = 3;
    private static final int MEDIA_SEEK_COMPLETE = 4;
    private static final int MEDIA_SET_VIDEO_SIZE = 5;
    private static final int MEDIA_RELATIVE_POSITION_UPDATE = 6;
    private static final int MEDIA_NEXT_TRACK = 7;
    private static final int MEDIA_SET_VIDEO_ASPECT = 8;
    private static final int MEDIA_ERROR = 100;
    private static final int MEDIA_INFO = 200;

    private class EventHandler extends Handler
    {
        private AvosMediaPlayer mMediaPlayer;

        public EventHandler(AvosMediaPlayer mp, Looper looper) {
            super(looper);
            mMediaPlayer = mp;
        }

        @Override
        public void handleMessage(Message msg) {
            if (mMediaPlayerHandle == 0) {
                log.warn("mediaplayer went away with unhandled events");
                return;
            }
            switch(msg.what) {
            case MEDIA_PREPARED:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_PREPARED");
                if (mOnPreparedListener != null)
                    mOnPreparedListener.onPrepared(mMediaPlayer);
                return;

            case MEDIA_PLAYBACK_COMPLETE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_PLAYBACK_COMPLETE");
                if (mOnCompletionListener != null)
                    mOnCompletionListener.onCompletion(mMediaPlayer);
                stayAwake(false);
                return;
            case MEDIA_NEXT_TRACK:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_NEXT_TRACK");
                if (mOnNextTrackListener != null)
                    mOnNextTrackListener.onNextTrack(mMediaPlayer);
                return;
            case MEDIA_BUFFERING_UPDATE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_BUFFERING_UPDATE");
                if (mOnBufferingUpdateListener != null)
                    mOnBufferingUpdateListener.onBufferingUpdate(mMediaPlayer, msg.arg1);
                return;

            case MEDIA_RELATIVE_POSITION_UPDATE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_RELATIVE_POSITION_UPDATE");
                if (mOnRelativePositionUpdateListener != null)
                    mOnRelativePositionUpdateListener.onRelativePositionUpdate(mMediaPlayer, msg.arg1);
                return;
            case MEDIA_SEEK_COMPLETE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_SEEK_COMPLETE");
                if (mOnSeekCompleteListener != null) {
                  mOnSeekCompleteListener.onSeekComplete(mMediaPlayer);
                  if (msg.arg1 == 0)
                      mOnSeekCompleteListener.onAllSeekComplete(mMediaPlayer);
              }
              return;

            case MEDIA_SET_VIDEO_SIZE:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_SET_VIDEO_SIZE");
                if (mOnVideoSizeChangedListener != null)
                  mOnVideoSizeChangedListener.onVideoSizeChanged(mMediaPlayer, msg.arg1, msg.arg2);
              return;

            case MEDIA_SET_VIDEO_ASPECT:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_SET_VIDEO_ASPECT");
                if (mOnVideoSizeChangedListener != null) {
                    double aspect = videoAspectFromRatio(msg.arg1, msg.arg2);
                    if (msg.arg1 <= 0 || msg.arg2 <= 0)
                        log.warn("Invalid video sample aspect ratio {}/{}, using 1:1", msg.arg1, msg.arg2);
                    mOnVideoSizeChangedListener.onVideoAspectChanged(mMediaPlayer, aspect);
                }
                return;

            case MEDIA_ERROR:
                // For PV specific error values (msg.arg2) look in
                // opencore/pvmi/pvmf/include/pvmf_return_codes.h
                log.error("Error ({},{})", msg.arg1, msg.arg2);
                boolean error_was_handled = false;
                if (mOnErrorListener != null) {
                    error_was_handled = mOnErrorListener.onError(mMediaPlayer, msg.arg1, msg.arg2,
                            msg.obj != null && msg.obj instanceof String ? (String)msg.obj : null);
                }
                if (mOnCompletionListener != null && ! error_was_handled) {
                    mOnCompletionListener.onCompletion(mMediaPlayer);
                }
                stayAwake(false);
                return;

            case MEDIA_INFO:
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_INFO");
                if (msg.arg1 != MEDIA_INFO_VIDEO_TRACK_LAGGING) {
                    log.info("handleMessage: MEDIA_INFO (" + msg.arg1 + "," + msg.arg2 + ")");
                }
                if (mOnInfoListener != null) {
                    if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_INFO call onInfo");
                    mOnInfoListener.onInfo(mMediaPlayer, msg.arg1, msg.arg2);
                } else {
                    if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_INFO, no onInfoListener, not calling onInfo");
                }
                // No real default action so far.
                return;
            case MEDIA_NOP: // interface test message - ignore
                if (log.isDebugEnabled()) log.debug("handleMessage: MEDIA_NOP");
                break;

            default:
                log.error("Unknown message type {}", msg.what);
                return;
            }
        }
    }

    static double videoAspectFromRatio(int numerator, int denominator) {
        if (numerator <= 0 || denominator <= 0)
            return 1.0;
        double aspect = (double) numerator / (double) denominator;
        return Double.isFinite(aspect) && aspect > 0.0 ? aspect : 1.0;
    }
}

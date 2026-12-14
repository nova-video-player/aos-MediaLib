// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0
package com.archos.medialib;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.media.AudioDeviceInfo;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Answers;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {Config.OLDEST_SDK, 28, 30})
@LooperMode(LooperMode.Mode.PAUSED)
public class AudioRouteLifecycleTest {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<String> calls = new ArrayList<>();

    @After
    public void tearDown() {
        worker.shutdownNow();
        LibAvos.setAudioRouteListener(null);
        LibAvos.observeAudioRoute(null);
        shadowOf(Looper.getMainLooper()).idle();
    }

    // Capture the actual overload used by the platform, including API 23's legacy listener.
    private final class Track {
        Object listener;
        Handler handler;
        final AudioTrack audio;

        Track(String name) {
            audio = mock(AudioTrack.class, call -> {
                switch (call.getMethod().getName()) {
                    case "addOnRoutingChangedListener":
                        listener = call.getArgument(0);
                        handler = call.getArgument(1);
                        calls.add(name + " attach");
                        break;
                    case "removeOnRoutingChangedListener":
                        assertSame(listener, call.getArgument(0));
                        calls.add(name + " detach");
                        break;
                    case "release":
                        calls.add(name + " release");
                        break;
                }
                return Answers.RETURNS_DEFAULTS.answer(call);
            });
        }

        void close() {
            LibAvos.forgetAudioRoute(audio);
            audio.release();
        }

        @SuppressWarnings("deprecation")
        void queueRouteChange() {
            handler.post(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    ((AudioRouting.OnRoutingChangedListener) listener).onRoutingChanged(audio);
                } else {
                    ((AudioTrack.OnRoutingChangedListener) listener).onRoutingChanged(audio);
                }
            });
        }
    }

    @Test
    public void closeBeforeMainLooperRunsDetachesBeforeRelease() throws Exception {
        Track track = new Track("first");
        worker.submit(() -> {
            LibAvos.observeAudioRoute(track.audio);
            track.close();
        }).get(5, TimeUnit.SECONDS);

        assertEquals(Arrays.asList("first attach", "first detach", "first release"), calls);
        shadowOf(Looper.getMainLooper()).idle();
        verify(track.audio, never()).getRoutedDevice();
        assertNull(LibAvos.getRoutedAudioDevice());
    }

    @Test
    public void replacementIgnoresOldCallbacksAndLateClose() throws Exception {
        Track old = new Track("old");
        Track next = new Track("new");
        AudioDeviceInfo device = mock(AudioDeviceInfo.class);
        when(next.audio.getRoutedDevice()).thenReturn(device, (AudioDeviceInfo) null);
        List<AudioDeviceInfo> notifications = new ArrayList<>();
        LibAvos.setAudioRouteListener(() -> {
            assertSame(Looper.getMainLooper(), Looper.myLooper());
            notifications.add(LibAvos.getRoutedAudioDevice());
        });
        worker.submit(() -> LibAvos.observeAudioRoute(old.audio)).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        old.queueRouteChange();
        worker.submit(() -> {
            LibAvos.observeAudioRoute(next.audio);
            old.close();
        }).get(5, TimeUnit.SECONDS);

        assertTrue(notifications.isEmpty());
        assertSame(Looper.getMainLooper(), next.handler.getLooper());
        shadowOf(Looper.getMainLooper()).idle();
        verify(old.audio).getRoutedDevice(); // Initial lookup only, no read after close.
        assertEquals(Arrays.asList("old attach", "old detach", "new attach", "old release"), calls);
        assertSame(device, LibAvos.getRoutedAudioDevice());
        next.queueRouteChange();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, notifications.size());
        assertSame(device, notifications.get(0));
        assertSame(device, LibAvos.getRoutedAudioDevice());
        worker.submit(next::close).get(5, TimeUnit.SECONDS);
        assertNull(LibAvos.getRoutedAudioDevice());
    }

    @Test
    public void applicationCallbackCanWaitForNativeClose() throws Exception {
        Track track = new Track("playing");
        AudioDeviceInfo device = mock(AudioDeviceInfo.class);
        when(track.audio.getRoutedDevice()).thenReturn(device);
        LibAvos.setAudioRouteListener(() -> {
            try {
                worker.submit(track::close).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("Native close blocked by route notification", e);
            }
        });
        worker.submit(() -> LibAvos.observeAudioRoute(track.audio)).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(Arrays.asList("playing attach", "playing detach", "playing release"), calls);
        assertNull(LibAvos.getRoutedAudioDevice());
    }
}

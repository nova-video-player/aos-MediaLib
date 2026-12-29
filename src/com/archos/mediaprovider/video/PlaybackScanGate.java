// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediaprovider.video;

import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PlayerService owns one gate. Local imports, network scans and automatic scraping
 * run in the same process, and wait only on their worker threads between operations.
 */
public final class PlaybackScanGate {
    private static final Logger log = LoggerFactory.getLogger(PlaybackScanGate.class);
    private static final long RESUME_DELAY_MS = 3_000;
    private static final Object LOCK = new Object();
    private static volatile Object activeSession;
    private Object session;

    public void playbackStarted() {
        synchronized (LOCK) {
            if (session != null) return;
            session = new Object();
            activeSession = session;
            log.debug("Pausing library scans for playback");
        }
    }

    public void playbackStopped() {
        final Object finished;
        synchronized (LOCK) {
            if (session == null) return;
            finished = session;
            session = null;
        }
        // An episode transition, retry or new service can supersede this stop.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            synchronized (LOCK) {
                if (activeSession != finished) return;
                activeSession = null;
                LOCK.notifyAll();
                log.debug("Resuming library scans after playback");
            }
        }, RESUME_DELAY_MS);
    }

    public static boolean isPaused() {
        return activeSession != null;
    }

    /** For interruptible workers, including the automatic scraper. */
    public static boolean awaitIdle() {
        return awaitIdle(null);
    }

    static boolean awaitIdle(CancellationSignal cancellation) {
        if (!isPaused()) return !Thread.currentThread().isInterrupted()
                && (cancellation == null || !cancellation.isCanceled());
        synchronized (LOCK) {
            while (isPaused() && (cancellation == null || !cancellation.isCanceled())) {
                try {
                    LOCK.wait();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return !Thread.currentThread().isInterrupted()
                    && (cancellation == null || !cancellation.isCanceled());
        }
    }

    static void checkpoint(CancellationSignal cancellation) {
        if (isPaused() && !awaitIdle(cancellation)) throw new OperationCanceledException();
        cancellation.throwIfCanceled();
    }

    static void cancel(CancellationSignal cancellation) {
        // Cancellation can call into a remote provider. Never hold LOCK across Binder.
        cancellation.cancel();
        synchronized (LOCK) {
            LOCK.notifyAll();
        }
    }
}

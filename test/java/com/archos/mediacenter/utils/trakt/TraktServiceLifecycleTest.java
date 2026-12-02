// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0
package com.archos.mediacenter.utils.trakt;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import com.archos.environment.ArchosUtils;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
public class TraktServiceLifecycleTest {
    @Test public void destroyReturnsWhileSyncIsBlockedAndReplacementRunsAfterIt() throws Exception {
        ArchosUtils.setGlobalContext(ApplicationProvider.getApplicationContext());
        TraktService first = Robolectric.buildService(TraktService.class).create().get();
        Handler oldHandler = ReflectionHelpers.getField(first, "mBackgroundHandler");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean expired = new AtomicBoolean();
        AtomicBoolean stale = new AtomicBoolean();
        oldHandler.post(() -> {
            started.countDown();
            try {
                expired.set(!release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            oldHandler.post(() -> stale.set(true));
            first.onDestroy();
            assertFalse("UI waited for active sync", expired.get());
            TraktService next = Robolectric.buildService(TraktService.class).create().get();
            Handler nextHandler = ReflectionHelpers.getField(next, "mBackgroundHandler");
            assertSame(oldHandler.getLooper(), nextHandler.getLooper());
            CountDownLatch ran = new CountDownLatch(1);
            nextHandler.post(ran::countDown);
            release.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse("destroyed service ran queued work", stale.get());
            CountDownLatch stillRunning = new CountDownLatch(1);
            nextHandler.post(stillRunning::countDown);
            assertTrue(stillRunning.await(5, TimeUnit.SECONDS));
            next.onDestroy();
        } finally {
            release.countDown();
        }
    }
}

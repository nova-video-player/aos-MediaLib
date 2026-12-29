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

package com.archos.mediaprovider.video;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.ProcessLifecycleOwner;

import com.archos.environment.ArchosUtils;
import com.archos.mediaprovider.ArchosMediaIntent;
import com.archos.mediascraper.AutoScrapeService;

import io.sentry.SentryLevel;

/**
 * receiver for events that trigger mediastore import
 */
public class VideoStoreImportReceiver extends BroadcastReceiver {
    // /!\ DO NOT use slf4j master logger not initialized package name not known otherwise fileNotFound
    //private static final Logger log = LoggerFactory.getLogger(VideoStoreImportReceiver.class);

    private static final String TAG =  VideoStoreImportReceiver.class.getSimpleName();
    private static final boolean DBG = false;
    
    // Throttling to prevent broadcast loops - minimum 500ms between executions for the SAME URI
    private static final long MIN_INTERVAL_MS = 500;
    private static long sLastExecutionTime = 0;
    private static String sLastUri = null;
    private static String sLastAction;

    public VideoStoreImportReceiver() {
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (DBG) Log.d(TAG, "onReceive:" + intent);

        long batchId = ArchosMediaIntent.isVideoScanIntent(intent.getAction())
                ? intent.getLongExtra(NetworkScannerServiceVideo.EXTRA_SCAN_BATCH_ID, AutoScrapeService.STANDALONE_SCAN_BATCH_ID)
                : AutoScrapeService.STANDALONE_SCAN_BATCH_ID;
        if (!ProcessLifecycleOwner.get().getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) {
            // Delayed refreshes are counted before delivery. Release the slot without
            // starting a service in the background so the next refresh can run.
            if (batchId != AutoScrapeService.STANDALONE_SCAN_BATCH_ID) {
                AutoScrapeService.completeNetworkScan(batchId, false, false);
            }
            return;
        }

        // The scanner accounts for duplicate batch members. Dropping one here
        // would leave its batch pending and block subsequent manual refreshes.
        if (batchId == AutoScrapeService.STANDALONE_SCAN_BATCH_ID) {
            long currentTime = android.os.SystemClock.elapsedRealtime();
            String currentUri = intent.getDataString();
            synchronized (VideoStoreImportReceiver.class) {
                if (currentTime - sLastExecutionTime < MIN_INTERVAL_MS && currentUri != null
                        && currentUri.equals(sLastUri) && java.util.Objects.equals(intent.getAction(), sLastAction)) {
                    if (DBG) Log.d(TAG, "onReceive: throttled duplicate");
                    return;
                }
                sLastExecutionTime = currentTime;
                sLastUri = currentUri;
                sLastAction = intent.getAction();
            }
        }

        ArchosUtils.addBreadcrumb(SentryLevel.INFO, "VideoStoreImportReceiver.onReceive", "start NetworkScannerServiceVideo and VideoStoreImportService via intent if intent supported");
        if (!NetworkScannerServiceVideo.startIfHandles(context, intent)
                && batchId != AutoScrapeService.STANDALONE_SCAN_BATCH_ID) {
            AutoScrapeService.handleNetworkScanCompletion(context,
                    AutoScrapeService.completeNetworkScan(batchId, false, false));
        }
        // in addition and all other cases inform import service about the event but only if this is something we handle
        VideoStoreImportService.startIfHandles(context, intent);
    }

}

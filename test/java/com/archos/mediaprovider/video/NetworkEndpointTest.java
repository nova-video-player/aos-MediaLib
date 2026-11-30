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

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.net.Uri;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** Scanner endpoint comparison must not rely on Uri.getHost(), which truncates IPv6 on API 23. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {24, 33})
public class NetworkEndpointTest {

    private static boolean same(String a, String b) {
        return NetworkScannerServiceVideo.sameNetworkEndpoint(Uri.parse(a), Uri.parse(b));
    }

    @Test
    public void distinguishesHostsSharingTheirFirstHextet() {
        assertFalse(same("webdav://[200:db8::1]:8080/a/", "webdav://[200:db8::2]:8080/a/"));
        assertTrue(same("webdav://[200:db8::1]:8080/a/", "webdav://[0200:0db8::0:1]:8080/b/"));
    }

    @Test
    public void distinguishesPortsOnTheSameHost() {
        assertFalse(same("webdav://[200:db8::1]:8080/", "webdav://[200:db8::1]:8081/"));
        assertTrue(same("webdav://[200:db8::1]/", "webdav://[200:db8::1]:80/"));
        assertTrue(same("webdavs://nas.lan/", "webdavs://NAS.lan:443/"));
        assertTrue(same("smbj://nas/share/", "smbj://nas:445/other/"));
        assertFalse(same("smb://nas/", "smbj://nas/"));
    }
}

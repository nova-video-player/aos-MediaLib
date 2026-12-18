// Copyright 2026 Courville Software
// SPDX-License-Identifier: Apache-2.0

package com.archos.mediacenter.video.utils;

/** AVOS loads Video's codec callbacks at JNI startup. The standalone tests use software decoding. */
public final class CodecDiscovery {
    private CodecDiscovery() {}

    public static boolean isCodecTypeSupported(String mime, boolean allowSoftware) { return false; }
    public static String getCodecForProfile(String mime, int profile) { return null; }
    public static int getDoViMode() { return 0; }
    public static int getPlaybackHdrCapabilities() { return 0; }
    public static boolean isProfileAdvertised(String mime, int profile) { return false; }
    public static String getVideoCodecForFormat(String mime, int profile, int width, int height,
                                                double frameRate, int level) {
        return null;
    }
}

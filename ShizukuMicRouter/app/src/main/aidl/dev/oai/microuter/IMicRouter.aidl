package dev.oai.microuter;

import dev.oai.microuter.IMicRouterListener;

interface IMicRouter {
    // Reserved transaction used by the Shizuku server when destroying a UserService.
    void destroy() = 16777114;

    String startTestTone(boolean allCommonSources) = 1;
    String stopTestTone() = 2;
    String getStatus() = 3;

    String startAutoRouting(boolean includeTelephonySources) = 4;
    String stopAutoRouting() = 5;
    void registerListener(IMicRouterListener listener) = 6;
    void unregisterListener(IMicRouterListener listener) = 7;

    // PCM16 little-endian from LibrePods. One-way so the AAC-ELD decoder never blocks on audio IPC.
    oneway void writePcm(in byte[] pcm, int sampleRate, int channels) = 8;
}

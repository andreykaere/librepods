package dev.oai.microuter;

oneway interface IMicRouterListener {
    void onCaptureStateChanged(
        boolean routedCaptureActive,
        int activeSessions,
        int routedSessions,
        String details
    );
}

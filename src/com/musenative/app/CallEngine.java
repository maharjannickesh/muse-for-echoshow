package com.musenative.app;

/** What the screen needs from "a Muse call". The Muse implementation plugs in here. */
interface CallEngine {
    interface Events {
        void onConnecting();
        void onStatus(String text);          // progress while connecting, e.g. waking a sleeping VM
        void onLive();                       // audio path is up
        void onEnded(String problemOrNull);  // null = normal hang-up
    }
    /** Called once at start-up and whenever the app comes to the front: get ready so start() is instant. */
    void warm();
    void start(Events events);
    void end();
    /** Cut Muse off mid-sentence without ending the call. */
    void interrupt();
    boolean inCall();
}

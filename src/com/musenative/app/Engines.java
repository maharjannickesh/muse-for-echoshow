package com.musenative.app;

final class Engines {
    static CallEngine create(MainActivity a, AudioIo audio) {
        return a.pairing != null ? new MuseEngine(audio, a.pairing) : new EchoEngine(audio);
    }
}

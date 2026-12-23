package com.musenative.pairing;

import java.util.Timer;
import java.util.TimerTask;

/** Delayed work, replaceable in tests. */
public interface Scheduler {
    interface Cancellable { void cancel(); }

    Cancellable schedule(Runnable task, long delayMs);

    /** One daemon timer thread. */
    final class Default implements Scheduler {
        private final Timer timer = new Timer("pairing-timer", true);

        @Override public Cancellable schedule(final Runnable task, long delayMs) {
            final TimerTask t = new TimerTask() {
                @Override public void run() {
                    try {
                        task.run();
                    } catch (RuntimeException e) {
                        // a failed task must not kill the timer thread
                    }
                }
            };
            timer.schedule(t, delayMs);
            return new Cancellable() {
                @Override public void cancel() { t.cancel(); }
            };
        }
    }
}

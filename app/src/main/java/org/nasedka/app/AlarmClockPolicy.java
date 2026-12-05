package org.nasedka.app;

/** Delivery watermarks are wall-clock timestamps, not monotonically increasing
 * counters. After a backwards clock change a future watermark cannot suppress
 * all subsequent reminders. Replay remains bounded by the existing 12h window,
 * entity completion checks, and stable notification identities. */
final class AlarmClockPolicy {
    private AlarmClockPolicy(){}
    static long normalize(long last,long now){
        return last<0||last>now?0:last;
    }
}

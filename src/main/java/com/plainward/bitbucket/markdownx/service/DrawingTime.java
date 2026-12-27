package com.plainward.bitbucket.markdownx.service;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * How long the processes of each user have been drawing lately. The limits on diagrams at the
 * same time do not stop somebody who sends one slow diagram after another.
 */
class DrawingTime {

    private static final class Used {
        final long since;
        long nanos;

        Used(long since) {
            this.since = since;
        }
    }

    private final long period;
    private final LongSupplier clock;
    private final Map<String, Used> users = new HashMap<>();

    /** @param period after this time a user starts from zero again */
    DrawingTime(long period, LongSupplier clock) {
        this.period = period;
        this.clock = clock;
    }

    synchronized void add(String user, long nanos) {
        long now = clock.getAsLong();
        users.values().removeIf(used -> now - used.since >= period);
        users.computeIfAbsent(user, name -> new Used(now)).nanos += nanos;
    }

    /** Nanoseconds until the user may draw again, 0 if there is time left now. */
    synchronized long wait(String user, long limit) {
        Used used = users.get(user);
        if (used == null || used.nanos < limit) {
            return 0;
        }
        return Math.max(0, period - (clock.getAsLong() - used.since));
    }

    synchronized int size() {
        return users.size();
    }
}

package com.mystipixel.royalcontests.contest;

import java.time.ZoneId;
import java.util.function.LongUnaryOperator;

/**
 * Which interval slot runs next. Pure, so it can be tested without a server.
 *
 * <p>A slot can start a little late: the tick that starts it never lands on the exact millisecond, and the
 * contest before it may end at the very moment it is due. It still ends on time, so only a short delay is
 * accepted; a slot missed by more is skipped.
 */
public record Slots(long interval, long offset, ZoneId zone) {

    /** The latest a slot may start, in ms after its time. Short contests accept less. */
    static final long MAX_LATE = 60_000L;

    static long lateness(long duration) {
        return Math.min(MAX_LATE, duration / 4);
    }

    /**
     * The first slot after the one that started at {@code last} which can still run once the plugin is free.
     *
     * @param last      start of the last slot that ran or was skipped; {@code Long.MIN_VALUE} for none
     * @param notBefore slots due before this never run, such as those before the plugin was first started
     * @param free      when a contest can start: now, or the end of the one under way
     * @param duration  slot -> how long its contest runs
     */
    public long next(long last, long notBefore, long free, LongUnaryOperator duration) {
        long earliest = Math.max(notBefore, free - MAX_LATE);
        if (last != Long.MIN_VALUE) {
            earliest = Math.max(earliest, last + 1);
        }
        long slot = Schedule.nextSlot(earliest, interval, offset, zone);
        while (startOf(slot) < free - lateness(duration.applyAsLong(slot))) {
            slot++;
        }
        return slot;
    }

    public long startOf(long slot) {
        return Schedule.startOf(slot, interval, offset, zone);
    }
}

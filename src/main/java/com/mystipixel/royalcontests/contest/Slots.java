package com.mystipixel.royalcontests.contest;

import java.time.ZoneId;
import java.util.function.LongUnaryOperator;

/**
 * Which interval slot runs next. Pure, so it can be tested without a server.
 *
 * <p>A slot can start a little late: the tick that starts it never lands on the exact millisecond, and the
 * contest before it may end at the very moment it is due. It still ends on time, so only a short delay is
 * accepted; a slot missed by more is skipped.
 *
 * <p>With {@code parts} above 1, extra slots are spread evenly between two of the schedule's own, whose times
 * stay the same. Slots are then numbered through: every {@code parts}th is the schedule's own.
 *
 * @param extrasFrom extra slots due before this don't run
 */
public record Slots(long interval, long offset, ZoneId zone, int parts, long extrasFrom) {

    /** The latest a slot may start, in ms after its time. Short contests accept less. */
    static final long MAX_LATE = 60_000L;
    // keeps the picks of extra slots apart from the schedule's own; a prime, so they go round any rotation
    private static final long EXTRA_SEEDS = 1_009L;

    public Slots(long interval, long offset, ZoneId zone) {
        this(interval, offset, zone, 1, Long.MIN_VALUE);
    }

    static long lateness(long duration) {
        return Math.min(MAX_LATE, duration / 4);
    }

    /** How many parts an interval can be cut into when each contest needs {@code longest} ms. */
    static int parts(int wanted, long interval, long longest) {
        return (int) Math.clamp(interval / Math.max(1, longest), 1, Math.max(1, wanted));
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
        long slot = (Schedule.nextSlot(earliest, interval, offset, zone) - 1) * parts;
        while (startOf(slot) < earliest || isExtra(slot) && startOf(slot) < extrasFrom
                || startOf(slot) < free - lateness(duration.applyAsLong(slot))) {
            slot++;
        }
        return slot;
    }

    public long startOf(long slot) {
        long own = Math.floorDiv(slot, (long) parts);
        long start = Schedule.startOf(own, interval, offset, zone);
        long part = Math.floorMod(slot, (long) parts);
        return part == 0 ? start : start + (Schedule.startOf(own + 1, interval, offset, zone) - start) * part / parts;
    }

    public boolean isExtra(long slot) {
        return Math.floorMod(slot, (long) parts) != 0;
    }

    /** What picks the slot's event and crops. For the schedule's own slots it is the same whatever {@code parts} is. */
    public long seed(long slot) {
        long own = Math.floorDiv(slot, (long) parts);
        return isExtra(slot) ? own * EXTRA_SEEDS + Math.floorMod(slot, (long) parts) : own;
    }
}

package com.mystipixel.royalcontests.contest;

import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SlotsTest {

    private static final long MIN = 60_000L;
    private static final long NONE = Long.MIN_VALUE;
    private final Slots hourly = new Slots(60 * MIN, 0, ZoneOffset.UTC);
    private final Slots twenty = new Slots(20 * MIN, 0, ZoneOffset.UTC);

    @Test
    void aSlotJustMissedByTheTickStillRuns() {
        // countdown 0: the tick lands 700 ms after the slot
        assertEquals(5, hourly.next(4 * 60 * MIN, NONE, 5 * 60 * MIN + 700, s -> 20 * MIN));
        assertEquals(6, hourly.next(5 * 60 * MIN, NONE, 5 * 60 * MIN + 700, s -> 20 * MIN), "but only once");
        assertEquals(6, hourly.next(4 * 60 * MIN, NONE, 5 * 60 * MIN + 61_000, s -> 20 * MIN), "a minute late is too late");
    }

    @Test
    void shortContestsAcceptLessDelay() {
        assertEquals(5, hourly.next(NONE, NONE, 5 * 60 * MIN + 9_000, s -> 40_000));
        assertEquals(6, hourly.next(NONE, NONE, 5 * 60 * MIN + 11_000, s -> 40_000));
    }

    @Test
    void contestsAsLongAsTheIntervalRunBackToBack() {
        long end = 20 * MIN;            // slot 0 ends as slot 1 is due
        assertEquals(1, twenty.next(0, NONE, end, s -> 20 * MIN));
        assertEquals(1, twenty.next(0, NONE, end + 900, s -> 20 * MIN));
    }

    @Test
    void slotsDueDuringALongerContestAreLeftOut() {
        assertEquals(2, twenty.next(0, NONE, 25 * MIN, s -> 25 * MIN));
    }

    @Test
    void nothingBeforeTheFirstStartRuns() {
        long firstStart = 5 * 60 * MIN + 10_000;
        assertEquals(6, hourly.next(NONE, firstStart, firstStart + 1_000, s -> 20 * MIN));
    }

    @Test
    void extraSlotsGoBetweenTheSchedulesOwn() {
        Slots thirds = new Slots(60 * MIN, 0, ZoneOffset.UTC, 3, NONE);
        long hour = 5 * 60 * MIN;
        long slot = thirds.next(hour - 1, NONE, hour, s -> 10 * MIN);
        assertEquals(hour, thirds.startOf(slot));
        assertEquals(5, thirds.seed(slot), "the schedule's own contest is the one it was without extras");
        slot = thirds.next(hour, NONE, hour + 10 * MIN, s -> 10 * MIN);
        assertEquals(hour + 20 * MIN, thirds.startOf(slot));
        assertEquals(5 * 1_009 + 1, thirds.seed(slot));
        slot = thirds.next(hour + 40 * MIN, NONE, hour + 50 * MIN, s -> 10 * MIN);
        assertEquals(6, thirds.seed(slot));
    }

    @Test
    void anExtraSlotIsNeverSprungOnPlayers() {
        long hour = 5 * 60 * MIN;
        Slots halves = new Slots(60 * MIN, 0, ZoneOffset.UTC, 2, hour + 31 * MIN);
        assertEquals(6, halves.seed(halves.next(hour, NONE, hour + 29 * MIN, s -> 10 * MIN)));
    }

    @Test
    void extrasFitBetweenTheLongestContests() {
        assertEquals(2, Slots.parts(3, 60 * MIN, 22 * MIN));
        assertEquals(1, Slots.parts(3, 20 * MIN, 22 * MIN));
        assertEquals(1, Slots.parts(1, 60 * MIN, 1 * MIN));
    }
}

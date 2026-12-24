package com.mystipixel.royalcontests.contest;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParticipantTest {

    private final Participant entry = new Participant(UUID.randomUUID(), "Steve", "wheat");

    @Test
    void firstReadingIsTheBaseline() {
        assertTrue(entry.needsBaseline());
        entry.reading(5_000, 0);
        assertFalse(entry.needsBaseline());
        assertEquals(0, entry.score());
        entry.reading(5_120, 0);
        assertEquals(120, entry.score());
        entry.reading(5_150, 0);
        assertEquals(150, entry.score());
    }

    @Test
    void noReadingMeansNoBaselineAndNoScore() {
        assertTrue(entry.needsBaseline());
        assertEquals(0, entry.score());
    }

    @Test
    void switchingToARicherProfileAddsNothing() {
        entry.reading(0, 0);
        entry.reading(1, 0);
        entry.rebaseline();              // the profile switch
        entry.reading(500_000, 0);       // the other profile's collection
        entry.reading(500_010, 0);
        assertEquals(11, entry.score());
    }

    @Test
    void switchingToAPoorerProfileKeepsTheScore() {
        entry.reading(500_000, 0);
        entry.reading(500_200, 0);
        entry.rebaseline();
        entry.reading(3, 0);
        entry.reading(8, 0);
        assertEquals(205, entry.score());
    }

    @Test
    void aDipBeforeDataLoadsAddsNothingWhenItComesBack() {
        entry.reading(1_000, 0);
        entry.reading(1_100, 0);
        entry.reading(0, 0);             // relogged, collection not loaded yet
        entry.reading(1_100, 0);         // loaded again
        entry.reading(1_130, 0);
        assertEquals(130, entry.score());
    }

    @Test
    void aJumpPastTheLimitIsLeftOut() {
        entry.reading(0, 1_000);
        assertTrue(entry.reading(400, 1_000));
        assertFalse(entry.reading(500_400, 1_000));
        assertTrue(entry.reading(500_450, 1_000));
        assertEquals(450, entry.score());
    }

    @Test
    void aSkippedReadingAddsNothingNowOrLater() {
        Participant entry = new Participant(java.util.UUID.randomUUID(), "Steve", "wheat");
        entry.reading(100, 0);
        entry.harvested(10_000);
        assertEquals(true, entry.harvesting(11_500, 2_000));
        assertEquals(false, entry.harvesting(12_001, 2_000));
        entry.skipTo(900);
        entry.skipTo(850);
        entry.reading(905, 0);
        assertEquals(5, entry.score());
    }
}

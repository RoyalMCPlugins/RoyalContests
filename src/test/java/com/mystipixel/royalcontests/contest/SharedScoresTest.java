package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.contest.SharedScores.Entry;
import com.mystipixel.royalcontests.contest.SharedScores.Out;
import com.mystipixel.royalcontests.contest.SharedScores.Score;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedScoresTest {

    private final UUID player = UUID.randomUUID();

    private Score score(String server, String crop, UUID profile, long joinedAt, long score) {
        return new Score(server, player, "Steve", crop, profile, joinedAt, score);
    }

    @Test
    void scoresOfOnePlayerAddUpOverTheServers() {
        List<Entry> merged = SharedScores.merge(List.of(score("a", "wheat", null, 10, 30), score("b", "wheat", null, 20, 12)),
                List.of(), true);
        assertEquals(List.of(new Entry(player, "Steve", "wheat", null, 10, 42)), merged);
    }

    @Test
    void withLockInTheCropEnteredFirstCounts() {
        List<Score> scores = List.of(score("a", "carrot", null, 20, 500), score("b", "wheat", null, 10, 1));
        assertEquals(List.of("wheat"), SharedScores.merge(scores, List.of(), true).stream().map(Entry::crop).toList());
        assertEquals(2, SharedScores.merge(scores, List.of(), false).size());
    }

    @Test
    void theProfileEnteredFirstCounts() {
        UUID first = UUID.randomUUID();
        List<Entry> merged = SharedScores.merge(List.of(score("a", "wheat", UUID.randomUUID(), 20, 500),
                score("b", "wheat", first, 10, 7)), List.of(), true);
        assertEquals(1, merged.size());
        assertEquals(first, merged.get(0).profile());
        assertEquals(7, merged.get(0).score());
    }

    @Test
    void someoneTakenOutStartsFromZeroWhenLetBackIn() {
        List<Score> scores = List.of(score("a", "wheat", null, 10, 500), score("b", "wheat", null, 60, 3));
        assertTrue(SharedScores.merge(scores, List.of(new Out(player, "Steve", true, 50)), true).isEmpty());
        assertEquals(3, SharedScores.merge(scores, List.of(new Out(player, "Steve", false, 50)), true).get(0).score());
    }

    @Test
    void aScoreNeverEndsBelowZero() {
        assertEquals(0, SharedScores.merge(List.of(score("a", "wheat", null, 10, 5), score("b", "wheat", null, 10, -9)),
                List.of(), true).get(0).score());
    }
}

package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.medal.Medals;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RankingTest {

    private static final Bracket DIAMOND = new Bracket("diamond", "D", 2, 1, List.of(), List.of());
    private static final Bracket GOLD = new Bracket("gold", "G", 10, 3, List.of(), List.of());
    private static final Bracket BRONZE = new Bracket("bronze", "B", 60, 0, List.of(), List.of());
    private static final List<Bracket> LADDER = List.of(DIAMOND, GOLD, BRONZE);

    @Test
    void positionsRescueSmallContests() {
        // Five players: 1st is 20%, which is no percentage bracket above bronze, but it is position 1.
        var placed = Ranking.rank(List.of(500L, 400L, 300L, 200L, 100L), s -> s, 0, LADDER);
        assertEquals(DIAMOND, placed.get(0).bracket());
        assertEquals(GOLD, placed.get(1).bracket());
        assertEquals(GOLD, placed.get(2).bracket());
        assertNull(placed.get(3).bracket());                // 4/5 = 80%: past bronze's 60%
        assertNull(placed.get(4).bracket());
    }

    @Test
    void tiesShareAPlace() {
        var placed = Ranking.rank(List.of(500L, 500L, 100L), s -> s, 0, LADDER);
        assertEquals(1, placed.get(0).position());
        assertEquals(1, placed.get(1).position());
        assertEquals(3, placed.get(2).position());
        assertEquals(DIAMOND, placed.get(1).bracket());
    }

    @Test
    void minimumExcludesFromTheRanking() {
        var placed = Ranking.rank(List.of(50L, 150L, 99L), s -> s, 100, LADDER);
        assertEquals(1, placed.size());
        assertEquals(1, placed.get(0).total());
        assertEquals(150L, placed.get(0).score());
    }

    @Test
    void percentThresholds() {
        assertNull(Ranking.bracketFor(100, 100, List.of(DIAMOND, GOLD)));
        assertEquals(DIAMOND, Ranking.bracketFor(2, 100, LADDER));
        assertEquals(GOLD, Ranking.bracketFor(10, 100, LADDER));
        assertEquals(BRONZE, Ranking.bracketFor(60, 100, LADDER));
        assertNull(Ranking.bracketFor(61, 100, LADDER));
    }

    @Test
    void aBracketWithAMinimumNeedsThatManyRankedPlayers() {
        Bracket top = new Bracket("diamond", "D", 2, 1, 5, List.of(), List.of(), com.mystipixel.royalcontests.medal.Medals.NONE);
        Bracket rest = new Bracket("bronze", "B", 100, 0, List.of(), List.of());
        List<Bracket> ladder = List.of(top, rest);
        assertEquals(rest, Ranking.bracketFor(1, 2, ladder), "1st of 2 doesn't reach a 5-player bracket");
        assertEquals(top, Ranking.bracketFor(1, 5, ladder));
    }

    @Test
    void theNextBracketIsTheScoreOfTheLastPlaceInIt() {
        List<Bracket> ladder = List.of(DIAMOND, GOLD, BRONZE);
        var ranking = Ranking.rank(List.of(100L, 90L, 80L, 70L, 60L, 50L, 40L, 30L, 20L, 10L), s -> s, 0, ladder);
        assertEquals(new Ranking.Target(BRONZE, 50), Ranking.next(ranking, ranking.get(9), ladder));
        assertEquals(new Ranking.Target(GOLD, 80), Ranking.next(ranking, ranking.get(5), ladder));
        assertEquals(new Ranking.Target(DIAMOND, 100), Ranking.next(ranking, ranking.get(1), ladder));
        assertNull(Ranking.next(ranking, ranking.get(0), ladder));
    }

    @Test
    void aBoostWidensBracketsAndAddsMedals() {
        Bracket gold = new Bracket("gold", "G", 10, 3, 5, List.of(), List.of(), new Medals(1, 0, 3));
        Bracket all = new Bracket("all", "A", 100, 0, List.of(), List.of());
        assertEquals(List.of(new Bracket("gold", "G", 15, 3, 5, List.of(), List.of(), new Medals(2, 0, 5)), all),
                new Boost(1.5, 1.5).apply(List.of(gold, all)));
    }
}

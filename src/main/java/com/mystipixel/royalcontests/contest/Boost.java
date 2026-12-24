package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.medal.Medals;

import java.util.List;

/**
 * What the sitting mayor adds to a contest, fixed when the contest is announced.
 *
 * @param brackets every bracket's {@code top-percent} times this
 * @param medals   every bracket's medals times this
 */
public record Boost(double brackets, double medals) {

    public static final Boost NONE = new Boost(1, 1);

    List<Bracket> apply(List<Bracket> table) {
        return equals(NONE) ? table : table.stream().map(this::apply).toList();
    }

    private Bracket apply(Bracket b) {
        Medals more = b.medals().times(medals);
        return new Bracket(b.id(), b.displayName(), Math.max(b.topPercent(), Math.min(100, b.topPercent() * brackets)),
                b.topPositions(), b.minParticipants(), b.commands(), b.messages(), more);
    }
}

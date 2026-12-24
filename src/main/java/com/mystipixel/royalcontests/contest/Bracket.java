package com.mystipixel.royalcontests.contest;

import com.mystipixel.royalcontests.medal.Medals;

import java.util.List;

/**
 * A reward bracket from {@code brackets.yml}.
 *
 * <p>A player reaches a bracket by placing in its top {@code topPercent} of their crop's qualifying
 * players, <em>or</em> in its top {@code topPositions} places. The positions rule is what makes small
 * contests fair: with five players, "top 2%" is nobody, but "top 1 position" is still the winner.
 *
 * @param minParticipants ranked players the crop needs before this bracket can be reached; 0 is no minimum
 * @param commands console commands run when the reward is claimed
 * @param messages lines sent to the player when they claim it
 * @param medals   medals added when they claim it
 */
public record Bracket(String id, String displayName, double topPercent, int topPositions,
                      int minParticipants, List<String> commands, List<String> messages, Medals medals) {

    public Bracket(String id, String displayName, double topPercent, int topPositions,
                   List<String> commands, List<String> messages) {
        this(id, displayName, topPercent, topPositions, 0, commands, messages, Medals.NONE);
    }

    /** The last place that reaches this bracket among {@code total} players; 0 when none does. */
    public int lastPlace(int total) {
        int place = total;
        while (place > 0 && !reachedBy(place, total)) {
            place--;
        }
        return place;
    }

    public boolean reachedBy(int position, int total) {
        // a two-player contest would otherwise hand out the top brackets to everyone in it
        if (minParticipants > 0 && total < minParticipants) {
            return false;
        }
        if (topPositions > 0 && position <= topPositions) {
            return true;
        }
        return total > 0 && position * 100.0 / total <= topPercent;
    }
}

package com.mystipixel.royalcontests.contest;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Adding up the scores several servers hold for one contest. Pure, so every server comes to the same entries.
 *
 * <p>Each server stores only what players scored on it. A player who switches servers can, for a moment, enter
 * a second crop or compete on a second profile before the servers know of each other's entries; the entry made
 * first is then the one that counts.
 */
public final class SharedScores {

    private SharedScores() {
    }

    /** What a player scored on one server. {@code server} is new each time a server starts. */
    public record Score(String server, UUID player, String name, String crop, UUID profile, long joinedAt, long score) {
    }

    /**
     * Staff took a player out of the contest, or let them back in.
     *
     * @param name  so staff can name them when they have no entry left
     * @param out   whether they are out now
     * @param since when that was decided; entries made before it count for nothing
     */
    public record Out(UUID player, String name, boolean out, long since) {
    }

    /** A player's entry over all servers. */
    public record Entry(UUID player, String name, String crop, UUID profile, long joinedAt, long score) {
    }

    /** @param lockIn whether a player competes in one crop only */
    public static List<Entry> merge(List<Score> scores, List<Out> outs, boolean lockIn) {
        Map<UUID, Out> decided = new LinkedHashMap<>();
        outs.forEach(out -> decided.put(out.player(), out));
        List<Score> valid = new ArrayList<>();
        for (Score score : scores) {
            Out out = decided.get(score.player());
            if (out == null || !out.out() && score.joinedAt() > out.since()) {
                valid.add(score);
            }
        }
        valid.sort(Comparator.comparingLong(Score::joinedAt).thenComparing(Score::server).thenComparing(Score::crop));
        Map<UUID, Score> first = new LinkedHashMap<>();
        Map<List<Object>, Entry> entries = new LinkedHashMap<>();
        for (Score score : valid) {
            Score earliest = first.computeIfAbsent(score.player(), player -> score);
            if (!Objects.equals(earliest.profile(), score.profile()) || lockIn && !earliest.crop().equals(score.crop())) {
                continue;
            }
            entries.merge(List.of(score.player(), score.crop()),
                    new Entry(score.player(), score.name(), score.crop(), score.profile(), score.joinedAt(), score.score()),
                    (sum, more) -> new Entry(sum.player(), sum.name(), sum.crop(), sum.profile(), sum.joinedAt(),
                            sum.score() + more.score()));
        }
        // staff may have taken more off on one server than the player had there
        return entries.values().stream().map(e -> e.score() >= 0 ? e
                : new Entry(e.player(), e.name(), e.crop(), e.profile(), e.joinedAt(), 0)).toList();
    }
}

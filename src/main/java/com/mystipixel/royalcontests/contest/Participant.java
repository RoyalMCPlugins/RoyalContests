package com.mystipixel.royalcontests.contest;

import java.util.UUID;

/**
 * One player's entry for one crop in a running contest. Main-thread only.
 */
public final class Participant {

    private final UUID player;
    private final String name;
    private final String crop;
    private long score;
    // the last placeholder reading, or Long.MIN_VALUE when the next one is a new baseline
    private long last = Long.MIN_VALUE;
    private long secondStamp;
    private int breaksThisSecond;

    public Participant(UUID player, String name, String crop) {
        this.player = player;
        this.name = name;
        this.crop = crop;
    }

    public UUID player() {
        return player;
    }

    public String name() {
        return name;
    }

    public String crop() {
        return crop;
    }

    public long score() {
        return score;
    }

    public void add(long points) {
        this.score += points;
    }

    public void setScore(long score) {
        this.score = Math.max(0, score);
    }

    /** Whether the next placeholder reading only sets a baseline, as the first one does. */
    public boolean needsBaseline() {
        return last == Long.MIN_VALUE;
    }

    /**
     * Forget the last reading, so the next one is a new baseline. For when the value behind the
     * placeholder changes for another reason than farming: a profile switch swaps in another profile's
     * collection, and a player who was away may have had it changed meanwhile.
     */
    public void rebaseline() {
        last = Long.MIN_VALUE;
    }

    /**
     * Apply a valid placeholder reading. The first one, and the first after {@link #rebaseline}, is the
     * baseline; each later one adds what the value grew since the reading before. A value that went
     * down adds nothing, and so does one that grew by more than {@code maxGain} at once (0 = no limit),
     * which is a swapped-in collection rather than farming.
     *
     * @return false when a jump past {@code maxGain} was left out
     */
    public boolean reading(long value, long maxGain) {
        long previous = last;
        last = value;
        if (previous == Long.MIN_VALUE || value <= previous) {
            return true;
        }
        long gain = value - previous;
        if (maxGain > 0 && gain > maxGain) {
            return false;
        }
        score += gain;
        return true;
    }

    /** Count a break against the per-second limit; false (not scored) once the player is past it this second. */
    public boolean withinRate(int maxPerSecond, long now) {
        if (maxPerSecond <= 0) {
            return true;
        }
        long second = now / 1000;
        if (second != secondStamp) {
            secondStamp = second;
            breaksThisSecond = 0;
        }
        return ++breaksThisSecond <= maxPerSecond;
    }
}
